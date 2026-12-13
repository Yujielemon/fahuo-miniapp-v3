package com.jiejie.fahuo.app.integration;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jiejie.fahuo.app.logistics.Kuaidi100CredentialCipher;
import com.jiejie.fahuo.app.logistics.Kuaidi100ElectronicWaybillClient;
import com.jiejie.fahuo.app.logistics.Kuaidi100LogisticsGateway;
import com.jiejie.fahuo.app.service.AdminAftersaleService;
import com.jiejie.fahuo.app.service.AdminCostService;
import com.jiejie.fahuo.app.service.AdminFulfillmentService;
import com.jiejie.fahuo.app.service.AdminLogisticsService;
import com.jiejie.fahuo.app.service.AdminOrderService;
import com.jiejie.fahuo.app.service.AdminPurchaseService;
import com.jiejie.fahuo.app.service.AdminRefundRestockService;
import com.jiejie.fahuo.app.service.AdminRefundService;
import com.jiejie.fahuo.app.service.AdminShippingService;
import com.jiejie.fahuo.app.service.AdminWarehouseService;
import com.jiejie.fahuo.app.service.ConsumerAddressService;
import com.jiejie.fahuo.app.service.ConsumerCartService;
import com.jiejie.fahuo.app.service.ConsumerLogisticsService;
import com.jiejie.fahuo.app.service.ConsumerOrderService;
import com.jiejie.fahuo.app.service.ConsumerPaymentService;
import com.jiejie.fahuo.app.service.Kuaidi100AccountService;
import com.jiejie.fahuo.app.service.PackageWaybillService;
import com.jiejie.fahuo.app.wechat.WechatLogisticsGateway;
import com.jiejie.fahuo.app.wechat.WechatPayGateway;
import com.jiejie.fahuo.app.wechat.WechatRefundGateway;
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
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * V45-6 full-chain closure + W04 single/multi compatibility acceptance.
 *
 * Real service paths end to end (only provider boundaries are faked):
 * order -> fake WeChat settlement -> allocation -> picking/packing ->
 * package label (fake Kuaidi100) -> ship -> signed callback -> return ->
 * refund -> per-warehouse restock, once as a MULTI order and once as a
 * SINGLE order, asserting order/package/task state, stock and cost at
 * every step. W04 compat: legacy SINGLE stock data (shipping_task +
 * logistics_waybill, no package rows) stays readable/returnable, the
 * multi-warehouse switch off still blocks split checkout while SINGLE
 * checkout works, and a signed SINGLE order completes (COMPLETED/SIGNED +
 * completed_at) via callback, admin sync and consumer refresh alike --
 * before V45-6 none of those paths completed a SINGLE order.
 *
 * Assembly mirrors V455CostClosureTest (purchase-built stock with cost,
 * fake settlement) plus V45PackageWaybillServiceIntegrationTest (carrier
 * accounts/policies, fake label client and logistics gateway). Selling
 * price 50, shipping fee 0. Docker is mandatory.
 */
@Testcontainers
class V456FullChainClosureTest {
    private static final String MERCHANT_CODE = "v456-it";
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.4")
            .withDatabaseName("fahuo_v456_it")
            .withUsername("test")
            .withPassword("test")
            .withEnv("MYSQL_ROOT_HOST", "%");

    @RegisterExtension
    static final MysqlLockDiagnostics DIAGNOSTICS = new MysqlLockDiagnostics(MYSQL);

    private JdbcTemplate jdbc;
    private DataSourceTransactionManager tm;
    private AdminWarehouseService warehouses;
    private AdminPurchaseService purchases;
    private AdminCostService costs;
    private AdminAftersaleService aftersale;
    private AdminFulfillmentService fulfillment;
    private AdminShippingService shipping;
    private AdminLogisticsService adminLogistics;
    private AdminRefundRestockService restocks;
    private PackageWaybillService waybills;
    private ConsumerOrderService orders;
    private ConsumerCartService carts;
    private ConsumerPaymentService payments;
    private ConsumerLogisticsService consumerLogistics;
    private FakeLogisticsGateway logisticsGateway;
    private ConsumerPrincipal principal;
    private long merchantId;
    private long staff1;
    private long staff2;
    private long staff3;
    private long customerId;
    private long productId;
    private long warehouseA;
    private long warehouseB;
    private long skuId;
    private long addressId;
    private String carrierB;
    private final AtomicInteger sequence = new AtomicInteger();

    @BeforeEach
    void setUp() {
        DriverManagerDataSource dataSource = new DriverManagerDataSource(
                MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
        jdbc = new JdbcTemplate(dataSource);
        Flyway.configure().dataSource(dataSource).locations("classpath:db/migration")
                .cleanDisabled(false).load().clean();
        Flyway.configure().dataSource(dataSource).locations("classpath:db/migration")
                .load().migrate();
        tm = new DataSourceTransactionManager(dataSource);
        OperationLogService logs = new OperationLogService(jdbc);
        warehouses = new AdminWarehouseService(jdbc, tm, logs);
        purchases = new AdminPurchaseService(jdbc, tm, warehouses, logs);
        costs = new AdminCostService(jdbc, tm, logs);
        aftersale = new AdminAftersaleService(jdbc, tm, logs, warehouses);
        seed();

        ObjectMapper json = new ObjectMapper();
        Kuaidi100CredentialCipher cipher = new Kuaidi100CredentialCipher(
                java.util.Base64.getEncoder().encodeToString(new byte[32]));
        Kuaidi100AccountService accounts = new Kuaidi100AccountService(
                jdbc, tm, logs, cipher, json);
        carrierB = jdbc.queryForObject("""
                SELECT carrier_code FROM logistics_carrier
                WHERE status=1 AND supports_label_template=1
                  AND carrier_code IN ('jd','ems','yuantong','shentong','yunda','zhongtong')
                ORDER BY FIELD(carrier_code,'jd','ems','yuantong','shentong','yunda','zhongtong')
                LIMIT 1
                """, String.class);
        assertNotNull(carrierB, "carrier dictionary must contain a second template carrier");
        configureCarrier(accounts, warehouseA, "shunfeng", "V456-IT-SF");
        configureCarrier(accounts, warehouseB, carrierB, "V456-IT-WH-B");

        AdminOrderService adminOrders = new AdminOrderService(jdbc, tm, orders, logs);
        logisticsGateway = new FakeLogisticsGateway();
        waybills = new PackageWaybillService(
                jdbc, tm, adminOrders, accounts, new FakeLabelClient(), logisticsGateway,
                cipher, logs, json,
                "https://api.kuaidi100.com/v456-it/callback", "v456-it-callback-salt", MERCHANT_CODE);
        fulfillment = new AdminFulfillmentService(jdbc, tm, adminOrders, logs, waybills);
        shipping = new AdminShippingService(jdbc, tm, adminOrders, logisticsGateway);
        adminLogistics = new AdminLogisticsService(jdbc, tm, adminOrders, logs, null, null, aftersale);
        restocks = new AdminRefundRestockService(jdbc, tm, warehouses, logs);
        consumerLogistics = new ConsumerLogisticsService(jdbc, tm, null, aftersale, waybills);
        payments = new ConsumerPaymentService(jdbc, new FakePayGateway(), orders,
                new ObjectMapper(), tm, MERCHANT_CODE);
    }

    private void seed() {
        jdbc.update("INSERT INTO sys_merchant(merchant_code,merchant_name,status) VALUES(?, 'V456 测试商家',1)",
                MERCHANT_CODE);
        merchantId = jdbc.queryForObject("SELECT id FROM sys_merchant WHERE merchant_code=?",
                Long.class, MERCHANT_CODE);
        for (String name : List.of("v456-admin-1", "v456-admin-2", "v456-admin-3")) {
            jdbc.update("""
                    INSERT INTO sys_staff(merchant_id,username,password_hash,display_name,status,failed_login_count,password_changed_at)
                    VALUES(?,?,'test-only-hash',?,1,0,NOW(3))
                    """, merchantId, name, name);
        }
        staff1 = staffId("v456-admin-1");
        staff2 = staffId("v456-admin-2");
        staff3 = staffId("v456-admin-3");
        jdbc.update("INSERT INTO customer(merchant_id,customer_no,wx_openid,display_name,status) VALUES(?,'V456-CUSTOMER','v456-openid','V456 测试客户',1)",
                merchantId);
        customerId = jdbc.queryForObject("SELECT id FROM customer WHERE merchant_id=? AND wx_openid='v456-openid'",
                Long.class, merchantId);
        principal = new ConsumerPrincipal(customerId, merchantId, "V456 测试客户");
        jdbc.update("INSERT INTO product(merchant_id,style_code,product_name,status,deleted,base_price) VALUES(?,'V456-STYLE','V456-STYLE',1,0,50.00)",
                merchantId);
        productId = jdbc.queryForObject("SELECT id FROM product WHERE merchant_id=? AND style_code='V456-STYLE'",
                Long.class, merchantId);
        jdbc.update("INSERT INTO product_sku(merchant_id,product_id,sku_code,color_name,size_name,status) VALUES(?,?,'V456-SKU','蓝色','XL',1)",
                merchantId, productId);
        skuId = jdbc.queryForObject("SELECT id FROM product_sku WHERE merchant_id=? AND sku_code='V456-SKU'",
                Long.class, merchantId);
        warehouseA = warehouses.saveWarehouse(merchantId, null, staff1,
                new AdminWarehouseService.WarehouseCommand("V456-WH-A", "V456 主仓", null, 1, true, 0)).id();
        warehouseB = warehouses.saveWarehouse(merchantId, null, staff1,
                new AdminWarehouseService.WarehouseCommand("V456-WH-B", "V456 第二仓", null, 1, false, 1)).id();
        jdbc.update("INSERT INTO merchant_shipping_config(merchant_id,flat_shipping_fee,status) VALUES(?,0.00,1)",
                merchantId);
        ConsumerAddressService addresses = new ConsumerAddressService(jdbc, MERCHANT_CODE);
        ConsumerPriceQuoteService quotes = new ConsumerPriceQuoteService(
                jdbc, new SchemeEPricingService(jdbc), MERCHANT_CODE);
        carts = new ConsumerCartService(jdbc, quotes, MERCHANT_CODE);
        // The fake gateway is wired in setUp after seed; refreshSupported in
        // the consumer detail only needs enabled(), so rebuild orders there
        // is unnecessary: construct with a placeholder enabled gateway.
        orders = new ConsumerOrderService(jdbc, quotes, addresses, new ObjectMapper(),
                MERCHANT_CODE, null, new FakeLogisticsGateway());
        var address = tx().execute(s -> addresses.create(principal,
                new ConsumerAddressService.AddressCommand("张三", "13800138000", "浙江省", "杭州市",
                        "余杭区", "文一西路100号", null, true)));
        addressId = address.id();
    }

    private long staffId(String username) {
        return jdbc.queryForObject("SELECT id FROM sys_staff WHERE merchant_id=? AND username=?",
                Long.class, merchantId, username);
    }

    private void configureCarrier(Kuaidi100AccountService accounts, long warehouseId,
                                  String carrierCode, String accountName) {
        var account = accounts.saveAccount(merchantId, staff1,
                new Kuaidi100AccountService.AccountCommand(
                        null, warehouseId, carrierCode, accountName, true,
                        new Kuaidi100AccountService.CredentialsCommand(
                                "v456-it-partner-id", "v456-it-partner-key", "v456-it-partner-secret",
                                "v456-it-partner-name", "taobao", "taobao", "v456-it-code", "v456-it-checkman")));
        accounts.saveSender(merchantId, staff1,
                new Kuaidi100AccountService.SenderCommand(
                        warehouseId, "V456 测试寄件人", "13800138000", "V456",
                        "浙江省", "杭州市", "余杭区", "V456 测试仓库地址"));
        accounts.savePolicies(merchantId, staff1, warehouseId, List.of(
                new Kuaidi100AccountService.PolicyCommand(
                        account.id(), carrierCode, 1, true, true, "SHIPPER", null, "IMAGE",
                        "V456-IT-TEMPLATE-" + carrierCode, null, null, null, "服装",
                        new BigDecimal("0.500"))));
    }

    // ---- helpers ----

    private TransactionTemplate tx() {
        TransactionTemplate template = new TransactionTemplate(tm);
        template.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        return template;
    }

    private String key(String prefix) {
        return "v456-" + prefix + "-" + String.format("%04d", sequence.incrementAndGet());
    }

    private void assertMoney(String expected, BigDecimal actual) {
        assertNotNull(actual, "expected money " + expected + " but was null");
        assertEquals(0, new BigDecimal(expected).compareTo(actual),
                "expected " + expected + " but was " + actual);
    }

    private Map<String, Object> inventory(long warehouse) {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT on_hand_qty,reserved_qty,cost_qty,cost_value FROM inventory
                WHERE merchant_id=? AND warehouse_id=? AND sku_id=?
                """, merchantId, warehouse, skuId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private long onHand(long warehouse) {
        Map<String, Object> row = inventory(warehouse);
        return row == null ? 0 : ((Number) row.get("on_hand_qty")).longValue();
    }

    private BigDecimal costValue(long warehouse) {
        Map<String, Object> row = inventory(warehouse);
        return row == null ? null : (BigDecimal) row.get("cost_value");
    }

    private void purchaseReceive(long warehouse, long quantity, String unitCost) {
        var supplier = purchases.saveSupplier(merchantId, null, staff1,
                new AdminPurchaseService.SupplierCommand(key("SUP"), "V456 供货商",
                        "联系人", "13800138000", null, null, 1));
        var order = purchases.create(merchantId, staff1, new AdminPurchaseService.Create(
                key("purchase"), supplier.id(), warehouse, null,
                List.of(new AdminPurchaseService.Line(skuId, quantity, new BigDecimal(unitCost)))));
        purchases.reviewOrder(merchantId, order.id(), staff2, true, "确认采购");
        long itemId = purchases.detail(merchantId, order.id()).items().get(0).id();
        var movement = purchases.submitMove(merchantId, order.id(), staff1,
                new AdminPurchaseService.MoveCommand(key("move-receive"), itemId, "RECEIVE",
                        quantity, "V456 收货"));
        assertEquals("APPROVED", purchases.reviewMove(
                merchantId, order.id(), movement.id(), staff2, true, "核实通过").status());
    }

    private ConsumerOrderService.OrderView paidOrder(int quantity, boolean multiEnabled) {
        ReflectionTestUtils.setField(orders, "multiWarehouseCheckoutEnabled", multiEnabled);
        tx().executeWithoutResult(s -> carts.addItem(principal, skuId, quantity, null));
        var confirmation = orders.getConfirmation(principal, addressId);
        assertTrue(confirmation.canCreateOrder(),
                "confirmation blocked: " + confirmation.blockingReasons());
        var order = tx().execute(s -> orders.createOrder(principal, addressId,
                key("order-request"), "", confirmation.confirmationFingerprint()));
        settle(order);
        return order;
    }

    private void settle(ConsumerOrderService.OrderView order) {
        int n = sequence.incrementAndGet();
        String tradeNo = String.format("V456IT%026d", n);
        jdbc.update("""
                INSERT INTO payment_transaction
                    (merchant_id,order_id,customer_id,payment_channel,attempt_no,out_trade_no,amount,currency,status)
                VALUES(?,?,?,'WECHAT',1,?,?,'CNY','PREPAY')
                """, merchantId, order.orderId(), customerId, tradeNo, order.payableAmount());
        Transaction settled = new Transaction();
        settled.setAppid("wx-v456-it");
        settled.setMchid("1900000001");
        settled.setOutTradeNo(tradeNo);
        settled.setTransactionId(String.format("42000000000000000000000000000%03d", n));
        settled.setTradeState(Transaction.TradeStateEnum.SUCCESS);
        settled.setTradeType(Transaction.TradeTypeEnum.JSAPI);
        TransactionAmount amount = new TransactionAmount();
        amount.setCurrency("CNY");
        amount.setTotal(order.payableAmount().movePointRight(2).intValueExact());
        settled.setAmount(amount);
        TransactionPayer payer = new TransactionPayer();
        payer.setOpenid("v456-openid");
        settled.setPayer(payer);
        settled.setSuccessTime(OffsetDateTime.now(ZoneOffset.ofHours(8)).toString());
        payments.handleVerifiedNotification(settled);
    }

    private String[] orderState(long orderId) {
        return jdbc.query("""
                SELECT order_status,fulfillment_status,fulfillment_mode,
                       CAST(completed_at AS CHAR) FROM sales_order
                WHERE merchant_id=? AND id=?
                """, r -> r.next() ? new String[]{r.getString(1), r.getString(2),
                        r.getString(3), r.getString(4)} : null, merchantId, orderId);
    }

    private long orderItemId(long orderId) {
        return jdbc.queryForObject(
                "SELECT id FROM sales_order_item WHERE merchant_id=? AND order_id=? AND sku_id=?",
                Long.class, merchantId, orderId, skuId);
    }

    private AdminCostService.OrderCost orderCost(long orderId) {
        LocalDate today = LocalDate.now(SHANGHAI);
        return costs.orders(merchantId, today.minusDays(1), today, 1, 100).items().stream()
                .filter(o -> o.id() == orderId).findFirst()
                .orElseThrow(() -> new AssertionError("order " + orderId + " missing from cost cohort"));
    }

    private long fulfillmentId(long orderId, long warehouse) {
        return jdbc.queryForObject("""
                SELECT id FROM order_fulfillment
                WHERE merchant_id=? AND order_id=? AND warehouse_id=?
                """, Long.class, merchantId, orderId, warehouse);
    }

    /** Real picking -> package -> pack flow; packing auto-applies the label. */
    private long packTask(long orderId, long warehouse, long quantity) {
        long fulfillmentId = fulfillmentId(orderId, warehouse);
        fulfillment.startPicking(merchantId, fulfillmentId, staff1);
        var workspace = fulfillment.createPackage(merchantId, fulfillmentId, staff1,
                new AdminFulfillmentService.CreatePackageCommand(key("package"),
                        List.of(new AdminFulfillmentService.PackageItemCommand(
                                orderItemId(orderId), quantity)),
                        new BigDecimal("0.500")));
        long packageId = workspace.packages().get(0).packageId();
        fulfillment.packPackage(merchantId, fulfillmentId, packageId, staff1);
        assertEquals("PACKED", jdbc.queryForObject(
                "SELECT status FROM logistics_package WHERE merchant_id=? AND id=?",
                String.class, merchantId, packageId));
        return packageId;
    }

    private PackageWaybillService.WaybillView activeWaybill(long fulfillmentId, long packageId) {
        long waybillId = jdbc.queryForObject("""
                SELECT id FROM logistics_package_waybill
                WHERE merchant_id=? AND fulfillment_id=? AND package_id=? AND status='ACTIVE'
                """, Long.class, merchantId, fulfillmentId, packageId);
        return waybills.get(merchantId, fulfillmentId, packageId, waybillId);
    }

    private PackageWaybillService.WaybillView shipPackage(long orderId, long warehouse, long packageId) {
        long fulfillmentId = fulfillmentId(orderId, warehouse);
        var label = activeWaybill(fulfillmentId, packageId);
        assertEquals("SUCCESS", label.requestStatus(), "packing must auto-apply the label");
        waybills.confirmPrint(merchantId, staff1, fulfillmentId, packageId, label.waybillId(), false);
        var shipped = waybills.confirmShipped(merchantId, staff1, fulfillmentId, packageId);
        assertEquals("SHIPPED", jdbc.queryForObject(
                "SELECT status FROM logistics_package WHERE merchant_id=? AND id=?",
                String.class, merchantId, packageId));
        return shipped;
    }

    private void signedCallback(String carrierCode, String trackingNo) {
        var payload = new Kuaidi100LogisticsGateway.CallbackPayload(carrierCode, trackingNo,
                List.of(new WechatLogisticsGateway.Track(
                        Instant.now().getEpochSecond(), 1, "V456 包裹已揽收"),
                        new WechatLogisticsGateway.Track(
                                Instant.now().getEpochSecond() + 60, 300003, "V456 包裹已签收")));
        assertTrue(adminLogistics.applyKuaidi100Callback(MERCHANT_CODE, payload),
                "signed callback must be accepted");
    }

    /** Whole-order return through aftersale + refund restock; refund SUCCESS is the only fixture. */
    private void returnWholeOrder(String orderNo, String expectedAmount) {
        var submitted = aftersale.submit(principal, orderNo, "签收后七天内退货");
        assertEquals("RETURN_REFUND", submitted.type());
        assertMoney(expectedAmount, submitted.amount());
        aftersale.review(merchantId, submitted.id(), staff1, true, "同意退货", "寄回原仓，退货运费自付");
        aftersale.sendReturn(principal, orderNo, submitted.id(), "SF",
                "V456RETURN" + String.format("%04d", sequence.incrementAndGet()));
        aftersale.inspect(merchantId, submitted.id(), staff2, "SELLABLE", true, "整单实物已收到且可售");
        var approved = aftersale.approve(merchantId, submitted.id(), staff3, "资金审批通过");
        assertNotNull(approved.refundNo());
        jdbc.update("UPDATE payment_refund SET status='SUCCESS' WHERE merchant_id=? AND out_refund_no=?",
                merchantId, approved.refundNo());
        var pending = restocks.submit(merchantId, staff1,
                new AdminRefundRestockService.Command(orderNo, key("restock"),
                        "退货实物均已核实可售", true));
        assertEquals("APPROVED",
                restocks.review(merchantId, pending.id(), staff2, true, true, "逐仓复核通过").status());
    }

    // ---- 1) MULTI full chain ----

    @Test
    void multiWarehouseFullChainOrderToReturnRefund() throws Exception {
        purchaseReceive(warehouseA, 10, "20.00");
        purchaseReceive(warehouseB, 10, "30.00");

        // Neither warehouse alone fulfils 11: split A10 + B1, MULTI mode.
        var order = paidOrder(11, true);
        assertMoney("550", order.payableAmount());
        String[] state = orderState(order.orderId());
        assertEquals("MULTI", state[2]);
        assertEquals(0, onHand(warehouseA));
        assertEquals(9, onHand(warehouseB));
        assertMoney("0", costValue(warehouseA));
        assertMoney("270", costValue(warehouseB));
        assertMoney("230", orderCost(order.orderId()).saleCost()); // 10*20 + 1*30
        assertEquals(2, jdbc.queryForObject("""
                SELECT COUNT(*) FROM order_fulfillment
                WHERE merchant_id=? AND order_id=? AND status='WAITING'
                """, Integer.class, merchantId, order.orderId()));

        long packageA = packTask(order.orderId(), warehouseA, 10);
        long packageB = packTask(order.orderId(), warehouseB, 1);

        var shippedA = shipPackage(order.orderId(), warehouseA, packageA);
        state = orderState(order.orderId());
        assertEquals("PAID", state[0]);
        assertEquals("PARTIALLY_SHIPPED", state[1]);

        // Partial shipment blocks whole-order refund in the full chain too.
        String tradeNo = jdbc.queryForObject(
                "SELECT out_trade_no FROM payment_transaction WHERE merchant_id=? AND order_id=?",
                String.class, merchantId, order.orderId());
        var refunds = new AdminRefundService(jdbc, new NoNetworkRefundGateway(), tm);
        BusinessException blocked = assertThrows(BusinessException.class, () -> refunds.create(
                merchantId, staff1, tradeNo, order.payableAmount(),
                "V456 部分发货整单退款拦截", key("refund-blocked")));
        assertEquals("REFUND_PARTIAL_SHIPMENT", blocked.getCode());
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM payment_refund WHERE merchant_id=?", Integer.class, merchantId));

        var consumerView = orders.getOrder(principal, order.orderNo());
        assertEquals(2, consumerView.packageShipments().size());
        assertTrue(consumerView.packageShipments().stream()
                .anyMatch(p -> p.packageId() == packageA && p.refreshSupported()
                        && shippedA.trackingNo().equals(p.trackingNo())));

        var shippedB = shipPackage(order.orderId(), warehouseB, packageB);
        state = orderState(order.orderId());
        assertEquals("SHIPPED", state[0]);
        assertEquals("SHIPPED", state[1]);

        // First signed package must not complete the order early.
        signedCallback(shippedA.carrierCode(), shippedA.trackingNo());
        state = orderState(order.orderId());
        assertEquals("SHIPPED", state[0], "另一仓包裹未签收时订单不得提前完成");
        assertNull(state[3]);

        signedCallback(shippedB.carrierCode(), shippedB.trackingNo());
        state = orderState(order.orderId());
        assertEquals("COMPLETED", state[0]);
        assertEquals("SIGNED", state[1]);
        assertNotNull(state[3], "全部签收自动 COMPLETED 且落 completed_at");
        assertTrue(orders.getOrder(principal, order.orderNo()).packageShipments().stream()
                .allMatch(p -> "SIGNED".equals(p.status())));

        returnWholeOrder(order.orderNo(), "550");
        assertEquals("REFUNDED", orderState(order.orderId())[0]);
        assertEquals(10, onHand(warehouseA));
        assertEquals(10, onHand(warehouseB));
        assertMoney("200", costValue(warehouseA));
        assertMoney("300", costValue(warehouseB));
        var row = orderCost(order.orderId());
        assertNull(row.excludedReason());
        assertMoney("230", row.saleCost());
        assertMoney("230", row.restoredCost());
        assertMoney("0", row.netCost());
        DIAGNOSTICS.verifyNoUnexpectedDeadlocks();
    }

    // ---- 2) SINGLE full chain, signed via consumer refresh ----

    @Test
    void singleWarehouseFullChainSignedViaConsumerRefresh() throws Exception {
        purchaseReceive(warehouseA, 5, "20.00");
        var order = paidOrder(3, false);
        String[] state = orderState(order.orderId());
        assertEquals("SINGLE", state[2]);
        assertEquals(2, onHand(warehouseA));
        assertMoney("40", costValue(warehouseA));
        assertMoney("60", orderCost(order.orderId()).saleCost());

        shipping.create(merchantId, order.orderNo(), staff1);
        shipping.pack(merchantId, order.orderNo(), staff1,
                List.of(new AdminShippingService.CheckItem(orderItemId(order.orderId()), 3)));
        var shipped = shipping.ship(merchantId, order.orderNo(), staff1,
                new AdminShippingService.ShipCommand("shunfeng", "V456SINGLE0001"));
        assertEquals("SHIPPED", shipped.taskStatus());
        state = orderState(order.orderId());
        assertEquals("SHIPPED", state[0]);
        assertEquals("SHIPPED", state[1]);

        var consumerView = orders.getOrder(principal, order.orderNo());
        assertNotNull(consumerView.shipment(), "单仓订单详情须展示旧模型运单");
        assertEquals("V456SINGLE0001", consumerView.shipment().trackingNo());
        assertTrue(consumerView.packageShipments().isEmpty(),
                "SINGLE 订单不应出现包裹级运单");

        // Consumer refresh observes signed: order completes (V45-6 W04 fix).
        logisticsGateway.signedTracks = true;
        var refreshed = consumerLogistics.refresh(principal, order.orderNo(), null,
                logisticsGateway, MERCHANT_CODE);
        assertEquals("SUCCESS", refreshed.syncStatus());
        state = orderState(order.orderId());
        assertEquals("COMPLETED", state[0]);
        assertEquals("SIGNED", state[1]);
        assertNotNull(state[3]);
        String completedAt = state[3];

        // A signed order keeps a working refresh (MULTI package parity) and
        // re-observing signed never moves completed_at.
        jdbc.update("""
                UPDATE logistics_waybill SET sync_at=DATE_SUB(NOW(3),INTERVAL 61 SECOND)
                WHERE merchant_id=? AND tracking_no='V456SINGLE0001'
                """, merchantId);
        assertEquals("SUCCESS", consumerLogistics.refresh(principal, order.orderNo(), null,
                logisticsGateway, MERCHANT_CODE).syncStatus());
        assertEquals(completedAt, orderState(order.orderId())[3]);

        returnWholeOrder(order.orderNo(), "150");
        assertEquals("REFUNDED", orderState(order.orderId())[0]);
        assertEquals(5, onHand(warehouseA));
        assertMoney("100", costValue(warehouseA));
        DIAGNOSTICS.verifyNoUnexpectedDeadlocks();
    }

    // ---- 3) W04 legacy SINGLE stock data ----

    @Test
    void legacySingleStockOrderReadableCompletableAndReturnable() throws Exception {
        // Pre-package-model stock: SINGLE order shipped via shipping_task +
        // logistics_waybill, signed track already stored, but the order was
        // never completed (the pre-V45-6 behaviour). No package rows at all.
        jdbc.update("""
                INSERT INTO inventory(merchant_id,warehouse_id,sku_id,on_hand_qty,reserved_qty,cost_qty,cost_value)
                VALUES(?,?,?,2,0,2,40.00)
                """, merchantId, warehouseA, skuId);
        String orderNo = "V456LEGACY0001";
        jdbc.update("""
                INSERT INTO sales_order(merchant_id,order_no,customer_id,address_id,warehouse_id,
                    fulfillment_mode,idempotency_key,order_status,payment_status,fulfillment_status,
                    item_amount,shipping_fee,payable_amount,paid_amount,recipient_name_snapshot,
                    recipient_phone_snapshot,address_snapshot,created_at,payment_deadline_at,paid_at)
                VALUES(?,?,?,0,?,'SINGLE','v456-legacy-order-01','SHIPPED','PAID','SHIPPED',
                    150.00,0.00,150.00,150.00,'张三','13800138000',
                    CAST('{"province":"浙江省","city":"杭州市","district":"余杭区","detailAddress":"文一西路100号"}' AS JSON),
                    DATE_SUB(NOW(3),INTERVAL 2 DAY),DATE_ADD(DATE_SUB(NOW(3),INTERVAL 2 DAY),INTERVAL 15 MINUTE),
                    DATE_SUB(NOW(3),INTERVAL 2 DAY))
                """, merchantId, orderNo, customerId, warehouseA);
        long orderId = jdbc.queryForObject(
                "SELECT id FROM sales_order WHERE merchant_id=? AND order_no=?",
                Long.class, merchantId, orderNo);
        jdbc.update("""
                INSERT INTO sales_order_item(merchant_id,order_id,product_id,sku_id,product_name_snapshot,
                    style_code_snapshot,sku_code_snapshot,specification_snapshot,unit_price,quantity,
                    line_amount,price_source_snapshot,price_quote_snapshot)
                VALUES(?,?,?,?, 'V456-STYLE','V456-STYLE','V456-SKU',CAST('{}' AS JSON),50.00,3,150.00,
                    'BASE',CAST('{}' AS JSON))
                """, merchantId, orderId, productId, skuId);
        long itemId = orderItemId(orderId);
        jdbc.update("""
                INSERT INTO sales_order_item_reservation(merchant_id,order_id,order_item_id,warehouse_id,sku_id,quantity,status)
                VALUES(?,?,?,?,?,3,'DEDUCTED')
                """, merchantId, orderId, itemId, warehouseA, skuId);
        jdbc.update("""
                INSERT INTO inventory_txn(merchant_id,warehouse_id,sku_id,txn_type,on_hand_delta,reserved_delta,
                    reference_type,reference_id,remark)
                VALUES(?,?,?,'DEDUCT',-3,-3,'SALES_ORDER',?,'V456 旧单扣减流水')
                """, merchantId, warehouseA, skuId, orderId);
        long flowId = jdbc.queryForObject(
                "SELECT id FROM inventory_txn WHERE merchant_id=? AND reference_type='SALES_ORDER' AND reference_id=?",
                Long.class, merchantId, orderId);
        jdbc.update("""
                INSERT INTO inventory_cost_flow(flow_id,merchant_id,quantity_before,quantity_after,
                    cost_before,cost_delta,cost_after,basis)
                VALUES(?,?,5,2,100.00,-60.00,40.00,'WEIGHTED_AVERAGE')
                """, flowId, merchantId);
        jdbc.update("""
                INSERT INTO payment_transaction(merchant_id,order_id,customer_id,payment_channel,attempt_no,
                    out_trade_no,amount,currency,status,transaction_id)
                VALUES(?,?,?,'WECHAT',1,'V456LEGACY00000000000000000001',150.00,'CNY','SUCCESS',
                    '42000000000000000000000000000999')
                """, merchantId, orderId, customerId);
        jdbc.update("""
                INSERT INTO shipping_task(merchant_id,order_id,warehouse_id,status,carrier_code,tracking_no,
                    created_by,packed_by,packed_at,shipped_by,shipped_at)
                VALUES(?,?,?,'SHIPPED','shunfeng','V456LEGACYTRACK1',?,?,NOW(3),?,NOW(3))
                """, merchantId, orderId, warehouseA, staff1, staff1, staff1);
        long taskId = jdbc.queryForObject(
                "SELECT id FROM shipping_task WHERE merchant_id=? AND order_id=?",
                Long.class, merchantId, orderId);
        jdbc.update("""
                INSERT INTO logistics_waybill(merchant_id,task_id,provider,provider_order_no,carrier_code,
                    tracking_no,status,created_by,sync_status,track_json,track_at)
                VALUES(?,?,'EXTERNAL',?,'shunfeng','V456LEGACYTRACK1','ACTIVE',?,'SUCCESS',
                    CAST(? AS JSON),NOW(3))
                """, merchantId, taskId, orderNo, staff1,
                "[{\"time\":1765480000,\"type\":300003,\"description\":\"已签收\"}]");

        // Readable through the consumer detail (old shipment view, no packages).
        var consumerView = orders.getOrder(principal, orderNo);
        assertNotNull(consumerView.shipment());
        assertEquals("V456LEGACYTRACK1", consumerView.shipment().trackingNo());
        assertEquals(1, consumerView.shipment().tracks().size());
        assertTrue(consumerView.packageShipments().isEmpty());

        // A redelivered signed callback completes the legacy order in place;
        // no data migration is needed for stock orders.
        signedCallback("shunfeng", "V456LEGACYTRACK1");
        String[] state = orderState(orderId);
        assertEquals("COMPLETED", state[0]);
        assertEquals("SIGNED", state[1]);
        assertNotNull(state[3]);

        returnWholeOrder(orderNo, "150");
        assertEquals("REFUNDED", orderState(orderId)[0]);
        assertEquals(5, onHand(warehouseA));
        assertMoney("100", costValue(warehouseA));
        DIAGNOSTICS.verifyNoUnexpectedDeadlocks();
    }

    // ---- 4) SINGLE signed via callback and admin sync ----

    @Test
    void singleSignedViaCallbackAndAdminSyncCompleteOrder() throws Exception {
        purchaseReceive(warehouseA, 6, "20.00");

        var byCallback = paidOrder(2, false);
        shipSingle(byCallback, "V456CALLBACK001");
        signedCallback("shunfeng", "V456CALLBACK001");
        String[] state = orderState(byCallback.orderId());
        assertEquals("COMPLETED", state[0]);
        assertEquals("SIGNED", state[1]);
        assertNotNull(state[3]);
        String completedAt = state[3];
        // Duplicate signed callback is idempotent and keeps completed_at.
        signedCallback("shunfeng", "V456CALLBACK001");
        assertEquals(completedAt, orderState(byCallback.orderId())[3]);

        var bySync = paidOrder(2, false);
        shipSingle(bySync, "V456ADMINSYNC01");
        long waybillId = jdbc.queryForObject("""
                SELECT id FROM logistics_waybill WHERE merchant_id=? AND tracking_no='V456ADMINSYNC01'
                """, Long.class, merchantId);
        logisticsGateway.signedTracks = true;
        var synced = adminLogistics.sync(merchantId, waybillId, staff1, null,
                logisticsGateway, MERCHANT_CODE);
        assertEquals("SUCCESS", synced.syncStatus());
        state = orderState(bySync.orderId());
        assertEquals("COMPLETED", state[0]);
        assertEquals("SIGNED", state[1]);
        assertNotNull(state[3]);
        DIAGNOSTICS.verifyNoUnexpectedDeadlocks();
    }

    private void shipSingle(ConsumerOrderService.OrderView order, String trackingNo) {
        shipping.create(merchantId, order.orderNo(), staff1);
        long itemId = orderItemId(order.orderId());
        int quantity = jdbc.queryForObject(
                "SELECT quantity FROM sales_order_item WHERE merchant_id=? AND id=?",
                Integer.class, merchantId, itemId);
        shipping.pack(merchantId, order.orderNo(), staff1,
                List.of(new AdminShippingService.CheckItem(itemId, quantity)));
        shipping.ship(merchantId, order.orderNo(), staff1,
                new AdminShippingService.ShipCommand("shunfeng", trackingNo));
        assertEquals("SHIPPED", orderState(order.orderId())[0]);
    }

    // ---- 5) W04 switch compatibility ----

    @Test
    void multiSwitchOffBlocksSplitCheckoutButSingleStillWorks() throws Exception {
        purchaseReceive(warehouseA, 2, "20.00");
        purchaseReceive(warehouseB, 10, "30.00");
        ReflectionTestUtils.setField(orders, "multiWarehouseCheckoutEnabled", false);

        // 11 needs a split: checkout must stay blocked while the switch is off.
        tx().executeWithoutResult(s -> carts.addItem(principal, skuId, 11, null));
        var blocked = orders.getConfirmation(principal, addressId);
        assertFalse(blocked.canCreateOrder(),
                "多仓开关关闭时拆仓下单必须被拦截: " + blocked.blockingReasons());
        jdbc.update("""
                DELETE i FROM consumer_cart_item i
                JOIN consumer_cart c ON c.merchant_id=i.merchant_id AND c.id=i.cart_id
                WHERE i.merchant_id=? AND c.customer_id=?
                """, merchantId, customerId);

        // A single-warehouse-fulfillable order still checks out as SINGLE
        // from the warehouse that can fulfil it whole.
        var order = paidOrder(5, false);
        assertEquals("SINGLE", orderState(order.orderId())[2]);
        assertEquals(warehouseB, jdbc.queryForObject(
                "SELECT warehouse_id FROM sales_order WHERE merchant_id=? AND id=?",
                Long.class, merchantId, order.orderId()));
        assertEquals(2, onHand(warehouseA));
        assertEquals(5, onHand(warehouseB));
        DIAGNOSTICS.verifyNoUnexpectedDeadlocks();
    }

    // ---- 6) inventory flow reference filter ----

    @Test
    void inventoryFlowsReferenceFilterTracesOrderMovements() throws Exception {
        purchaseReceive(warehouseA, 5, "20.00");
        var order = paidOrder(3, false);

        var flows = warehouses.flows(merchantId, null, null, "SALES_ORDER", order.orderId(), 1, 20);
        assertTrue(flows.total() >= 1);
        assertTrue(flows.items().stream().allMatch(f ->
                "SALES_ORDER".equals(f.referenceType()) && f.referenceId() == order.orderId()));
        assertTrue(flows.items().stream().anyMatch(f ->
                "DEDUCT".equals(f.type()) && f.onHandDelta() == -3 && f.warehouseId() == warehouseA));
        // V55: new rows carry operator + before/after balances.
        var deduct = flows.items().stream().filter(f -> "DEDUCT".equals(f.type()))
                .findFirst().orElseThrow();
        assertEquals("SYSTEM", deduct.operatorType());
        assertNull(deduct.operatorId());
        assertEquals(5L, deduct.onHandBefore());
        assertEquals(2L, deduct.onHandAfter());
        assertEquals(3L, deduct.reservedBefore());
        assertEquals(0L, deduct.reservedAfter());
        var reserve = flows.items().stream().filter(f -> "RESERVE".equals(f.type()))
                .findFirst().orElseThrow();
        assertEquals("CUSTOMER", reserve.operatorType());
        assertNotNull(reserve.operatorId());
        assertEquals(0L, reserve.reservedBefore());
        assertEquals(3L, reserve.reservedAfter());

        BusinessException invalid = assertThrows(BusinessException.class,
                () -> warehouses.flows(merchantId, null, null, "sales_order", order.orderId(), 1, 20));
        assertEquals("INVENTORY_QUERY_INVALID", invalid.getCode());
        DIAGNOSTICS.verifyNoUnexpectedDeadlocks();
    }

    // ---- fakes ----

    private static final class FakePayGateway implements WechatPayGateway {
        @Override public boolean isEnabled() { return true; }
        @Override public String appId() { return "wx-v456-it"; }
        @Override public String merchantId() { return "1900000001"; }
        @Override public PaymentInvocation createPrepay(String outTradeNo, int totalFen,
                String openid, String description, String timeExpire) {
            throw new UnsupportedOperationException("V456 must not call WeChat");
        }
        @Override public Transaction query(String outTradeNo) {
            throw new UnsupportedOperationException("V456 must not query WeChat");
        }
        @Override public void close(String outTradeNo) {
            throw new UnsupportedOperationException("V456 must not close WeChat orders");
        }
        @Override public Transaction parseNotification(String serial, String nonce,
                String signature, String timestamp, String signatureType, String rawBody) {
            throw new UnsupportedOperationException("V456 supplies a verified notification fixture");
        }
    }

    private static final class NoNetworkRefundGateway implements WechatRefundGateway {
        @Override public boolean refundCreationEnabled() { return true; }
        @Override public boolean isEnabled() { return true; }
        @Override public RefundResult createRefund(String transactionId, String outRefundNo,
                long refundFen, long totalFen, String reason) {
            throw new AssertionError("refund must be rejected before provider call");
        }
        @Override public RefundResult queryRefund(String outRefundNo) {
            throw new AssertionError("unexpected refund query");
        }
        @Override public String parseRefundNotification(String serial, String nonce,
                String signature, String timestamp, String signType, String body) {
            throw new AssertionError("unexpected refund notification");
        }
    }

    private static final class FakeLabelClient extends Kuaidi100ElectronicWaybillClient {
        private final AtomicInteger orderCalls = new AtomicInteger();

        FakeLabelClient() {
            super(true, "v456-it-key", "v456-it-secret",
                    "https://api.kuaidi100.com/label/order",
                    "https://api.kuaidi100.com/label/order",
                    "https://api.kuaidi100.com/label/order", new ObjectMapper());
        }

        @Override public boolean enabled() { return true; }

        @Override
        public LabelOrderResponse order(Map<String, Object> parameters) {
            int sequence = orderCalls.incrementAndGet();
            return new LabelOrderResponse(
                    "V456ITTRACK" + String.format("%08d", sequence),
                    "V456IT-TASK-" + sequence,
                    "V456IT-CARRIER-ORDER-" + sequence,
                    "https://api.kuaidi100.com/label/V456IT-" + sequence + ".pdf",
                    null, null, null, "200", "success");
        }

        @Override
        public void cancel(Map<String, Object> parameters) {
            // V456 never cancels a label.
        }
    }

    private static final class FakeLogisticsGateway implements Kuaidi100LogisticsGateway {
        private final AtomicInteger queryCalls = new AtomicInteger();
        private volatile boolean signedTracks;

        @Override public boolean enabled() { return true; }
        @Override public boolean subscriptionEnabled() { return true; }
        @Override public boolean callbackEnabled() { return true; }

        @Override
        public List<WechatLogisticsGateway.Track> query(
                String carrierCode, String trackingNo, String recipientPhone) {
            queryCalls.incrementAndGet();
            long now = Instant.now().getEpochSecond();
            if (signedTracks) return List.of(
                    new WechatLogisticsGateway.Track(now, 1, "Fake track: 已揽收"),
                    new WechatLogisticsGateway.Track(now + 60, 300003, "Fake track: 已签收"));
            return List.of(new WechatLogisticsGateway.Track(now, 1, "Fake track: 已揽收"));
        }

        @Override
        public void subscribe(String carrierCode, String trackingNo, String recipientPhone,
                              String toAddress) {
            // Subscription outbox jobs are not drained in this suite.
        }

        @Override public boolean verifyCallbackSign(String rawParam, String sign) { return true; }

        @Override
        public CallbackPayload parseCallback(String rawParam) {
            return new CallbackPayload("shunfeng", "V456ITTRACK00000001", List.of());
        }
    }
}
