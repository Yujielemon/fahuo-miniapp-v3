package com.jiejie.fahuo.app.integration;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jiejie.fahuo.app.logistics.FakeKuaidi100Client;
import com.jiejie.fahuo.app.logistics.FakeKuaidi100LogisticsGateway;
import com.jiejie.fahuo.app.logistics.Kuaidi100CredentialCipher;
import com.jiejie.fahuo.app.logistics.Kuaidi100LogisticsGateway;
import com.jiejie.fahuo.app.logistics.Kuaidi100ElectronicWaybillClient;
import com.jiejie.fahuo.app.logistics.Kuaidi100SubscriptionOutboxWorker;
import com.jiejie.fahuo.app.service.AdminFulfillmentService;
import com.jiejie.fahuo.app.service.AdminLogisticsService;
import com.jiejie.fahuo.app.service.AdminOrderService;
import com.jiejie.fahuo.app.service.AdminShippingService;
import com.jiejie.fahuo.app.service.AdminWarehouseService;
import com.jiejie.fahuo.app.service.ConsumerAddressService;
import com.jiejie.fahuo.app.service.ConsumerOrderService;
import com.jiejie.fahuo.app.service.ConsumerPaymentService;
import com.jiejie.fahuo.app.service.Kuaidi100AccountService;
import com.jiejie.fahuo.app.service.Kuaidi100LabelService;
import com.jiejie.fahuo.app.wechat.WechatLogisticsGateway.Track;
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
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * V47: business-level tests for the Kuaidi100 waybill / logistics flows.
 *
 * <p>Items (user-confirmed 2026-12-10): (1) Fake Provider for the real Kuaidi100
 * API; (2) label application success / rejection / timeout UNKNOWN; (3) UNKNOWN
 * reconcile against the original request, no duplicate order; (4) reconcile and
 * safe recovery after a cancel UNKNOWN; (5) shipment blocked until print succeeds;
 * (6) label cancel racing shipment; (7) track callback racing manual query;
 * (8) multi-warehouse / multi-package / multi-carrier full order; (9) Worker
 * retry, crash recovery and duplicate subscription.
 *
 * <p>All provider calls go through the in-test fakes; the real Kuaidi100 API is
 * never called and no real test quota is consumed. Runs against a scratch MySQL
 * given by -Dv47.test.jdbc.url (user/password default "test"/"test"). Skipped
 * when the property is absent, so CI without that database is unaffected.
 * Never point it at the live fahuo_v3_test database.
 */
class V47LogisticsBusinessTest {

    private JdbcTemplate freshDatabase() {
        String url = System.getProperty("v47.test.jdbc.url");
        Assumptions.assumeTrue(url != null && !url.isBlank(), "V47 scratch MySQL not configured");
        JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(url,
                System.getProperty("v47.test.jdbc.user", "test"),
                System.getProperty("v47.test.jdbc.password", "test")));
        Flyway.configure().dataSource(jdbc.getDataSource()).locations("classpath:db/migration")
                .cleanDisabled(false).load().clean();
        Flyway.configure().dataSource(jdbc.getDataSource()).locations("classpath:db/migration")
                .load().migrate();
        return jdbc;
    }

    private record OrderData(long id, String orderNo, BigDecimal payable, long taskId) {}

    private record Fixture(
            JdbcTemplate jdbc, long merchantId, String merchantCode,
            long warehouseId, long warehouse2Id, long skuId, long sku2Id,
            long actor, ConsumerAddressService addresses, ConsumerOrderService orders,
            ConsumerPaymentService payments, AdminOrderService adminOrders,
            AdminShippingService shipping, AdminLogisticsService logistics,
            AdminFulfillmentService fulfillment, Kuaidi100AccountService accounts,
            Kuaidi100LabelService labels, FakeKuaidi100Client client,
            FakeKuaidi100LogisticsGateway gateway, Kuaidi100SubscriptionOutboxWorker worker,
            int serial) {}

    private int serial;

    private String key(String prefix) {
        return prefix + "-v47-" + (++serial) + "-000000";
    }

    private long id(JdbcTemplate jdbc, String sql, Object... args) {
        return jdbc.queryForObject(sql, Long.class, args);
    }

    private String state(JdbcTemplate jdbc, String sql, Object... args) {
        return jdbc.queryForObject(sql, String.class, args);
    }

    private Fixture fixture(String printType) {
        return fixture(printType, false);
    }

    private Fixture fixture(String printType, boolean multiSku) {
        JdbcTemplate jdbc = freshDatabase();
        serial = 0;
        String merchantCode = "v47log" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        jdbc.update("INSERT INTO sys_merchant(merchant_code,merchant_name) VALUES(?,?)",
                merchantCode, "V47 logistics test");
        long merchantId = id(jdbc, "SELECT id FROM sys_merchant WHERE merchant_code=?", merchantCode);
        jdbc.update("""
                INSERT INTO sys_staff
                (merchant_id,username,password_hash,display_name,status,failed_login_count,password_changed_at)
                VALUES(?,?,'test-only-hash',?,1,0,NOW(3))
                """, merchantId, "actor", "actor");
        long actor = id(jdbc, "SELECT id FROM sys_staff WHERE merchant_id=? AND username='actor'", merchantId);

        jdbc.update("""
                INSERT INTO product(merchant_id,style_code,product_name,status,deleted,base_price)
                VALUES(?,'V47-LOG-STYLE','V47物流测试商品',1,0,50.00)
                """, merchantId);
        long productId = id(jdbc, "SELECT id FROM product WHERE merchant_id=? AND style_code='V47-LOG-STYLE'", merchantId);
        jdbc.update("""
                INSERT INTO product_sku(merchant_id,product_id,sku_code,color_name,size_name,status)
                VALUES(?,?,'V47-LOG-SKU','black','M',1)
                """, merchantId, productId);
        long skuId = id(jdbc, "SELECT id FROM product_sku WHERE merchant_id=? AND sku_code='V47-LOG-SKU'", merchantId);
        long sku2Id = -1;
        if (multiSku) {
            jdbc.update("""
                    INSERT INTO product_sku(merchant_id,product_id,sku_code,color_name,size_name,status)
                    VALUES(?,?,'V47-LOG-SKU2','white','L',1)
                    """, merchantId, productId);
            sku2Id = id(jdbc, "SELECT id FROM product_sku WHERE merchant_id=? AND sku_code='V47-LOG-SKU2'", merchantId);
        }

        OperationLogService logs = new OperationLogService(jdbc);
        DataSourceTransactionManager tm = new DataSourceTransactionManager(jdbc.getDataSource());
        AdminWarehouseService warehouses = new AdminWarehouseService(jdbc, tm, logs);
        long warehouseId = warehouses.saveWarehouse(merchantId, null, actor,
                new AdminWarehouseService.WarehouseCommand("MAIN", "主仓", null, 1, true, 0)).id();
        long warehouse2Id = warehouses.saveWarehouse(merchantId, null, actor,
                new AdminWarehouseService.WarehouseCommand("WH2", "第二仓", null, 1, false, 1)).id();
        jdbc.update("""
                INSERT INTO inventory
                (merchant_id,warehouse_id,sku_id,on_hand_qty,reserved_qty,cost_qty,cost_value)
                VALUES(?,?,?,10,0,10,100.00)
                """, merchantId, warehouseId, skuId);
        if (multiSku) {
            // SKU A lives only in WH1, SKU B only in WH2: any full order must split.
            jdbc.update("""
                    INSERT INTO inventory
                    (merchant_id,warehouse_id,sku_id,on_hand_qty,reserved_qty,cost_qty,cost_value)
                    VALUES(?,?,?,10,0,10,100.00)
                    """, merchantId, warehouse2Id, sku2Id);
        } else {
            jdbc.update("""
                    INSERT INTO inventory
                    (merchant_id,warehouse_id,sku_id,on_hand_qty,reserved_qty,cost_qty,cost_value)
                    VALUES(?,?,?,10,0,10,100.00)
                    """, merchantId, warehouse2Id, skuId);
        }
        jdbc.update("INSERT INTO merchant_shipping_config(merchant_id,flat_shipping_fee,status) VALUES(?,0.00,1)",
                merchantId);

        ConsumerAddressService addresses = new ConsumerAddressService(jdbc, merchantCode);
        ConsumerPriceQuoteService quotes = new ConsumerPriceQuoteService(
                jdbc, new SchemeEPricingService(jdbc), merchantCode);
        ConsumerOrderService orders = new ConsumerOrderService(jdbc, quotes, addresses, merchantCode);
        ConsumerPaymentService payments = new ConsumerPaymentService(jdbc, new WechatPayGateway() {
            @Override public boolean isEnabled() { return true; }
            @Override public String appId() { return "wx-v47-log-test"; }
            @Override public String merchantId() { return "1900000001"; }
            @Override public PaymentInvocation createPrepay(String n, int v, String o, String d, String t) {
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
        AdminLogisticsService logistics = new AdminLogisticsService(jdbc, tm, adminOrders, logs);
        AdminFulfillmentService fulfillment = new AdminFulfillmentService(jdbc, tm, adminOrders, logs);

        byte[] encryptionKey = new byte[32];
        Kuaidi100CredentialCipher cipher = new Kuaidi100CredentialCipher(
                Base64.getEncoder().encodeToString(encryptionKey));
        Kuaidi100AccountService accounts = new Kuaidi100AccountService(
                jdbc, tm, logs, cipher, new ObjectMapper());
        setupCarrier(accounts, merchantId, actor, warehouseId, "shunfeng", printType);
        accounts.saveSender(merchantId, actor,
                new Kuaidi100AccountService.SenderCommand(
                        warehouseId, "测试寄件人", "13800138000", "测试公司",
                        "浙江省", "杭州市", "西湖区", "测试寄件地址"));
        accounts.saveSender(merchantId, actor,
                new Kuaidi100AccountService.SenderCommand(
                        warehouse2Id, "第二仓寄件人", "13800138001", "测试公司",
                        "浙江省", "杭州市", "西湖区", "第二仓寄件地址"));

        FakeKuaidi100Client client = new FakeKuaidi100Client();
        Kuaidi100LabelService labels = new Kuaidi100LabelService(
                jdbc, tm, adminOrders, accounts, client, cipher, logs, new ObjectMapper(),
                merchantCode, "https://test.example/kuaidi100/print-callback", "v47-test-callback-salt");
        FakeKuaidi100LogisticsGateway gateway = new FakeKuaidi100LogisticsGateway();
        Kuaidi100SubscriptionOutboxWorker worker = new Kuaidi100SubscriptionOutboxWorker(
                jdbc, tm, gateway, logs, true, 10);

        return new Fixture(jdbc, merchantId, merchantCode, warehouseId, warehouse2Id,
                skuId, sku2Id, actor, addresses, orders, payments, adminOrders,
                shipping, logistics, fulfillment, accounts, labels, client, gateway, worker, serial);
    }

    private void setupCarrier(Kuaidi100AccountService accounts, long merchantId, long actor,
                              long warehouseId, String carrier, String printType) {
        Kuaidi100AccountService.AccountView account = accounts.saveAccount(merchantId, actor,
                new Kuaidi100AccountService.AccountCommand(
                        null, warehouseId, carrier, "V47测试网点-" + carrier, true,
                        new Kuaidi100AccountService.CredentialsCommand(
                                "partner-id", "partner-key", "partner-secret", "partner-name",
                                "custom-net", "custom-tb-net", "custom-code", "custom-check-man")));
        accounts.savePolicies(merchantId, actor, warehouseId, List.of(
                new Kuaidi100AccountService.PolicyCommand(
                        account.id(), carrier, 1, true, true, "SHIPPER", "标准快递",
                        printType, "v47-test-template", null, null, "v47-test-printer",
                        "测试服装", new BigDecimal("1.000"))));
    }

    private record Buyer(ConsumerPrincipal principal, long address, String openid) {}

    private Buyer buyer(Fixture f, Map<Long, Integer> quantities) {
        String customerNo = key("buyer");
        f.jdbc().update("""
                INSERT INTO customer(merchant_id,customer_no,wx_openid,display_name,status)
                VALUES(?,?,?,?,1)
                """, f.merchantId(), customerNo, customerNo, customerNo);
        long customerId = id(f.jdbc(), "SELECT id FROM customer WHERE merchant_id=? AND wx_openid=?",
                f.merchantId(), customerNo);
        ConsumerPrincipal principal = new ConsumerPrincipal(customerId, f.merchantId(), customerNo);
        f.jdbc().update("INSERT INTO consumer_cart(merchant_id,customer_id) VALUES(?,?)",
                f.merchantId(), customerId);
        long cartId = id(f.jdbc(), "SELECT id FROM consumer_cart WHERE merchant_id=? AND customer_id=?",
                f.merchantId(), customerId);
        for (var entry : quantities.entrySet()) {
            f.jdbc().update("""
                    INSERT INTO consumer_cart_item(merchant_id,cart_id,sku_id,quantity,is_selected)
                    VALUES(?,?,?,?,1)
                    """, f.merchantId(), cartId, entry.getKey(), entry.getValue());
        }
        TransactionTemplate tx = new TransactionTemplate(
                new DataSourceTransactionManager(f.jdbc().getDataSource()));
        var address = tx.execute(status -> f.addresses().create(principal,
                new ConsumerAddressService.AddressCommand(
                        "测试收件人", "13900139000", "浙江省", "杭州市", "西湖区", "测试收件地址", null, true)));
        return new Buyer(principal, address.id(), customerNo);
    }

    private ConsumerOrderService.OrderView checkout(Fixture f, Buyer buyer) {
        TransactionTemplate tx = new TransactionTemplate(
                new DataSourceTransactionManager(f.jdbc().getDataSource()));
        return tx.execute(status -> f.orders().createOrder(buyer.principal(), buyer.address(), key("checkout"), ""));
    }

    private void pay(Fixture f, Buyer buyer, ConsumerOrderService.OrderView order) {
        String tradeNo = String.format(Locale.ROOT, "%032d", order.orderId());
        f.jdbc().update("""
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
        transaction.setAppid("wx-v47-log-test");
        transaction.setMchid("1900000001");
        transaction.setOutTradeNo(tradeNo);
        transaction.setTransactionId(String.format(Locale.ROOT, "42%030d", order.orderId()));
        transaction.setTradeState(Transaction.TradeStateEnum.SUCCESS);
        transaction.setTradeType(Transaction.TradeTypeEnum.JSAPI);
        transaction.setAmount(amount);
        transaction.setPayer(payer);
        transaction.setSuccessTime(OffsetDateTime.now(ZoneOffset.ofHours(8)).toString());
        f.payments().handleVerifiedNotification(transaction);
    }

    private OrderData paidPackedOrder(Fixture f) {
        Buyer buyer = buyer(f, Map.of(f.skuId(), 1));
        ConsumerOrderService.OrderView order = checkout(f, buyer);
        pay(f, buyer, order);
        AdminShippingService.Row task = f.shipping().create(f.merchantId(), order.orderNo(), f.actor());
        long itemId = id(f.jdbc(), "SELECT id FROM sales_order_item WHERE merchant_id=? AND order_id=?",
                f.merchantId(), order.orderId());
        int quantity = f.jdbc().queryForObject("""
                SELECT quantity FROM sales_order_item WHERE merchant_id=? AND id=?
                """, Integer.class, f.merchantId(), itemId);
        f.shipping().pack(f.merchantId(), order.orderNo(), f.actor(),
                List.of(new AdminShippingService.CheckItem(itemId, quantity)));
        return new OrderData(order.orderId(), order.orderNo(), order.payableAmount(), task.taskId());
    }

    private Kuaidi100LabelService.LabelView createLabel(Fixture f, OrderData order, String carrier) {
        return f.labels().createLabel(f.merchantId(), f.actor(),
                new Kuaidi100LabelService.CreateLabelCommand(
                        order.orderNo(), carrier, key("label"), new BigDecimal("1.000"), "测试服装", "V47 business test"));
    }

    private long labelOrderId(Fixture f, OrderData order) {
        return id(f.jdbc(), """
                SELECT id FROM logistics_label_order
                WHERE merchant_id=? AND task_id=? ORDER BY id DESC LIMIT 1
                """, f.merchantId(), order.taskId());
    }

    private void markPrintSuccess(Fixture f, long waybillId) {
        f.jdbc().update("UPDATE logistics_waybill SET print_status='SUCCESS' WHERE merchant_id=? AND id=?",
                f.merchantId(), waybillId);
    }

    private OrderData paidPackedShippedOrder(Fixture f, String trackingNo) {
        OrderData order = paidPackedOrder(f);
        f.client().setNextTrackingNo(trackingNo);
        Kuaidi100LabelService.LabelView waybill = createLabel(f, order, "shunfeng");
        markPrintSuccess(f, waybill.id());
        f.shipping().ship(f.merchantId(), order.orderNo(), f.actor(),
                new AdminShippingService.ShipCommand("shunfeng", trackingNo));
        return order;
    }

    // ---- Item 1: Fake Provider ----

    @Test
    void fakeProviderAnswersLabelOrderWithoutRealApiCall() {
        Fixture f = fixture("CLOUD");
        OrderData order = paidPackedOrder(f);
        f.client().setNextTrackingNo("SFV47FAKE0001");
        f.client().setNextTaskId("KD-V47-FAKE-1");
        f.client().setNextLabelUrl("https://poll.kuaidi100.com/label/fake-1");
        Kuaidi100LabelService.LabelView waybill = createLabel(f, order, "shunfeng");
        assertEquals("ACTIVE", waybill.status());
        assertEquals("SFV47FAKE0001", waybill.trackingNo());
        assertEquals("KD-V47-FAKE-1", waybill.providerTaskId());
        assertEquals(1, f.client().orderCalls());
        assertEquals(0, f.client().cancelCalls());
        // The fake records the exact provider parameters, so reconcile tests can
        // prove the original request is replayed rather than rebuilt.
        assertEquals(1, f.client().orderParameters().size());
        assertEquals("shunfeng", f.client().orderParameters().get(0).get("kuaidicom"));
    }

    // ---- Item 2: label application success / rejection / timeout ----

    @Test
    void labelApplicationSuccessCreatesActiveWaybill() {
        Fixture f = fixture("CLOUD");
        OrderData order = paidPackedOrder(f);
        Kuaidi100LabelService.LabelView waybill = createLabel(f, order, "shunfeng");
        assertEquals("ACTIVE", waybill.status());
        assertEquals("SUCCESS", waybill.labelOrderStatus());
        assertEquals("shunfeng", waybill.carrierCode());
        assertEquals("SUCCESS", state(f.jdbc(), """
                SELECT status FROM logistics_label_order WHERE merchant_id=? AND task_id=?
                """, f.merchantId(), order.taskId()));
        assertEquals("PENDING", waybill.printStatus());
    }

    @Test
    void labelApplicationRejectionMarksAttemptFailedWithoutWaybill() {
        Fixture f = fixture("CLOUD");
        OrderData order = paidPackedOrder(f);
        f.client().setOrderMode(FakeKuaidi100Client.Mode.REJECT);
        f.client().setReject("40029", "fake balance insufficient");
        BusinessException rejected = assertThrows(BusinessException.class,
                () -> createLabel(f, order, "shunfeng"));
        assertEquals("KUAIDI100_LABEL_REJECTED", rejected.getCode());
        assertEquals("FAILED", state(f.jdbc(), """
                SELECT status FROM logistics_label_order WHERE merchant_id=? AND task_id=?
                """, f.merchantId(), order.taskId()));
        assertEquals("40029", state(f.jdbc(), """
                SELECT provider_code FROM logistics_label_order WHERE merchant_id=? AND task_id=?
                """, f.merchantId(), order.taskId()));
        assertEquals(0L, id(f.jdbc(), """
                SELECT COUNT(*) FROM logistics_waybill WHERE merchant_id=? AND task_id=?
                """, f.merchantId(), order.taskId()));
    }

    @Test
    void labelApplicationTimeoutBecomesUnknownWithoutWaybill() {
        Fixture f = fixture("CLOUD");
        OrderData order = paidPackedOrder(f);
        f.client().setOrderMode(FakeKuaidi100Client.Mode.TIMEOUT);
        BusinessException unknown = assertThrows(BusinessException.class,
                () -> createLabel(f, order, "shunfeng"));
        assertEquals("KUAIDI100_LABEL_UNKNOWN", unknown.getCode());
        assertEquals("UNKNOWN", state(f.jdbc(), """
                SELECT status FROM logistics_label_order WHERE merchant_id=? AND task_id=?
                """, f.merchantId(), order.taskId()));
        assertEquals("NETWORK_UNKNOWN", state(f.jdbc(), """
                SELECT provider_code FROM logistics_label_order WHERE merchant_id=? AND task_id=?
                """, f.merchantId(), order.taskId()));
        assertEquals(0L, id(f.jdbc(), """
                SELECT COUNT(*) FROM logistics_waybill WHERE merchant_id=? AND task_id=?
                """, f.merchantId(), order.taskId()));
    }

    @Test
    void labelApplicationFallsBackToSecondCarrierOnRejection() {
        Fixture f = fixture("CLOUD");
        // savePolicies replaces the whole policy set of a warehouse, so both
        // carriers must be saved in one call (a second call would wipe shunfeng).
        Kuaidi100AccountService.AccountView zhongtong = f.accounts().saveAccount(f.merchantId(), f.actor(),
                new Kuaidi100AccountService.AccountCommand(
                        null, f.warehouseId(), "zhongtong", "V47测试网点-zhongtong", true,
                        new Kuaidi100AccountService.CredentialsCommand(
                                "partner-id", "partner-key", "partner-secret", "partner-name",
                                "custom-net", "custom-tb-net", "custom-code", "custom-check-man")));
        long shunfengAccountId = id(f.jdbc(), """
                SELECT id FROM logistics_carrier_account
                WHERE merchant_id=? AND warehouse_id=? AND carrier_code='shunfeng'
                """, f.merchantId(), f.warehouseId());
        f.accounts().savePolicies(f.merchantId(), f.actor(), f.warehouseId(), List.of(
                new Kuaidi100AccountService.PolicyCommand(
                        shunfengAccountId, "shunfeng", 1, true, true, "SHIPPER", "标准快递",
                        "CLOUD", "v47-test-template", null, null, "v47-test-printer",
                        "测试服装", new BigDecimal("1.000")),
                new Kuaidi100AccountService.PolicyCommand(
                        zhongtong.id(), "zhongtong", 2, true, true, "SHIPPER", "标准快递",
                        "CLOUD", "v47-test-template", null, null, "v47-test-printer",
                        "测试服装", new BigDecimal("1.000"))));
        OrderData order = paidPackedOrder(f);
        f.client().setOrderModeForCarrier("shunfeng", FakeKuaidi100Client.Mode.REJECT);
        f.client().setOrderModeForCarrier("zhongtong", FakeKuaidi100Client.Mode.SUCCESS);
        f.client().setReject("40029", "fake shunfeng rejected");
        // No carrier requested: auto-select tries shunfeng first, then zhongtong.
        Kuaidi100LabelService.LabelView waybill = f.labels().createLabel(f.merchantId(), f.actor(),
                new Kuaidi100LabelService.CreateLabelCommand(
                        order.orderNo(), null, key("label"), new BigDecimal("1.000"), "测试服装", "V47 fallback test"));
        assertEquals("ACTIVE", waybill.status());
        assertEquals("zhongtong", waybill.carrierCode());
        assertEquals(2, f.client().orderCalls());
        assertEquals("FAILED", state(f.jdbc(), """
                SELECT status FROM logistics_label_order
                WHERE merchant_id=? AND task_id=? AND carrier_code='shunfeng'
                """, f.merchantId(), order.taskId()));
        assertEquals("SUCCESS", state(f.jdbc(), """
                SELECT status FROM logistics_label_order
                WHERE merchant_id=? AND task_id=? AND carrier_code='zhongtong'
                """, f.merchantId(), order.taskId()));
    }

    // ---- Item 3: UNKNOWN reconcile, no duplicate order ----

    @Test
    void unknownLabelOrderReconcilesToSuccessWithoutDuplicateOrder() {
        Fixture f = fixture("CLOUD");
        OrderData order = paidPackedOrder(f);
        f.client().setOrderMode(FakeKuaidi100Client.Mode.TIMEOUT);
        String requestKey = key("label");
        assertThrows(BusinessException.class, () -> f.labels().createLabel(f.merchantId(), f.actor(),
                new Kuaidi100LabelService.CreateLabelCommand(
                        order.orderNo(), "shunfeng", requestKey, new BigDecimal("1.000"), "测试服装", "V47 reconcile test")));
        assertEquals(1, f.client().orderCalls());
        // Re-applying with the same request key must not place a second provider order.
        BusinessException blocked = assertThrows(BusinessException.class, () -> f.labels().createLabel(f.merchantId(), f.actor(),
                new Kuaidi100LabelService.CreateLabelCommand(
                        order.orderNo(), "shunfeng", requestKey, new BigDecimal("1.000"), "测试服装", "V47 reconcile test")));
        assertEquals("KUAIDI100_LABEL_UNKNOWN", blocked.getCode());
        assertEquals(1, f.client().orderCalls());
        // Reconcile replays the exact original request (same provider orderId).
        f.client().setOrderMode(FakeKuaidi100Client.Mode.SUCCESS);
        f.client().setNextTrackingNo("SFV47RECON0001");
        Kuaidi100LabelService.LabelView waybill = f.labels().reconcile(f.merchantId(), f.actor(), labelOrderId(f, order));
        assertEquals("ACTIVE", waybill.status());
        assertEquals("SFV47RECON0001", waybill.trackingNo());
        assertEquals(2, f.client().orderCalls());
        assertEquals(f.client().orderParameters().get(0).get("orderId"),
                f.client().orderParameters().get(1).get("orderId"));
        assertEquals("SUCCESS", state(f.jdbc(), """
                SELECT status FROM logistics_label_order WHERE merchant_id=? AND task_id=?
                """, f.merchantId(), order.taskId()));
    }

    @Test
    void reconcileRejectsTrackingMismatch() {
        Fixture f = fixture("IMAGE");
        OrderData order = paidPackedOrder(f);
        f.client().setNextTrackingNo("SFV47IMG0001");
        Kuaidi100LabelService.LabelView waybill = createLabel(f, order, "shunfeng");
        assertEquals("ACTIVE", waybill.status());
        assertNull(waybill.labelUrl());
        // Provider returns a different tracking number for the same orderId:
        // reconcile must refuse to overwrite the original waybill.
        f.client().setNextTrackingNo("SFV47IMG9999");
        BusinessException mismatch = assertThrows(BusinessException.class,
                () -> f.labels().reconcile(f.merchantId(), f.actor(), labelOrderId(f, order)));
        assertEquals("KUAIDI100_RECONCILE_TRACKING_MISMATCH", mismatch.getCode());
        assertEquals("SFV47IMG0001", state(f.jdbc(), """
                SELECT tracking_no FROM logistics_waybill WHERE merchant_id=? AND id=?
                """, f.merchantId(), waybill.id()));
        // Same tracking number plus the asynchronously generated label link: refresh succeeds.
        f.client().setNextTrackingNo("SFV47IMG0001");
        f.client().setNextLabelUrl("https://poll.kuaidi100.com/label/img-1");
        Kuaidi100LabelService.LabelView refreshed = f.labels().reconcile(f.merchantId(), f.actor(), labelOrderId(f, order));
        assertEquals("https://poll.kuaidi100.com/label/img-1", refreshed.labelUrl());
    }

    // ---- Item 4: cancel UNKNOWN, reconcile and safe recovery ----

    @Test
    void cancelUnknownFreezesWaybillAndBlocksShipAndRecancel() {
        Fixture f = fixture("CLOUD");
        OrderData order = paidPackedOrder(f);
        Kuaidi100LabelService.LabelView waybill = createLabel(f, order, "shunfeng");
        markPrintSuccess(f, waybill.id());
        f.client().setCancelMode(FakeKuaidi100Client.Mode.TIMEOUT);
        BusinessException unknown = assertThrows(BusinessException.class,
                () -> f.labels().cancel(f.merchantId(), f.actor(), waybill.id(), "测试取消"));
        assertEquals("KUAIDI100_CANCEL_UNKNOWN", unknown.getCode());
        // The waybill is NOT voided: the provider may or may not have cancelled it.
        assertEquals("ACTIVE", state(f.jdbc(), """
                SELECT status FROM logistics_waybill WHERE merchant_id=? AND id=?
                """, f.merchantId(), waybill.id()));
        assertEquals("UNKNOWN", state(f.jdbc(), """
                SELECT cancel_status FROM logistics_waybill WHERE merchant_id=? AND id=?
                """, f.merchantId(), waybill.id()));
        assertEquals("SUCCESS", state(f.jdbc(), """
                SELECT status FROM logistics_label_order WHERE merchant_id=? AND task_id=?
                """, f.merchantId(), order.taskId()));
        // Shipment is blocked while the cancel outcome is unknown.
        BusinessException shipBlocked = assertThrows(BusinessException.class,
                () -> f.shipping().ship(f.merchantId(), order.orderNo(), f.actor(),
                        new AdminShippingService.ShipCommand("shunfeng", waybill.trackingNo())));
        assertEquals("SHIPPING_LABEL_CANCEL_IN_PROGRESS", shipBlocked.getCode());
        assertEquals("PACKED", state(f.jdbc(), """
                SELECT status FROM shipping_task WHERE merchant_id=? AND id=?
                """, f.merchantId(), order.taskId()));
        // Re-cancelling blindly is also blocked: the operator must first verify
        // the outcome with Kuaidi100. NOTE: there is currently no production
        // endpoint to record that verification and either complete the VOID or
        // restore the waybill to ACTIVE; see docs/54 pending items.
        BusinessException recancelBlocked = assertThrows(BusinessException.class,
                () -> f.labels().cancel(f.merchantId(), f.actor(), waybill.id(), "再次取消"));
        assertEquals("KUAIDI100_CANCEL_UNKNOWN", recancelBlocked.getCode());
        assertEquals(1, f.client().cancelCalls());
    }

    // ---- Item 5: shipment blocked until print succeeds ----

    @Test
    void printNotSuccessfulBlocksShipmentUntilCallbackConfirmsPrint() {
        Fixture f = fixture("CLOUD");
        OrderData order = paidPackedOrder(f);
        f.client().setNextTrackingNo("SFV47PRINT001");
        Kuaidi100LabelService.LabelView waybill = createLabel(f, order, "shunfeng");
        assertEquals("PENDING", waybill.printStatus());
        BusinessException blocked = assertThrows(BusinessException.class,
                () -> f.shipping().ship(f.merchantId(), order.orderNo(), f.actor(),
                        new AdminShippingService.ShipCommand("shunfeng", "SFV47PRINT001")));
        assertEquals("SHIPPING_LABEL_PRINT_PENDING", blocked.getCode());
        assertEquals("PACKED", state(f.jdbc(), """
                SELECT status FROM shipping_task WHERE merchant_id=? AND id=?
                """, f.merchantId(), order.taskId()));
        // Cloud-print callback confirms the physical print.
        assertTrue(f.labels().applyLabelCallback(
                "KD-V47-TEST-1", "{\"status\":\"200\",\"message\":\"printed\"}", "print", "print"));
        assertEquals("SUCCESS", state(f.jdbc(), """
                SELECT print_status FROM logistics_waybill WHERE merchant_id=? AND id=?
                """, f.merchantId(), waybill.id()));
        f.shipping().ship(f.merchantId(), order.orderNo(), f.actor(),
                new AdminShippingService.ShipCommand("shunfeng", "SFV47PRINT001"));
        assertEquals("SHIPPED", state(f.jdbc(), """
                SELECT status FROM shipping_task WHERE merchant_id=? AND id=?
                """, f.merchantId(), order.taskId()));
        assertEquals("SHIPPED", state(f.jdbc(), """
                SELECT fulfillment_status FROM sales_order WHERE merchant_id=? AND id=?
                """, f.merchantId(), order.id()));

        // A second order whose print outcome is UNKNOWN is blocked the same way.
        OrderData order2 = paidPackedOrder(f);
        f.client().setNextTrackingNo("SFV47PRINT002");
        f.client().setNextTaskId("KD-V47-TEST-2");
        Kuaidi100LabelService.LabelView waybill2 = createLabel(f, order2, "shunfeng");
        f.jdbc().update("UPDATE logistics_waybill SET print_status='UNKNOWN' WHERE merchant_id=? AND id=?",
                f.merchantId(), waybill2.id());
        BusinessException blocked2 = assertThrows(BusinessException.class,
                () -> f.shipping().ship(f.merchantId(), order2.orderNo(), f.actor(),
                        new AdminShippingService.ShipCommand("shunfeng", "SFV47PRINT002")));
        assertEquals("SHIPPING_LABEL_PRINT_PENDING", blocked2.getCode());
    }

    // ---- Item 6: label cancel racing shipment ----

    @Test
    void labelCancellationRacingShipmentHasOneConsistentWinner() throws Exception {
        Fixture f = fixture("CLOUD");
        OrderData order = paidPackedOrder(f);
        f.client().setNextTrackingNo("SFV47RACE0001");
        Kuaidi100LabelService.LabelView waybill = createLabel(f, order, "shunfeng");
        markPrintSuccess(f, waybill.id());
        f.client().blockCancel();

        ExecutorService executor = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        Future<String> cancelling = executor.submit(() -> {
            ready.countDown();
            if (!start.await(15, TimeUnit.SECONDS)) throw new IllegalStateException("cancel start barrier timeout");
            try {
                Kuaidi100LabelService.LabelView result =
                        f.labels().cancel(f.merchantId(), f.actor(), waybill.id(), "同步并发取消测试");
                assertEquals("VOID", result.status());
                assertEquals("SUCCESS", result.cancelStatus());
                return "CANCELLED";
            } catch (BusinessException ex) {
                return ex.getCode();
            }
        });
        Future<String> shipping = executor.submit(() -> {
            ready.countDown();
            if (!start.await(15, TimeUnit.SECONDS)) throw new IllegalStateException("ship start barrier timeout");
            try {
                f.shipping().ship(f.merchantId(), order.orderNo(), f.actor(),
                        new AdminShippingService.ShipCommand("shunfeng", "SFV47RACE0001"));
                return "SHIPPED";
            } catch (BusinessException ex) {
                return ex.getCode();
            }
        });

        try {
            assertTrue(ready.await(10, TimeUnit.SECONDS), "cancel and ship workers should be ready together");
            start.countDown();
            // If shipment wins the order lock first, the provider cancel is never
            // called and awaitCancel times out; that is the other valid outcome.
            f.client().awaitCancel(5, TimeUnit.SECONDS);
            f.client().releaseCancel();

            String cancelResult = cancelling.get(30, TimeUnit.SECONDS);
            String shipResult = shipping.get(30, TimeUnit.SECONDS);
            if ("CANCELLED".equals(cancelResult)) {
                assertTrue(List.of("SHIPPING_LABEL_CANCEL_IN_PROGRESS", "SHIPPING_WAYBILL_DUPLICATE").contains(shipResult),
                        "a successful cancellation must prevent shipment with the cancelled tracking number");
                assertEquals("VOID", state(f.jdbc(), "SELECT status FROM logistics_waybill WHERE merchant_id=? AND id=?",
                        f.merchantId(), waybill.id()));
                assertEquals("PACKED", state(f.jdbc(), "SELECT status FROM shipping_task WHERE merchant_id=? AND id=?",
                        f.merchantId(), order.taskId()));
                assertEquals("UNFULFILLED", state(f.jdbc(), "SELECT fulfillment_status FROM sales_order WHERE merchant_id=? AND id=?",
                        f.merchantId(), order.id()));
            } else {
                assertEquals("KUAIDI100_CANCEL_SHIPPED", cancelResult,
                        "if shipment wins the order lock, the provider cancellation must not be sent");
                assertEquals("SHIPPED", shipResult);
                assertEquals("ACTIVE", state(f.jdbc(), "SELECT status FROM logistics_waybill WHERE merchant_id=? AND id=?",
                        f.merchantId(), waybill.id()));
                assertEquals("SHIPPED", state(f.jdbc(), "SELECT status FROM shipping_task WHERE merchant_id=? AND id=?",
                        f.merchantId(), order.taskId()));
            }
        } finally {
            start.countDown();
            f.client().releaseCancel();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS), "cancel/ship workers should stop");
        }
    }

    // ---- Item 7: track callback racing manual query ----

    @Test
    void trackCallbackRacingManualQueryKeepsCallbackResult() throws Exception {
        Fixture f = fixture("CLOUD");
        OrderData order = paidPackedShippedOrder(f, "SFV47SYNC0001");
        long waybillId = id(f.jdbc(), """
                SELECT id FROM logistics_waybill
                WHERE merchant_id=? AND task_id=? AND status='ACTIVE'
                """, f.merchantId(), order.taskId());
        f.gateway().setTracksToReturn(List.of(new Track(1_700_000_000L, 1, "query-track")));
        f.gateway().blockQuery();

        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<AdminLogisticsService.Waybill> querying = executor.submit(() ->
                    f.logistics().sync(f.merchantId(), waybillId, f.actor(), null, f.gateway(), f.merchantCode()));
            assertTrue(f.gateway().awaitQuery(), "manual query should be in flight");
            // The provider pushes a newer track while the manual query is still running.
            assertTrue(f.logistics().applyKuaidi100Callback(f.merchantCode(),
                    new Kuaidi100LogisticsGateway.CallbackPayload("shunfeng", "SFV47SYNC0001",
                            List.of(new Track(1_700_000_100L, 2, "callback-track")))));
            f.gateway().releaseQuery();
            AdminLogisticsService.Waybill result = querying.get(30, TimeUnit.SECONDS);
            // The callback supersedes the in-flight manual query: the stale query
            // result must not overwrite the callback's track.
            assertEquals("SUCCESS", result.syncStatus());
            String stored = state(f.jdbc(), """
                    SELECT track_json FROM logistics_waybill WHERE merchant_id=? AND id=?
                    """, f.merchantId(), waybillId);
            assertTrue(stored.contains("callback-track"), "callback track must win");
            assertFalse(stored.contains("query-track"), "stale manual query track must not overwrite the callback");
            assertEquals("SUCCESS", state(f.jdbc(), """
                    SELECT sync_status FROM logistics_waybill WHERE merchant_id=? AND id=?
                    """, f.merchantId(), waybillId));
        } finally {
            f.gateway().releaseQuery();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS), "query worker should stop");
        }

        // Replaying the same callback payload is idempotent (MATCHED dedup).
        assertTrue(f.logistics().applyKuaidi100Callback(f.merchantCode(),
                new Kuaidi100LogisticsGateway.CallbackPayload("shunfeng", "SFV47SYNC0001",
                        List.of(new Track(1_700_000_100L, 2, "callback-track")))));
        String storedAgain = state(f.jdbc(), """
                SELECT track_json FROM logistics_waybill WHERE merchant_id=? AND id=?
                """, f.merchantId(), waybillId);
        assertTrue(storedAgain.contains("callback-track"));

        // Manual query is throttled to one per 60 seconds.
        BusinessException throttled = assertThrows(BusinessException.class,
                () -> f.logistics().sync(f.merchantId(), waybillId, f.actor(), null, f.gateway(), f.merchantCode()));
        assertEquals("LOGISTICS_SYNC_LIMIT", throttled.getCode());
    }

    // ---- Item 8: multi-warehouse / multi-package / multi-carrier full order ----

    @Test
    void multiWarehouseMultiPackageMultiCarrierOrder() {
        Fixture f = fixture("CLOUD", true);
        setupCarrier(f.accounts(), f.merchantId(), f.actor(), f.warehouse2Id(), "zhongtong", "CLOUD");
        // The multi-warehouse checkout switch stays OFF in production; the test
        // enables it on this service instance only, via reflection.
        enableMultiWarehouseCheckout(f.orders());
        Buyer buyer = buyer(f, Map.of(f.skuId(), 1, f.sku2Id(), 1));
        ConsumerOrderService.OrderView order = checkout(f, buyer);
        assertEquals("MULTI", state(f.jdbc(), """
                SELECT fulfillment_mode FROM sales_order WHERE merchant_id=? AND id=?
                """, f.merchantId(), order.orderId()));
        // Reservations split: SKU A in WH1, SKU B in WH2.
        assertEquals(1L, id(f.jdbc(), """
                SELECT COUNT(*) FROM sales_order_item_reservation
                WHERE merchant_id=? AND order_id=? AND warehouse_id=? AND status='RESERVED'
                """, f.merchantId(), order.orderId(), f.warehouseId()));
        assertEquals(1L, id(f.jdbc(), """
                SELECT COUNT(*) FROM sales_order_item_reservation
                WHERE merchant_id=? AND order_id=? AND warehouse_id=? AND status='RESERVED'
                """, f.merchantId(), order.orderId(), f.warehouse2Id()));
        pay(f, buyer, order);
        // One fulfillment task per warehouse, generated at payment settlement.
        List<Long> fulfillmentIds = f.jdbc().queryForList("""
                SELECT id FROM order_fulfillment
                WHERE merchant_id=? AND order_id=? ORDER BY warehouse_id
                """, Long.class, f.merchantId(), order.orderId());
        assertEquals(2, fulfillmentIds.size());
        assertEquals(List.of(f.warehouseId(), f.warehouse2Id()), f.jdbc().queryForList("""
                SELECT warehouse_id FROM order_fulfillment
                WHERE merchant_id=? AND order_id=? ORDER BY warehouse_id
                """, Long.class, f.merchantId(), order.orderId()));
        // Each warehouse resolves its own carrier policy.
        assertEquals("shunfeng", f.accounts().resolvePolicies(f.merchantId(), f.warehouseId(), null)
                .get(0).carrierCode());
        assertEquals("zhongtong", f.accounts().resolvePolicies(f.merchantId(), f.warehouse2Id(), null)
                .get(0).carrierCode());
        // Pick, split into one package per warehouse task, pack each package.
        for (long fulfillmentId : fulfillmentIds) {
            f.fulfillment().startPicking(f.merchantId(), fulfillmentId, f.actor());
            var detail = f.fulfillment().detail(f.merchantId(), fulfillmentId);
            List<AdminFulfillmentService.PackageItemCommand> items = detail.items().stream()
                    .map(item -> new AdminFulfillmentService.PackageItemCommand(item.orderItemId(), (long) item.quantity()))
                    .toList();
            var workspace = f.fulfillment().createPackage(f.merchantId(), fulfillmentId, f.actor(),
                    new AdminFulfillmentService.CreatePackageCommand(key("pkg"), items, new BigDecimal("1.000")));
            assertEquals(1, workspace.packages().size());
            f.fulfillment().packPackage(f.merchantId(), fulfillmentId,
                    workspace.packages().get(0).packageId(), f.actor());
        }
        assertEquals(2L, id(f.jdbc(), """
                SELECT COUNT(*) FROM logistics_package p
                JOIN order_fulfillment ful ON ful.merchant_id=p.merchant_id AND ful.id=p.fulfillment_id
                WHERE p.merchant_id=? AND ful.order_id=? AND p.status='PACKED'
                """, f.merchantId(), order.orderId()));
        assertEquals(2L, id(f.jdbc(), """
                SELECT COUNT(*) FROM order_fulfillment
                WHERE merchant_id=? AND order_id=? AND status='PACKED'
                """, f.merchantId(), order.orderId()));
        // LIMITATION (pending user decision, see docs/54): the label service is
        // order-scoped with a single shipping_task and requires SINGLE mode, so a
        // per-package label / ship flow for MULTI orders does not exist yet.
        // Give the order a PACKED task row directly (the shipping service itself
        // refuses MULTI orders), so createLabel reaches the SINGLE-mode gate.
        f.jdbc().update("""
                INSERT INTO shipping_task
                (merchant_id,order_id,warehouse_id,status,created_by,packed_by,packed_at)
                VALUES(?,?,?,'PACKED',?,?,NOW(3))
                """, f.merchantId(), order.orderId(), f.warehouseId(), f.actor(), f.actor());
        BusinessException blocked = assertThrows(BusinessException.class,
                () -> createLabel(f, new OrderData(order.orderId(), order.orderNo(), order.payableAmount(), -1), "shunfeng"));
        assertEquals("ORDER_FULFILLMENT_BLOCKED", blocked.getCode());
    }

    private static void enableMultiWarehouseCheckout(ConsumerOrderService orders) {
        try {
            var field = ConsumerOrderService.class.getDeclaredField("multiWarehouseCheckoutEnabled");
            field.setAccessible(true);
            field.setBoolean(orders, true);
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    // ---- Item 9: Worker retry, crash recovery, duplicate subscription ----

    private OrderData shippedOrderForWorker(Fixture f, String trackingNo) {
        return paidPackedShippedOrder(f, trackingNo);
    }

    private long jobId(Fixture f, long waybillId) {
        return id(f.jdbc(), """
                SELECT id FROM logistics_provider_job
                WHERE merchant_id=? AND waybill_id=? AND job_type='TRACK_SUBSCRIBE'
                """, f.merchantId(), waybillId);
    }

    private String jobStatus(Fixture f, long jobId) {
        return state(f.jdbc(), "SELECT status FROM logistics_provider_job WHERE id=?", jobId);
    }

    private int jobAttempts(Fixture f, long jobId) {
        return f.jdbc().queryForObject(
                "SELECT attempt_count FROM logistics_provider_job WHERE id=?", Integer.class, jobId);
    }

    @Test
    void subscriptionWorkerRetriesTransientFailureThenSucceeds() {
        Fixture f = fixture("CLOUD");
        OrderData order = shippedOrderForWorker(f, "SFV47WORK0001");
        long waybillId = id(f.jdbc(), """
                SELECT id FROM logistics_waybill
                WHERE merchant_id=? AND task_id=? AND status='ACTIVE'
                """, f.merchantId(), order.taskId());
        var job = f.worker().retry(f.merchantId(), f.actor(), waybillId);
        assertEquals("PENDING", job.status());
        long jobId = job.id();

        f.gateway().setSubscribeFailure(new RuntimeException("fake subscribe boom"));
        f.worker().processDueJobs();
        assertEquals("RETRY", jobStatus(f, jobId));
        assertEquals(1, jobAttempts(f, jobId));
        assertEquals(1, f.gateway().subscribeCalls());

        // The retry is scheduled 15s out; make it due now and let it succeed.
        f.jdbc().update("UPDATE logistics_provider_job SET next_attempt_at=NOW(3) WHERE id=?", jobId);
        f.gateway().setSubscribeFailure(null);
        f.worker().processDueJobs();
        assertEquals("SUCCEEDED", jobStatus(f, jobId));
        assertEquals(2, f.gateway().subscribeCalls());
    }

    @Test
    void subscriptionWorkerGivesUpAfterMaxAttemptsAndOnPermanentError() {
        Fixture f = fixture("CLOUD");
        OrderData order = shippedOrderForWorker(f, "SFV47WORK0002");
        long waybillId = id(f.jdbc(), """
                SELECT id FROM logistics_waybill
                WHERE merchant_id=? AND task_id=? AND status='ACTIVE'
                """, f.merchantId(), order.taskId());
        long jobId = f.worker().retry(f.merchantId(), f.actor(), waybillId).id();

        // One attempt left (max_attempts is 8 by default): a transient failure exhausts it.
        f.jdbc().update("UPDATE logistics_provider_job SET attempt_count=7,next_attempt_at=NOW(3) WHERE id=?", jobId);
        f.gateway().setSubscribeFailure(new RuntimeException("fake subscribe boom"));
        f.worker().processDueJobs();
        assertEquals("DEAD", jobStatus(f, jobId));
        assertEquals(8, jobAttempts(f, jobId));
        assertTrue(state(f.jdbc(), "SELECT last_error FROM logistics_provider_job WHERE id=?", jobId)
                .contains("fake subscribe boom"));

        // A permanent input/configuration error dies immediately, without retries.
        f.jdbc().update("UPDATE logistics_provider_job SET status='PENDING',attempt_count=0,next_attempt_at=NOW(3) WHERE id=?", jobId);
        f.gateway().setSubscribeFailure(new IllegalArgumentException("fake bad carrier code"));
        f.worker().processDueJobs();
        assertEquals("DEAD", jobStatus(f, jobId));
        assertEquals(1, jobAttempts(f, jobId));

        // A DEAD job can be re-queued manually and then succeeds.
        f.gateway().setSubscribeFailure(null);
        var requeued = f.worker().retry(f.merchantId(), f.actor(), waybillId);
        assertEquals("PENDING", requeued.status());
        assertEquals(0, requeued.attemptCount());
        f.worker().processDueJobs();
        assertEquals("SUCCEEDED", jobStatus(f, jobId));
    }

    @Test
    void subscriptionWorkerReclaimsStuckProcessingJobAfterCrash() {
        Fixture f = fixture("CLOUD");
        OrderData order = shippedOrderForWorker(f, "SFV47WORK0003");
        long waybillId = id(f.jdbc(), """
                SELECT id FROM logistics_waybill
                WHERE merchant_id=? AND task_id=? AND status='ACTIVE'
                """, f.merchantId(), order.taskId());
        long jobId = f.worker().retry(f.merchantId(), f.actor(), waybillId).id();
        // Simulate a worker that crashed after claiming the job: PROCESSING for 11 minutes.
        f.jdbc().update("""
                UPDATE logistics_provider_job
                SET status='PROCESSING',attempt_count=1,updated_at=DATE_SUB(NOW(3),INTERVAL 11 MINUTE)
                WHERE id=?
                """, jobId);
        // A second, healthy PROCESSING job (another shipped order, claimed just now)
        // must NOT be reclaimed by the same run.
        OrderData order2 = shippedOrderForWorker(f, "SFV47WORK0005");
        long waybill2Id = id(f.jdbc(), """
                SELECT id FROM logistics_waybill
                WHERE merchant_id=? AND task_id=? AND status='ACTIVE'
                """, f.merchantId(), order2.taskId());
        long freshJobId = f.worker().retry(f.merchantId(), f.actor(), waybill2Id).id();
        f.jdbc().update("UPDATE logistics_provider_job SET status='PROCESSING',attempt_count=1 WHERE id=?", freshJobId);
        f.gateway().setSubscribeFailure(new RuntimeException("fake subscribe boom"));
        f.worker().processDueJobs();
        // The stuck job is reclaimed to RETRY and retried in the same run: attempt 1 -> 2.
        assertEquals("RETRY", jobStatus(f, jobId));
        assertEquals(2, jobAttempts(f, jobId));
        // The healthy job is untouched: still PROCESSING, never picked up.
        assertEquals("PROCESSING", jobStatus(f, freshJobId));
        assertEquals(1, jobAttempts(f, freshJobId));
        f.jdbc().update("UPDATE logistics_provider_job SET next_attempt_at=NOW(3) WHERE id=?", jobId);
        f.gateway().setSubscribeFailure(null);
        f.worker().processDueJobs();
        assertEquals("SUCCEEDED", jobStatus(f, jobId));
        assertEquals("PROCESSING", jobStatus(f, freshJobId));
    }

    @Test
    void duplicateSubscriptionIsNotCreatedTwice() {
        Fixture f = fixture("CLOUD");
        OrderData order = shippedOrderForWorker(f, "SFV47WORK0004");
        long waybillId = id(f.jdbc(), """
                SELECT id FROM logistics_waybill
                WHERE merchant_id=? AND task_id=? AND status='ACTIVE'
                """, f.merchantId(), order.taskId());
        var first = f.worker().retry(f.merchantId(), f.actor(), waybillId);
        assertEquals("PENDING", first.status());
        // A second manual retry while the first is still pending is refused.
        BusinessException inProgress = assertThrows(BusinessException.class,
                () -> f.worker().retry(f.merchantId(), f.actor(), waybillId));
        assertEquals("KUAIDI100_SUBSCRIPTION_IN_PROGRESS", inProgress.getCode());
        f.worker().processDueJobs();
        assertEquals("SUCCEEDED", jobStatus(f, first.id()));
        // Retrying a succeeded job returns the same row instead of creating another.
        var again = f.worker().retry(f.merchantId(), f.actor(), waybillId);
        assertEquals(first.id(), again.id());
        assertEquals(1L, id(f.jdbc(), """
                SELECT COUNT(*) FROM logistics_provider_job
                WHERE merchant_id=? AND waybill_id=? AND job_type='TRACK_SUBSCRIBE'
                """, f.merchantId(), waybillId));
    }
}
