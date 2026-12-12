package com.jiejie.fahuo.app.integration;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jiejie.fahuo.app.logistics.Kuaidi100CredentialCipher;
import com.jiejie.fahuo.app.logistics.Kuaidi100ElectronicWaybillClient;
import com.jiejie.fahuo.app.service.*;
import com.jiejie.fahuo.app.wechat.WechatPayGateway;
import com.jiejie.fahuo.auth.model.ConsumerPrincipal;
import com.jiejie.fahuo.common.exception.BusinessException;
import com.jiejie.fahuo.product.ConsumerPriceQuoteService;
import com.jiejie.fahuo.product.SchemeEPricingService;
import com.jiejie.fahuo.system.service.OperationLogService;
import com.wechat.pay.java.service.payments.model.Transaction;
import com.wechat.pay.java.service.payments.model.TransactionAmount;
import com.wechat.pay.java.service.payments.model.TransactionPayer;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * V40-2A-FINAL: real MySQL state-race regressions for Kuaidi100 waybill workflows.
 * All provider calls are deterministic fakes; no live Kuaidi100/WeChat API is called.
 */
@Testcontainers(disabledWithoutDocker = true)
class V40FinalWaybillStateRaceTest {
    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.4")
            .withDatabaseName("fahuo_v40_final_waybill")
            .withUsername("test")
            .withPassword("test");

    @RegisterExtension
    static final MysqlLockDiagnostics DIAGNOSTICS = new MysqlLockDiagnostics(MYSQL);

    private JdbcTemplate jdbc;
    private DataSourceTransactionManager tm;
    private TransactionTemplate tx;
    private int serial;

    @BeforeEach
    void migrate() {
        jdbc = new JdbcTemplate(new DriverManagerDataSource(
                MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword()));
        Flyway.configure().dataSource(jdbc.getDataSource())
                .locations("classpath:db/migration")
                .cleanDisabled(false)
                .load().clean();
        Flyway.configure().dataSource(jdbc.getDataSource())
                .locations("classpath:db/migration")
                .load().migrate();
        tm = new DataSourceTransactionManager(jdbc.getDataSource());
        tx = new TransactionTemplate(tm);
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        serial = 0;
    }

    private long id(String sql, Object... args) {
        return jdbc.queryForObject(sql, Long.class, args);
    }

    private String state(String sql, Object... args) {
        return jdbc.queryForObject(sql, String.class, args);
    }

    private String key(String prefix) {
        return prefix + "-v40-final-" + (++serial) + "-000000";
    }

    private record Buyer(ConsumerPrincipal principal, long address, String openid) {}

    private record OrderData(long id, String orderNo, BigDecimal payable, long paymentId, long taskId) {}

    private record Fixture(
            long merchantId,
            String merchantCode,
            long warehouseId,
            long skuId,
            long actor,
            long reviewer,
            ConsumerAddressService addresses,
            ConsumerOrderService orders,
            ConsumerPaymentService payments,
            AdminWarehouseService warehouses,
            AdminShippingService shipping,
            Kuaidi100AccountService accounts,
            Kuaidi100LabelService labels,
            FakeKuaidi100Client client,
            OperationLogService logs
    ) {}

    private Fixture fixture(String suffix) {
        String merchantCode = "vf" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        jdbc.update("INSERT INTO sys_merchant(merchant_code,merchant_name) VALUES(?,?)",
                merchantCode, "V40 FINAL " + suffix);
        long merchantId = id("SELECT id FROM sys_merchant WHERE merchant_code=?", merchantCode);

        for (String staff : List.of("actor", "reviewer")) {
            jdbc.update("""
                    INSERT INTO sys_staff
                    (merchant_id,username,password_hash,display_name,status,failed_login_count,password_changed_at)
                    VALUES(?,?,'test-only-hash',?,1,0,NOW(3))
                    """, merchantId, staff, staff);
        }
        long actor = id("SELECT id FROM sys_staff WHERE merchant_id=? AND username='actor'", merchantId);
        long reviewer = id("SELECT id FROM sys_staff WHERE merchant_id=? AND username='reviewer'", merchantId);

        jdbc.update("""
                INSERT INTO product(merchant_id,style_code,product_name,status,deleted,base_price)
                VALUES(?,'V40-FINAL-STYLE','V40 FINAL 测试商品',1,0,50.00)
                """, merchantId);
        long productId = id("SELECT id FROM product WHERE merchant_id=? AND style_code='V40-FINAL-STYLE'", merchantId);
        jdbc.update("""
                INSERT INTO product_sku(merchant_id,product_id,sku_code,color_name,size_name,status)
                VALUES(?,?,'V40-FINAL-SKU','black','M',1)
                """, merchantId, productId);
        long skuId = id("SELECT id FROM product_sku WHERE merchant_id=? AND sku_code='V40-FINAL-SKU'", merchantId);

        OperationLogService logs = new OperationLogService(jdbc);
        AdminWarehouseService warehouses = new AdminWarehouseService(jdbc, tm, logs);
        long warehouseId = warehouses.saveWarehouse(merchantId, null, actor,
                new AdminWarehouseService.WarehouseCommand("MAIN", "主仓", null, 1, true, 0)).id();
        jdbc.update("""
                INSERT INTO inventory
                (merchant_id,warehouse_id,sku_id,on_hand_qty,reserved_qty,cost_qty,cost_value)
                VALUES(?,?,?,5,0,5,100.00)
                """, merchantId, warehouseId, skuId);
        jdbc.update("INSERT INTO merchant_shipping_config(merchant_id,flat_shipping_fee,status) VALUES(?,0.00,1)",
                merchantId);

        ConsumerAddressService addresses = new ConsumerAddressService(jdbc, merchantCode);
        ConsumerPriceQuoteService quotes = new ConsumerPriceQuoteService(
                jdbc, new SchemeEPricingService(jdbc), merchantCode);
        ConsumerOrderService orders = new ConsumerOrderService(jdbc, quotes, addresses, merchantCode);
        ConsumerPaymentService payments = new ConsumerPaymentService(jdbc, new WechatPayGateway() {
            @Override public boolean isEnabled() { return true; }
            @Override public String appId() { return "wx-v40-final-test"; }
            @Override public String merchantId() { return "1900000001"; }
            @Override public PaymentInvocation createPrepay(String n, int f, String o, String d, String t) {
                throw new UnsupportedOperationException("test does not call WeChat");
            }
            @Override public Transaction query(String n) { throw new UnsupportedOperationException("test does not call WeChat"); }
            @Override public void close(String n) { throw new UnsupportedOperationException("test does not call WeChat"); }
            @Override public Transaction parseNotification(String s, String n, String sig, String t, String typ, String body) {
                throw new UnsupportedOperationException("test does not call WeChat");
            }
        }, orders, new ObjectMapper(), tm, merchantCode);
        AdminOrderService adminOrders = new AdminOrderService(jdbc, tm, orders, logs);
        AdminShippingService shipping = new AdminShippingService(jdbc, tm, adminOrders);

        byte[] encryptionKey = new byte[32];
        Kuaidi100CredentialCipher cipher = new Kuaidi100CredentialCipher(
                Base64.getEncoder().encodeToString(encryptionKey));
        Kuaidi100AccountService accounts = new Kuaidi100AccountService(
                jdbc, tm, logs, cipher, new ObjectMapper());
        Kuaidi100AccountService.AccountView account = accounts.saveAccount(merchantId, actor,
                new Kuaidi100AccountService.AccountCommand(
                        null, warehouseId, "shunfeng", "V40 FINAL 测试网点", true,
                        new Kuaidi100AccountService.CredentialsCommand(
                                "partner-id", "partner-key", "partner-secret", "partner-name",
                                "custom-net", "custom-tb-net", "custom-code", "custom-check-man")));
        accounts.saveSender(merchantId, actor,
                new Kuaidi100AccountService.SenderCommand(
                        warehouseId, "测试寄件人", "13800138000", "测试公司",
                        "浙江省", "杭州市", "西湖区", "测试寄件地址"));
        accounts.savePolicies(merchantId, actor, warehouseId, List.of(
                new Kuaidi100AccountService.PolicyCommand(
                        account.id(), "shunfeng", 1, true, true, "SHIPPER", "标准快递",
                        "CLOUD", "v40-final-template", null, null, "v40-final-printer",
                        "测试服装", new BigDecimal("1.000"))));

        FakeKuaidi100Client client = new FakeKuaidi100Client();
        Kuaidi100LabelService labels = new Kuaidi100LabelService(
                jdbc, tm, adminOrders, accounts, client, cipher, logs, new ObjectMapper(),
                merchantCode, "https://test.example/kuaidi100/print-callback", "v40-final-callback-salt");

        return new Fixture(merchantId, merchantCode, warehouseId, skuId, actor, reviewer,
                addresses, orders, payments, warehouses, shipping, accounts, labels, client, logs);
    }

    private Buyer buyer(Fixture f, int quantity) {
        String customerNo = key("buyer");
        jdbc.update("""
                INSERT INTO customer(merchant_id,customer_no,wx_openid,display_name,status)
                VALUES(?,?,?,?,1)
                """, f.merchantId(), customerNo, customerNo, customerNo);
        long customerId = id("SELECT id FROM customer WHERE merchant_id=? AND wx_openid=?",
                f.merchantId(), customerNo);
        ConsumerPrincipal principal = new ConsumerPrincipal(customerId, f.merchantId(), customerNo);
        jdbc.update("INSERT INTO consumer_cart(merchant_id,customer_id) VALUES(?,?)",
                f.merchantId(), customerId);
        long cartId = id("SELECT id FROM consumer_cart WHERE merchant_id=? AND customer_id=?",
                f.merchantId(), customerId);
        jdbc.update("""
                INSERT INTO consumer_cart_item(merchant_id,cart_id,sku_id,quantity,is_selected)
                VALUES(?,?,?,?,1)
                """, f.merchantId(), cartId, f.skuId(), quantity);
        var address = tx.execute(status -> f.addresses().create(principal,
                new ConsumerAddressService.AddressCommand(
                        "测试收件人", "13900139000", "浙江省", "杭州市", "西湖区", "测试收件地址", null, true)));
        return new Buyer(principal, address.id(), customerNo);
    }

    private ConsumerOrderService.OrderView checkout(Fixture f, Buyer buyer, String requestKey) {
        return tx.execute(status -> f.orders().createOrder(buyer.principal(), buyer.address(), requestKey, ""));
    }

    private Transaction payment(Fixture f, Buyer buyer, ConsumerOrderService.OrderView order) {
        String tradeNo = String.format(Locale.ROOT, "%032d", order.orderId());
        jdbc.update("""
                INSERT INTO payment_transaction
                (merchant_id,order_id,customer_id,payment_channel,attempt_no,out_trade_no,amount,currency,status)
                VALUES(?,?,?,'WECHAT',1,?,?,'CNY','PREPAY')
                """, f.merchantId(), order.orderId(), buyer.principal().customerId(),
                tradeNo, order.payableAmount());
        TransactionAmount amount = new TransactionAmount();
        amount.setCurrency("CNY");
        amount.setTotal(order.payableAmount().movePointRight(2).intValueExact());
        TransactionPayer payer = new TransactionPayer();
        payer.setOpenid(buyer.openid());
        Transaction transaction = new Transaction();
        transaction.setAppid("wx-v40-final-test");
        transaction.setMchid("1900000001");
        transaction.setOutTradeNo(tradeNo);
        transaction.setTransactionId(String.format(Locale.ROOT, "42%030d", order.orderId()));
        transaction.setTradeState(Transaction.TradeStateEnum.SUCCESS);
        transaction.setTradeType(Transaction.TradeTypeEnum.JSAPI);
        transaction.setAmount(amount);
        transaction.setPayer(payer);
        transaction.setSuccessTime(OffsetDateTime.now(ZoneOffset.ofHours(8)).toString());
        return transaction;
    }

    private OrderData paidPackedOrder(Fixture f) {
        Buyer buyer = buyer(f, 1);
        ConsumerOrderService.OrderView order = checkout(f, buyer, key("checkout"));
        f.payments().handleVerifiedNotification(payment(f, buyer, order));
        AdminShippingService.Row task = f.shipping().create(f.merchantId(), order.orderNo(), f.actor());
        long itemId = id("SELECT id FROM sales_order_item WHERE merchant_id=? AND order_id=?",
                f.merchantId(), order.orderId());
        int quantity = jdbc.queryForObject("""
                SELECT quantity FROM sales_order_item WHERE merchant_id=? AND id=?
                """, Integer.class, f.merchantId(), itemId);
        f.shipping().pack(f.merchantId(), order.orderNo(), f.actor(),
                List.of(new AdminShippingService.CheckItem(itemId, quantity)));
        long paymentId = id("""
                SELECT id FROM payment_transaction
                WHERE merchant_id=? AND order_id=? AND status='SUCCESS'
                ORDER BY id DESC LIMIT 1
                """, f.merchantId(), order.orderId());
        return new OrderData(order.orderId(), order.orderNo(), order.payableAmount(), paymentId, task.taskId());
    }

    private Kuaidi100LabelService.LabelView createLabel(Fixture f, OrderData order) {
        return f.labels().createLabel(f.merchantId(), f.actor(),
                new Kuaidi100LabelService.CreateLabelCommand(
                        order.orderNo(), "shunfeng", key("label"), new BigDecimal("1.000"), "测试服装", "V40 race test"));
    }

    private long createRefundAndRestock(Fixture f, OrderData order) {
        String outRefundNo = String.format(Locale.ROOT, "RF%030d", order.id());
        jdbc.update("""
                INSERT INTO payment_refund
                (merchant_id,payment_id,operator_id,idempotency_key,out_refund_no,refund_id,amount,reason,status)
                VALUES(?,?,?,?,?,?,?,'V40 FINAL 并发回归全额退款','SUCCESS')
                """, f.merchantId(), order.paymentId(), f.actor(), key("refund-id"),
                outRefundNo, "refund-v40-final-" + order.id(), order.payable());
        jdbc.update("""
                INSERT INTO refund_restock
                (merchant_id,order_id,request_key,reason,status,created_by)
                VALUES(?,?,?,'V40 FINAL 并发回归实物核验','PENDING',?)
                """, f.merchantId(), order.id(), key("restock"), f.actor());
        return id("SELECT id FROM refund_restock WHERE merchant_id=? AND order_id=?",
                f.merchantId(), order.id());
    }

    @Test
    void labelApplicationSuccessRacingTaskCancellationKeepsTaskAndWaybillConsistent() throws Exception {
        Fixture f = fixture("apply-cancel");
        OrderData order = paidPackedOrder(f);
        f.client().blockOrder();

        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<Kuaidi100LabelService.LabelView> applying =
                    executor.submit(() -> createLabel(f, order));
            assertTrue(f.client().awaitOrder(), "provider order call should be in flight");

            BusinessException blocked = assertThrows(BusinessException.class,
                    () -> f.shipping().cancel(f.merchantId(), order.orderNo(), f.actor(), "测试取消任务"));
            assertEquals("SHIPPING_LABEL_RESULT_UNKNOWN", blocked.getCode());
            assertEquals("PACKED", state(
                    "SELECT status FROM shipping_task WHERE merchant_id=? AND id=?",
                    f.merchantId(), order.taskId()));

            f.client().releaseOrder();
            Kuaidi100LabelService.LabelView waybill = applying.get(30, TimeUnit.SECONDS);
            assertEquals("ACTIVE", waybill.status());
            assertEquals("SUCCESS", waybill.labelOrderStatus());
            assertEquals(1L, id("""
                    SELECT COUNT(*) FROM logistics_waybill
                    WHERE merchant_id=? AND task_id=? AND provider='KUAIDI100' AND status='ACTIVE'
                    """, f.merchantId(), order.taskId()));
        } finally {
            f.client().releaseOrder();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS), "application worker should stop");
        }
        DIAGNOSTICS.verifyNoUnexpectedDeadlocks();
    }

    @Test
    void labelCancellationRacingShipmentBlocksShipmentUntilProviderCancellationFinishes() throws Exception {
        Fixture f = fixture("cancel-ship");
        OrderData order = paidPackedOrder(f);
        Kuaidi100LabelService.LabelView waybill = createLabel(f, order);
        jdbc.update("UPDATE logistics_waybill SET print_status='SUCCESS' WHERE merchant_id=? AND id=?",
                f.merchantId(), waybill.id());
        f.client().blockCancel();

        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<Kuaidi100LabelService.LabelView> cancelling =
                    executor.submit(() -> f.labels().cancel(f.merchantId(), f.actor(), waybill.id(), "测试取消面单"));
            assertTrue(f.client().awaitCancel(), "provider cancel call should be in flight");

            BusinessException blocked = assertThrows(BusinessException.class,
                    () -> f.shipping().ship(f.merchantId(), order.orderNo(), f.actor(),
                            new AdminShippingService.ShipCommand("shunfeng", "SFV40FINAL0001")));
            assertEquals("SHIPPING_LABEL_CANCEL_IN_PROGRESS", blocked.getCode());

            f.client().releaseCancel();
            Kuaidi100LabelService.LabelView cancelled = cancelling.get(30, TimeUnit.SECONDS);
            assertEquals("VOID", cancelled.status());
            assertEquals("SUCCESS", cancelled.cancelStatus());
            assertEquals("PACKED", state(
                    "SELECT status FROM shipping_task WHERE merchant_id=? AND id=?",
                    f.merchantId(), order.taskId()));
        } finally {
            f.client().releaseCancel();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS), "cancellation worker should stop");
        }
        DIAGNOSTICS.verifyNoUnexpectedDeadlocks();
    }

    @Test
    void printCallbackRacingShipmentNeverShipsBeforePrintSuccess() throws Exception {
        Fixture f = fixture("callback-ship");
        OrderData order = paidPackedOrder(f);
        Kuaidi100LabelService.LabelView waybill = createLabel(f, order);
        assertEquals("PENDING", waybill.printStatus());

        List<String> results = runTogether(List.of(
                () -> f.labels().applyLabelCallback(
                        "KD-V40-FINAL-1", "{\"status\":\"200\",\"message\":\"printed\"}", "print", "print")
                        ? "CALLBACK_OK" : "CALLBACK_FALSE",
                () -> {
                    try {
                        f.shipping().ship(f.merchantId(), order.orderNo(), f.actor(),
                                new AdminShippingService.ShipCommand("shunfeng", "SFV40FINAL0001"));
                        return "SHIPPED";
                    } catch (BusinessException ex) {
                        return ex.getCode();
                    }
                }
        ));
        assertTrue(results.contains("CALLBACK_OK"), "provider print callback should be matched");
        assertTrue(results.contains("SHIPPED") || results.contains("SHIPPING_LABEL_PRINT_PENDING"),
                "shipment may win only after callback success, otherwise it must be blocked");
        assertEquals("SUCCESS", state(
                "SELECT print_status FROM logistics_waybill WHERE merchant_id=? AND id=?",
                f.merchantId(), waybill.id()));

        String taskStatus = state(
                "SELECT status FROM shipping_task WHERE merchant_id=? AND id=?",
                f.merchantId(), order.taskId());
        assertTrue(List.of("PACKED", "SHIPPED").contains(taskStatus));
        if ("PACKED".equals(taskStatus)) {
            f.shipping().ship(f.merchantId(), order.orderNo(), f.actor(),
                    new AdminShippingService.ShipCommand("shunfeng", "SFV40FINAL0001"));
        }
        assertEquals("SHIPPED", state(
                "SELECT status FROM shipping_task WHERE merchant_id=? AND id=?",
                f.merchantId(), order.taskId()));
        assertEquals("SHIPPED", state(
                "SELECT fulfillment_status FROM sales_order WHERE merchant_id=? AND id=?",
                f.merchantId(), order.id()));
        DIAGNOSTICS.verifyNoUnexpectedDeadlocks();
    }

    @Test
    void refundRestockRacingUnknownLabelApplicationDoesNotRestoreInventoryOrCreateWaybill() throws Exception {
        Fixture f = fixture("refund-label");
        OrderData order = paidPackedOrder(f);
        long onHandBefore = id("""
                SELECT on_hand_qty FROM inventory
                WHERE merchant_id=? AND warehouse_id=? AND sku_id=?
                """, f.merchantId(), f.warehouseId(), f.skuId());
        f.client().blockOrder();

        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<Kuaidi100LabelService.LabelView> applying =
                    executor.submit(() -> createLabel(f, order));
            assertTrue(f.client().awaitOrder(), "provider order call should be in flight");
            long restockId = createRefundAndRestock(f, order);

            AdminRefundRestockService restock = new AdminRefundRestockService(
                    jdbc, tm, f.warehouses(), f.logs());
            BusinessException blocked = assertThrows(BusinessException.class,
                    () -> restock.review(f.merchantId(), restockId, f.reviewer(), true, true, "测试退款复核"));
            assertEquals("RESTOCK_LABEL_RESULT_UNKNOWN", blocked.getCode());
            assertEquals("PENDING", state(
                    "SELECT status FROM refund_restock WHERE merchant_id=? AND id=?",
                    f.merchantId(), restockId));
            assertEquals(onHandBefore, id("""
                    SELECT on_hand_qty FROM inventory
                    WHERE merchant_id=? AND warehouse_id=? AND sku_id=?
                    """, f.merchantId(), f.warehouseId(), f.skuId()));

            f.client().releaseOrder();
            ExecutionException failure = assertThrows(ExecutionException.class,
                    () -> applying.get(30, TimeUnit.SECONDS));
            assertInstanceOf(BusinessException.class, failure.getCause());
            assertEquals("KUAIDI100_LABEL_LOCAL_STATE_CHANGED",
                    ((BusinessException) failure.getCause()).getCode());
            assertEquals("UNKNOWN", state(
                    "SELECT status FROM logistics_label_order WHERE merchant_id=? AND task_id=?",
                    f.merchantId(), order.taskId()));
            assertEquals("LOCAL_STATE_CHANGED", state(
                    "SELECT provider_code FROM logistics_label_order WHERE merchant_id=? AND task_id=?",
                    f.merchantId(), order.taskId()));
            assertEquals("SFV40FINAL0001", state(
                    "SELECT tracking_no FROM logistics_label_order WHERE merchant_id=? AND task_id=?",
                    f.merchantId(), order.taskId()));
            assertEquals("KD-V40-FINAL-1", state(
                    "SELECT kuaidi100_task_id FROM logistics_label_order WHERE merchant_id=? AND task_id=?",
                    f.merchantId(), order.taskId()));
            assertEquals(0L, id("""
                    SELECT COUNT(*) FROM logistics_waybill
                    WHERE merchant_id=? AND task_id=? AND provider='KUAIDI100'
                    """, f.merchantId(), order.taskId()));
            assertEquals(onHandBefore, id("""
                    SELECT on_hand_qty FROM inventory
                    WHERE merchant_id=? AND warehouse_id=? AND sku_id=?
                    """, f.merchantId(), f.warehouseId(), f.skuId()));
        } finally {
            f.client().releaseOrder();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS), "application worker should stop");
        }
        DIAGNOSTICS.verifyNoUnexpectedDeadlocks();
    }


    @Test
    void simultaneousWaybillCancellationAndShipmentHaveOneConsistentWinner() throws Exception {
        Fixture f=fixture("cancel-ship-simultaneous");
        OrderData order=paidPackedOrder(f);
        Kuaidi100LabelService.LabelView waybill=createLabel(f,order);
        jdbc.update("UPDATE logistics_waybill SET print_status='SUCCESS' WHERE merchant_id=? AND id=?",
                f.merchantId(),waybill.id());
        f.client().blockCancel();

        ExecutorService executor=Executors.newFixedThreadPool(2);
        CountDownLatch ready=new CountDownLatch(2);
        CountDownLatch start=new CountDownLatch(1);
        Future<String> cancelling=executor.submit(()->{
            ready.countDown();
            if(!start.await(15,TimeUnit.SECONDS))throw new IllegalStateException("cancel start barrier timeout");
            try {
                Kuaidi100LabelService.LabelView result=
                        f.labels().cancel(f.merchantId(),f.actor(),waybill.id(),"同步并发取消测试");
                assertEquals("VOID",result.status());
                assertEquals("SUCCESS",result.cancelStatus());
                return "CANCELLED";
            } catch(BusinessException ex) {
                return ex.getCode();
            }
        });
        Future<String> shipping=executor.submit(()->{
            ready.countDown();
            if(!start.await(15,TimeUnit.SECONDS))throw new IllegalStateException("ship start barrier timeout");
            try {
                f.shipping().ship(f.merchantId(),order.orderNo(),f.actor(),
                        new AdminShippingService.ShipCommand("shunfeng","SFV40FINAL0001"));
                return "SHIPPED";
            } catch(BusinessException ex) {
                return ex.getCode();
            }
        });

        try {
            assertTrue(ready.await(10,TimeUnit.SECONDS),"cancel and ship workers should be ready together");
            start.countDown();
            // Keep the provider call outside database locks while the competing shipment runs.
            f.client().awaitCancel(5,TimeUnit.SECONDS);
            f.client().releaseCancel();

            String cancelResult=cancelling.get(30,TimeUnit.SECONDS);
            String shipResult=shipping.get(30,TimeUnit.SECONDS);
            if("CANCELLED".equals(cancelResult)) {
                assertTrue(List.of("SHIPPING_LABEL_CANCEL_IN_PROGRESS","SHIPPING_WAYBILL_DUPLICATE").contains(shipResult),
                        "a successful cancellation must prevent shipment with the cancelled tracking number");
                assertEquals("VOID",state("SELECT status FROM logistics_waybill WHERE merchant_id=? AND id=?",
                        f.merchantId(),waybill.id()));
                assertEquals("SUCCESS",state("SELECT cancel_status FROM logistics_waybill WHERE merchant_id=? AND id=?",
                        f.merchantId(),waybill.id()));
                assertEquals("PACKED",state("SELECT status FROM shipping_task WHERE merchant_id=? AND id=?",
                        f.merchantId(),order.taskId()));
                assertEquals("UNFULFILLED",state("SELECT fulfillment_status FROM sales_order WHERE merchant_id=? AND id=?",
                        f.merchantId(),order.id()));
            } else {
                assertEquals("KUAIDI100_CANCEL_SHIPPED",cancelResult,
                        "if shipment wins the order lock, the provider cancellation must not be sent");
                assertEquals("SHIPPED",shipResult);
                assertEquals("ACTIVE",state("SELECT status FROM logistics_waybill WHERE merchant_id=? AND id=?",
                        f.merchantId(),waybill.id()));
                assertEquals("SHIPPED",state("SELECT status FROM shipping_task WHERE merchant_id=? AND id=?",
                        f.merchantId(),order.taskId()));
                assertEquals("SHIPPED",state("SELECT fulfillment_status FROM sales_order WHERE merchant_id=? AND id=?",
                        f.merchantId(),order.id()));
            }
        } finally {
            start.countDown();
            f.client().releaseCancel();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(10,TimeUnit.SECONDS),"simultaneous cancel/ship workers should stop");
        }
        DIAGNOSTICS.verifyNoUnexpectedDeadlocks();
    }

    @Test
    void successfulButUnlinkedLabelBlocksCancelledTaskReopenAndCancellationRetry() throws Exception {
        Fixture f = fixture("orphan-label-reopen");
        OrderData order = paidPackedOrder(f);
        Kuaidi100LabelService.LabelView waybill = createLabel(f, order);

        jdbc.update("DELETE FROM logistics_waybill WHERE merchant_id=? AND id=?",
                f.merchantId(), waybill.id());
        jdbc.update("UPDATE shipping_task SET status='CANCELLED' WHERE merchant_id=? AND id=?",
                f.merchantId(), order.taskId());

        BusinessException reopen = assertThrows(BusinessException.class,
                () -> f.shipping().create(f.merchantId(), order.orderNo(), f.actor()));
        assertEquals("SHIPPING_LABEL_RESULT_UNKNOWN", reopen.getCode());

        BusinessException cancelAgain = assertThrows(BusinessException.class,
                () -> f.shipping().cancel(f.merchantId(), order.orderNo(), f.actor(), "重试取消已取消任务"));
        assertEquals("SHIPPING_LABEL_RESULT_UNKNOWN", cancelAgain.getCode());
        assertEquals("CANCELLED", state(
                "SELECT status FROM shipping_task WHERE merchant_id=? AND id=?",
                f.merchantId(), order.taskId()));
        assertEquals("SUCCESS", state(
                "SELECT status FROM logistics_label_order WHERE merchant_id=? AND task_id=?",
                f.merchantId(), order.taskId()));
        DIAGNOSTICS.verifyNoUnexpectedDeadlocks();
    }

    @Test
    void successfulButUnlinkedLabelBlocksRefundRestockForCancelledTask() throws Exception {
        Fixture f = fixture("orphan-label-restock");
        OrderData order = paidPackedOrder(f);
        Kuaidi100LabelService.LabelView waybill = createLabel(f, order);
        long onHandBefore = id("""
                SELECT on_hand_qty FROM inventory
                WHERE merchant_id=? AND warehouse_id=? AND sku_id=?
                """, f.merchantId(), f.warehouseId(), f.skuId());

        jdbc.update("DELETE FROM logistics_waybill WHERE merchant_id=? AND id=?",
                f.merchantId(), waybill.id());
        jdbc.update("UPDATE shipping_task SET status='CANCELLED' WHERE merchant_id=? AND id=?",
                f.merchantId(), order.taskId());
        long restockId = createRefundAndRestock(f, order);

        AdminRefundRestockService restock = new AdminRefundRestockService(
                jdbc, tm, f.warehouses(), f.logs());
        BusinessException blocked = assertThrows(BusinessException.class,
                () -> restock.review(f.merchantId(), restockId, f.reviewer(), true, true, "核对遗留面单"));
        assertEquals("RESTOCK_LABEL_UNRESOLVED", blocked.getCode());
        assertEquals("PENDING", state(
                "SELECT status FROM refund_restock WHERE merchant_id=? AND id=?",
                f.merchantId(), restockId));
        assertEquals(onHandBefore, id("""
                SELECT on_hand_qty FROM inventory
                WHERE merchant_id=? AND warehouse_id=? AND sku_id=?
                """, f.merchantId(), f.warehouseId(), f.skuId()));
        DIAGNOSTICS.verifyNoUnexpectedDeadlocks();
    }

    private static <T> List<T> runTogether(List<Callable<T>> tasks) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(tasks.size());
        CountDownLatch ready = new CountDownLatch(tasks.size());
        CountDownLatch start = new CountDownLatch(1);
        List<Future<T>> futures = new ArrayList<>();
        try {
            for (Callable<T> task : tasks) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    if (!start.await(15, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("concurrency start barrier timeout");
                    }
                    return task.call();
                }));
            }
            assertTrue(ready.await(15, TimeUnit.SECONDS), "all concurrency workers should be ready");
            start.countDown();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(45);
            List<T> result = new ArrayList<>();
            for (Future<T> future : futures) {
                result.add(future.get(Math.max(1, deadline - System.nanoTime()), TimeUnit.NANOSECONDS));
            }
            return result;
        } finally {
            start.countDown();
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS), "concurrency workers should stop");
        }
    }

    private static final class FakeKuaidi100Client extends Kuaidi100ElectronicWaybillClient {
        private volatile CountDownLatch orderEntered = new CountDownLatch(0);
        private volatile CountDownLatch orderRelease = new CountDownLatch(0);
        private volatile CountDownLatch cancelEntered = new CountDownLatch(0);
        private volatile CountDownLatch cancelRelease = new CountDownLatch(0);

        FakeKuaidi100Client() {
            super(false, "", "", "https://api.kuaidi100.com/label/order",
                    "https://api.kuaidi100.com/label/order",
                    "https://api.kuaidi100.com/label/order", new ObjectMapper());
        }

        void blockOrder() {
            orderEntered = new CountDownLatch(1);
            orderRelease = new CountDownLatch(1);
        }

        boolean awaitOrder() throws InterruptedException {
            return orderEntered.await(15, TimeUnit.SECONDS);
        }

        void releaseOrder() {
            orderRelease.countDown();
        }

        void blockCancel() {
            cancelEntered = new CountDownLatch(1);
            cancelRelease = new CountDownLatch(1);
        }

        boolean awaitCancel() throws InterruptedException {
            return awaitCancel(15, TimeUnit.SECONDS);
        }

        boolean awaitCancel(long timeout, TimeUnit unit) throws InterruptedException {
            return cancelEntered.await(timeout, unit);
        }

        void releaseCancel() {
            cancelRelease.countDown();
        }

        @Override
        public boolean enabled() {
            return true;
        }

        @Override
        public LabelOrderResponse order(java.util.Map<String, Object> parameters) {
            orderEntered.countDown();
            awaitProvider(orderRelease, "order");
            return new LabelOrderResponse(
                    "SFV40FINAL0001", "KD-V40-FINAL-1", "SF-CARRIER-ORDER-1",
                    null, null, null, null, "200", "success");
        }

        @Override
        public void cancel(java.util.Map<String, Object> parameters) {
            cancelEntered.countDown();
            awaitProvider(cancelRelease, "cancel");
        }

        private static void awaitProvider(CountDownLatch latch, String action) {
            try {
                if (!latch.await(20, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("fake provider " + action + " release timeout");
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("fake provider " + action + " interrupted", ex);
            }
        }
    }
}
