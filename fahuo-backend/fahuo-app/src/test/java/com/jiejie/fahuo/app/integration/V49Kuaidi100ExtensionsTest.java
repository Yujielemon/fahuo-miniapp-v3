package com.jiejie.fahuo.app.integration;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jiejie.fahuo.app.logistics.FakeKuaidi100Client;
import com.jiejie.fahuo.app.logistics.FakeKuaidi100LogisticsGateway;
import com.jiejie.fahuo.app.logistics.FakeKuaidi100ValueAddedClient;
import com.jiejie.fahuo.app.logistics.Kuaidi100CredentialCipher;
import com.jiejie.fahuo.app.logistics.Kuaidi100LogisticsGateway;
import com.jiejie.fahuo.app.logistics.Kuaidi100SubscriptionOutboxWorker;
import com.jiejie.fahuo.app.service.AdminLogisticsService;
import com.jiejie.fahuo.app.service.AdminOrderService;
import com.jiejie.fahuo.app.service.AdminShippingService;
import com.jiejie.fahuo.app.service.AdminWarehouseService;
import com.jiejie.fahuo.app.service.ConsumerAddressService;
import com.jiejie.fahuo.app.service.ConsumerLogisticsService;
import com.jiejie.fahuo.app.service.ConsumerOrderService;
import com.jiejie.fahuo.app.service.ConsumerPaymentService;
import com.jiejie.fahuo.app.service.Kuaidi100AccountService;
import com.jiejie.fahuo.app.service.Kuaidi100CustomPrintService;
import com.jiejie.fahuo.app.service.Kuaidi100InterceptService;
import com.jiejie.fahuo.app.service.Kuaidi100LabelService;
import com.jiejie.fahuo.app.service.Kuaidi100SmsService;
import com.jiejie.fahuo.app.service.Kuaidi100ValueAddedService;
import com.jiejie.fahuo.app.web.AdminShippingController;
import com.jiejie.fahuo.app.wechat.WechatLogisticsGateway.Track;
import com.jiejie.fahuo.app.wechat.WechatPayGateway;
import com.jiejie.fahuo.auth.model.ConsumerPrincipal;
import com.jiejie.fahuo.auth.model.StaffPrincipal;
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
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * V49: Kuaidi100 value-added extension tests.
 *
 * <p>Items (user-confirmed 2026-12-10): (1) auto-apply label after pack;
 * (2) smart tracking-number detection; (3) intercept / address change;
 * (4) smart ETA; (5) price estimate + carrier availability; (6) map track;
 * (7) custom print (packing list); (8) SMS; (9) waybill attachments.
 *
 * <p>All provider calls go through the in-test fakes; the real Kuaidi100 API
 * is never called and no real test quota is consumed. Runs against a scratch
 * MySQL given by -Dv49.test.jdbc.url (user/password default "test"/"test").
 * Skipped when the property is absent, so CI without that database is
 * unaffected. Never point it at the live fahuo_v3_test database.
 */
class V49Kuaidi100ExtensionsTest {

    private JdbcTemplate freshDatabase() {
        String url = System.getProperty("v49.test.jdbc.url");
        Assumptions.assumeTrue(url != null && !url.isBlank(), "V49 scratch MySQL not configured");
        JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(url,
                System.getProperty("v49.test.jdbc.user", "test"),
                System.getProperty("v49.test.jdbc.password", "test")));
        Flyway.configure().dataSource(jdbc.getDataSource()).locations("classpath:db/migration")
                .cleanDisabled(false).load().clean();
        Flyway.configure().dataSource(jdbc.getDataSource()).locations("classpath:db/migration")
                .load().migrate();
        return jdbc;
    }

    private record Config(boolean autoApplyEnabled, String autoSelectMode, boolean smsEnabled,
                          String customPrintTempid) {}

    private record OrderData(long id, String orderNo, BigDecimal payable, long taskId) {}

    private record Fixture(
            JdbcTemplate jdbc, long merchantId, String merchantCode,
            long warehouseId, long skuId, long actor,
            ConsumerAddressService addresses, ConsumerOrderService orders,
            ConsumerPaymentService payments, AdminOrderService adminOrders,
            AdminShippingService shipping, AdminLogisticsService logistics,
            AdminShippingController shippingController,
            Kuaidi100AccountService accounts, Kuaidi100LabelService labels,
            FakeKuaidi100Client client, FakeKuaidi100ValueAddedClient valueAddedClient,
            Kuaidi100ValueAddedService valueAdded, Kuaidi100InterceptService intercepts,
            Kuaidi100CustomPrintService customPrint, Kuaidi100SmsService sms,
            Kuaidi100SubscriptionOutboxWorker worker, ConsumerLogisticsService consumerLogistics,
            FakeKuaidi100LogisticsGateway gateway, int serial) {}

    private int serial;

    private String key(String prefix) {
        return prefix + "-v49-" + (++serial) + "-000000";
    }

    private long id(JdbcTemplate jdbc, String sql, Object... args) {
        return jdbc.queryForObject(sql, Long.class, args);
    }

    private String state(JdbcTemplate jdbc, String sql, Object... args) {
        return jdbc.queryForObject(sql, String.class, args);
    }

    private Fixture fixture() {
        return fixture(new Config(true, "PRIORITY", false, "TPL-V49-TEST"));
    }

    private Fixture fixture(Config cfg) {
        JdbcTemplate jdbc = freshDatabase();
        serial = 0;
        String merchantCode = "v49log" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        jdbc.update("INSERT INTO sys_merchant(merchant_code,merchant_name) VALUES(?,?)",
                merchantCode, "V49 value-added test");
        long merchantId = id(jdbc, "SELECT id FROM sys_merchant WHERE merchant_code=?", merchantCode);
        jdbc.update("""
                INSERT INTO sys_staff
                (merchant_id,username,password_hash,display_name,status,failed_login_count,password_changed_at)
                VALUES(?,?,'test-only-hash',?,1,0,NOW(3))
                """, merchantId, "actor", "actor");
        long actor = id(jdbc, "SELECT id FROM sys_staff WHERE merchant_id=? AND username='actor'", merchantId);

        jdbc.update("""
                INSERT INTO product(merchant_id,style_code,product_name,status,deleted,base_price)
                VALUES(?,'V49-LOG-STYLE','V49物流测试商品',1,0,50.00)
                """, merchantId);
        long productId = id(jdbc, "SELECT id FROM product WHERE merchant_id=? AND style_code='V49-LOG-STYLE'", merchantId);
        jdbc.update("""
                INSERT INTO product_sku(merchant_id,product_id,sku_code,color_name,size_name,status)
                VALUES(?,?,'V49-LOG-SKU','black','M',1)
                """, merchantId, productId);
        long skuId = id(jdbc, "SELECT id FROM product_sku WHERE merchant_id=? AND sku_code='V49-LOG-SKU'", merchantId);

        OperationLogService logs = new OperationLogService(jdbc);
        DataSourceTransactionManager tm = new DataSourceTransactionManager(jdbc.getDataSource());
        AdminWarehouseService warehouses = new AdminWarehouseService(jdbc, tm, logs);
        long warehouseId = warehouses.saveWarehouse(merchantId, null, actor,
                new AdminWarehouseService.WarehouseCommand("MAIN", "主仓", null, 1, true, 0)).id();
        jdbc.update("""
                INSERT INTO inventory
                (merchant_id,warehouse_id,sku_id,on_hand_qty,reserved_qty,cost_qty,cost_value)
                VALUES(?,?,?,10,0,10,100.00)
                """, merchantId, warehouseId, skuId);
        jdbc.update("INSERT INTO merchant_shipping_config(merchant_id,flat_shipping_fee,status) VALUES(?,0.00,1)",
                merchantId);

        ConsumerAddressService addresses = new ConsumerAddressService(jdbc, merchantCode);
        ConsumerPriceQuoteService quotes = new ConsumerPriceQuoteService(
                jdbc, new SchemeEPricingService(jdbc), merchantCode);
        ConsumerOrderService orders = new ConsumerOrderService(jdbc, quotes, addresses, merchantCode);
        ConsumerPaymentService payments = new ConsumerPaymentService(jdbc, new WechatPayGateway() {
            @Override public boolean isEnabled() { return true; }
            @Override public String appId() { return "wx-v49-log-test"; }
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

        byte[] encryptionKey = new byte[32];
        Kuaidi100CredentialCipher cipher = new Kuaidi100CredentialCipher(
                Base64.getEncoder().encodeToString(encryptionKey));
        Kuaidi100AccountService accounts = new Kuaidi100AccountService(
                jdbc, tm, logs, cipher, new ObjectMapper());
        // Two carriers on the same warehouse: shunfeng priority 1, zhongtong priority 2.
        Kuaidi100AccountService.AccountView shunfeng = accounts.saveAccount(merchantId, actor,
                new Kuaidi100AccountService.AccountCommand(
                        null, warehouseId, "shunfeng", "V49测试网点-shunfeng", true,
                        new Kuaidi100AccountService.CredentialsCommand(
                                "partner-id", "partner-key", "partner-secret", "partner-name",
                                "custom-net", "custom-tb-net", "custom-code", "custom-check-man")));
        Kuaidi100AccountService.AccountView zhongtong = accounts.saveAccount(merchantId, actor,
                new Kuaidi100AccountService.AccountCommand(
                        null, warehouseId, "zhongtong", "V49测试网点-zhongtong", true,
                        new Kuaidi100AccountService.CredentialsCommand(
                                "partner-id", "partner-key", "partner-secret", "partner-name",
                                "custom-net", "custom-tb-net", "custom-code", "custom-check-man")));
        accounts.savePolicies(merchantId, actor, warehouseId, List.of(
                new Kuaidi100AccountService.PolicyCommand(
                        shunfeng.id(), "shunfeng", 1, true, true, "SHIPPER", "标准快递",
                        "CLOUD", "v49-test-template", null, null, "v49-test-printer",
                        "测试服装", new BigDecimal("1.000")),
                new Kuaidi100AccountService.PolicyCommand(
                        zhongtong.id(), "zhongtong", 2, true, true, "SHIPPER", "标准快递",
                        "CLOUD", "v49-test-template", null, null, "v49-test-printer",
                        "测试服装", new BigDecimal("1.000"))));
        accounts.saveSender(merchantId, actor,
                new Kuaidi100AccountService.SenderCommand(
                        warehouseId, "测试寄件人", "13800138000", "测试公司",
                        "浙江省", "杭州市", "西湖区", "测试寄件地址"));

        FakeKuaidi100Client client = new FakeKuaidi100Client();
        FakeKuaidi100ValueAddedClient valueAddedClient = new FakeKuaidi100ValueAddedClient();
        Kuaidi100ValueAddedService valueAdded = new Kuaidi100ValueAddedService(
                jdbc, valueAddedClient, accounts, new ObjectMapper());
        Kuaidi100LabelService labels = new Kuaidi100LabelService(
                jdbc, tm, adminOrders, accounts, client, cipher, logs, new ObjectMapper(),
                merchantCode, "https://test.example/kuaidi100/print-callback", "v49-test-callback-salt",
                valueAdded, cfg.autoSelectMode(), cfg.autoApplyEnabled());
        Kuaidi100SmsService sms = new Kuaidi100SmsService(jdbc, valueAddedClient,
                cfg.smsEnabled(), "发货", "TID-SHIPPED", "TID-SIGNED");
        AdminShippingService shipping = new AdminShippingService(jdbc, tm, adminOrders, null, sms);
        AdminLogisticsService logistics = new AdminLogisticsService(jdbc, tm, adminOrders, logs, sms);
        AdminShippingController shippingController = new AdminShippingController(
                shipping, logistics, null, null, labels, merchantCode);
        Kuaidi100InterceptService intercepts = new Kuaidi100InterceptService(
                jdbc, tm, accounts, valueAddedClient, new ObjectMapper(), merchantCode,
                "https://test.example/kuaidi100/intercept-callback", "v49-test-callback-salt");
        Kuaidi100CustomPrintService customPrint = new Kuaidi100CustomPrintService(
                jdbc, tm, valueAddedClient, new ObjectMapper(), cfg.customPrintTempid(),
                "IMAGE", "", "https://test.example/kuaidi100/print-callback", "v49-test-callback-salt");
        FakeKuaidi100LogisticsGateway gateway = new FakeKuaidi100LogisticsGateway();
        Kuaidi100SubscriptionOutboxWorker worker = new Kuaidi100SubscriptionOutboxWorker(
                jdbc, tm, gateway, logs, true, sms);
        ConsumerLogisticsService consumerLogistics = new ConsumerLogisticsService(jdbc, tm, valueAdded);

        return new Fixture(jdbc, merchantId, merchantCode, warehouseId, skuId, actor,
                addresses, orders, payments, adminOrders, shipping, logistics,
                shippingController, accounts, labels, client, valueAddedClient,
                valueAdded, intercepts, customPrint, sms, worker, consumerLogistics,
                gateway, serial);
    }

    private record Buyer(ConsumerPrincipal principal, long address, String openid) {}

    private Buyer buyer(Fixture f) {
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
        f.jdbc().update("""
                INSERT INTO consumer_cart_item(merchant_id,cart_id,sku_id,quantity,is_selected)
                VALUES(?,?,?,?,1)
                """, f.merchantId(), cartId, f.skuId(), 1);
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
        transaction.setAppid("wx-v49-log-test");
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
        return paidPackedOrder(f, buyer(f));
    }

    private OrderData paidPackedOrder(Fixture f, Buyer buyer) {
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

    private OrderData paidPackedShippedOrder(Fixture f, String carrier, String trackingNo) {
        return paidPackedShippedOrder(f, buyer(f), carrier, trackingNo);
    }

    private OrderData paidPackedShippedOrder(Fixture f, Buyer buyer, String carrier, String trackingNo) {
        OrderData order = paidPackedOrder(f, buyer);
        f.client().setNextTrackingNo(trackingNo);
        Kuaidi100LabelService.LabelView waybill = f.labels().createLabel(f.merchantId(), f.actor(),
                new Kuaidi100LabelService.CreateLabelCommand(
                        order.orderNo(), carrier, key("label"), new BigDecimal("1.000"), "测试服装", "V49 business test"));
        f.jdbc().update("UPDATE logistics_waybill SET print_status='SUCCESS' WHERE merchant_id=? AND id=?",
                f.merchantId(), waybill.id());
        f.shipping().ship(f.merchantId(), order.orderNo(), f.actor(),
                new AdminShippingService.ShipCommand(carrier, trackingNo));
        return order;
    }

    private long waybillId(Fixture f, OrderData order) {
        return id(f.jdbc(), "SELECT id FROM logistics_waybill WHERE merchant_id=? AND task_id=?",
                f.merchantId(), order.taskId());
    }

    private void setTracks(Fixture f, long waybillId, String trackJson) {
        f.jdbc().update("UPDATE logistics_waybill SET track_json=? WHERE merchant_id=? AND id=?",
                trackJson, f.merchantId(), waybillId);
    }

    private String md5Hex(String value) {
        try {
            byte[] bytes = MessageDigest.getInstance("MD5").digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (byte b : bytes) hex.append(String.format("%02X", b));
            return hex.toString();
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private StaffPrincipal staff(Fixture f) {
        return new StaffPrincipal(f.actor(), f.merchantId(), "actor", "actor", List.of(), List.of());
    }

    // ---- Item 1: auto-apply label after pack ----

    @Test
    void packAutoAppliesLabelWithAutoRequestKey() {
        Fixture f = fixture();
        Buyer buyer = buyer(f);
        ConsumerOrderService.OrderView order = checkout(f, buyer);
        pay(f, buyer, order);
        AdminShippingService.Row task = f.shipping().create(f.merchantId(), order.orderNo(), f.actor());
        long itemId = id(f.jdbc(), "SELECT id FROM sales_order_item WHERE merchant_id=? AND order_id=?",
                f.merchantId(), order.orderId());
        int quantity = f.jdbc().queryForObject("""
                SELECT quantity FROM sales_order_item WHERE merchant_id=? AND id=?
                """, Integer.class, f.merchantId(), itemId);
        f.client().setNextTrackingNo("SFV49AUTO0001");
        var row = f.shippingController().pack(staff(f), order.orderNo(),
                List.of(new AdminShippingService.CheckItem(itemId, quantity)));
        assertEquals("PACKED", row.data().taskStatus());
        assertEquals("SUCCESS", state(f.jdbc(), """
                SELECT status FROM logistics_label_order WHERE merchant_id=? AND task_id=?
                """, f.merchantId(), task.taskId()));
        // createLabel stores per-carrier attempt keys as requestKey + '-' + carrier.
        assertEquals("AUTO-" + order.orderNo() + "-shunfeng", state(f.jdbc(), """
                SELECT request_key FROM logistics_label_order WHERE merchant_id=? AND task_id=?
                """, f.merchantId(), task.taskId()));
        assertEquals(1L, id(f.jdbc(), """
                SELECT COUNT(*) FROM logistics_waybill WHERE merchant_id=? AND task_id=?
                """, f.merchantId(), task.taskId()));
        assertEquals("SFV49AUTO0001", state(f.jdbc(), """
                SELECT tracking_no FROM logistics_waybill WHERE merchant_id=? AND task_id=?
                """, f.merchantId(), task.taskId()));
    }

    @Test
    void packWithAutoApplyDisabledCreatesNoLabel() {
        Fixture f = fixture(new Config(false, "PRIORITY", false, "TPL-V49-TEST"));
        OrderData order = paidPackedOrder(f);
        assertEquals(0L, id(f.jdbc(), """
                SELECT COUNT(*) FROM logistics_label_order WHERE merchant_id=? AND task_id=?
                """, f.merchantId(), order.taskId()));
        // The manual button flow still works afterwards.
        f.client().setNextTrackingNo("SFV49MANU0001");
        Kuaidi100LabelService.LabelView waybill = f.labels().createLabel(f.merchantId(), f.actor(),
                new Kuaidi100LabelService.CreateLabelCommand(
                        order.orderNo(), "shunfeng", key("label"), new BigDecimal("1.000"), "测试服装", "manual"));
        assertEquals("ACTIVE", waybill.status());
    }

    @Test
    void packStillSucceedsWhenAutoApplyTimesOut() {
        Fixture f = fixture();
        Buyer buyer = buyer(f);
        ConsumerOrderService.OrderView order = checkout(f, buyer);
        pay(f, buyer, order);
        AdminShippingService.Row task = f.shipping().create(f.merchantId(), order.orderNo(), f.actor());
        long itemId = id(f.jdbc(), "SELECT id FROM sales_order_item WHERE merchant_id=? AND order_id=?",
                f.merchantId(), order.orderId());
        int quantity = f.jdbc().queryForObject("""
                SELECT quantity FROM sales_order_item WHERE merchant_id=? AND id=?
                """, Integer.class, f.merchantId(), itemId);
        f.client().setOrderMode(FakeKuaidi100Client.Mode.TIMEOUT);
        var row = f.shippingController().pack(staff(f), order.orderNo(),
                List.of(new AdminShippingService.CheckItem(itemId, quantity)));
        assertEquals("PACKED", row.data().taskStatus());
        assertEquals("UNKNOWN", state(f.jdbc(), """
                SELECT status FROM logistics_label_order WHERE merchant_id=? AND task_id=?
                """, f.merchantId(), task.taskId()));
    }

    // ---- Item 2: smart tracking-number detection ----

    @Test
    void detectCarrierReturnsOrderedCandidates() {
        Fixture f = fixture();
        var candidates = f.valueAdded().detect("SF1234567890");
        assertEquals(2, candidates.size());
        assertEquals("SF", candidates.get(0).carrierCode());
        assertEquals("shunfeng", candidates.get(0).kuaidi100Code());
        assertEquals(1, f.valueAddedClient().detectCalls.get());
        f.valueAddedClient().detectEmptyNumbers.add("UNKNOWN000");
        assertTrue(f.valueAdded().detect("UNKNOWN000").isEmpty());
    }

    // ---- Item 3: intercept / address change ----

    @Test
    void interceptRejectsPackedOrder() {
        Fixture f = fixture();
        OrderData order = paidPackedOrder(f);
        f.client().setNextTrackingNo("ZTOV49PACK0001");
        Kuaidi100LabelService.LabelView waybill = f.labels().createLabel(f.merchantId(), f.actor(),
                new Kuaidi100LabelService.CreateLabelCommand(
                        order.orderNo(), "zhongtong", key("label"), new BigDecimal("1.000"), "测试服装", "V49"));
        BusinessException rejected = assertThrows(BusinessException.class, () ->
                f.intercepts().requestIntercept(f.merchantId(), f.actor(), waybill.id(),
                        new Kuaidi100InterceptService.InterceptCommand(
                                "RETURN_SEND_STATION", "测试拦截", null, null, null, null)));
        assertTrue(rejected.getCode().contains("INTERCEPT"), rejected.getCode());
        assertEquals(0, f.valueAddedClient().interceptCalls.get());
    }

    @Test
    void interceptRejectsUnsupportedCarrierAndType() {
        Fixture f = fixture();
        // Shunfeng is in no intercept support matrix row.
        OrderData order = paidPackedShippedOrder(f, "shunfeng", "SFV49INT0001");
        long waybill = waybillId(f, order);
        BusinessException rejected = assertThrows(BusinessException.class, () ->
                f.intercepts().requestIntercept(f.merchantId(), f.actor(), waybill,
                        new Kuaidi100InterceptService.InterceptCommand(
                                "RETURN_SEND_STATION", "测试拦截", null, null, null, null)));
        assertTrue(rejected.getCode().contains("INTERCEPT"), rejected.getCode());
        // MODIFY_ADDR without a new recipient is rejected before any provider call.
        OrderData order2 = paidPackedShippedOrder(f, "zhongtong", "ZTOV49INT0002");
        long waybill2 = waybillId(f, order2);
        BusinessException invalid = assertThrows(BusinessException.class, () ->
                f.intercepts().requestIntercept(f.merchantId(), f.actor(), waybill2,
                        new Kuaidi100InterceptService.InterceptCommand(
                                "MODIFY_ADDR", "改地址", null, null, null, null)));
        assertTrue(invalid.getCode().contains("INTERCEPT"), invalid.getCode());
        assertEquals(0, f.valueAddedClient().interceptCalls.get());
    }

    @Test
    void interceptFullFlowWithCallbackAndStatus() {
        Fixture f = fixture();
        OrderData order = paidPackedShippedOrder(f, "zhongtong", "ZTOV49INT0001");
        long waybill = waybillId(f, order);
        var view = f.intercepts().requestIntercept(f.merchantId(), f.actor(), waybill,
                new Kuaidi100InterceptService.InterceptCommand(
                        "RETURN_SEND_ADDR", "客户要求退回", null, null, null, null));
        assertEquals("REQUESTED", view.status());
        assertEquals(1, f.valueAddedClient().interceptCalls.get());
        assertEquals("zhongtong", f.valueAddedClient().lastInterceptParams.get("kuaidicom"));
        assertEquals("ZTOV49INT0001", f.valueAddedClient().lastInterceptParams.get("kuaidinum"));

        // Duplicate request while one is active is refused.
        assertThrows(BusinessException.class, () ->
                f.intercepts().requestIntercept(f.merchantId(), f.actor(), waybill,
                        new Kuaidi100InterceptService.InterceptCommand(
                                "RETURN_SEND_ADDR", "重复拦截", null, null, null, null)));

        // Provider callback: sign = MD5(param + salt), uppercase.
        String param = """
                {"kuaidicom":"zhongtong","kuaidinum":"ZTOV49INT0001","interceptResult":1,"interceptResultDesc":"拦截成功","returnKuaidiNum":"RTV49RET0001"}
                """;
        assertTrue(f.intercepts().applyInterceptCallback(param, md5Hex(param + "v49-test-callback-salt")));
        assertEquals("SUCCESS", state(f.jdbc(), """
                SELECT status FROM kuaidi100_intercept_order WHERE merchant_id=? AND waybill_id=?
                """, f.merchantId(), waybill));
        assertEquals("RTV49RET0001", state(f.jdbc(), """
                SELECT return_tracking_no FROM kuaidi100_intercept_order WHERE merchant_id=? AND waybill_id=?
                """, f.merchantId(), waybill));

        // Status query returns the stored terminal row as-is (no provider call):
        // the callback already set SUCCESS with the carrier's return tracking no.
        var status = f.intercepts().interceptStatus(f.merchantId(), waybill);
        assertEquals("SUCCESS", status.status());
        assertEquals("RTV49RET0001", status.returnTrackingNo());
        assertEquals(0, f.valueAddedClient().interceptStatusCalls.get());
    }

    @Test
    void interceptModifyAddrSendsNewRecipientAndCancels() {
        Fixture f = fixture();
        OrderData order = paidPackedShippedOrder(f, "zhongtong", "ZTOV49INT0003");
        long waybill = waybillId(f, order);
        var view = f.intercepts().requestIntercept(f.merchantId(), f.actor(), waybill,
                new Kuaidi100InterceptService.InterceptCommand(
                        "MODIFY_ADDR", "收件人改地址", "新收件人", "13900139001",
                        "北京市朝阳区新地址1号", null));
        assertEquals("REQUESTED", view.status());
        @SuppressWarnings("unchecked")
        Map<String, Object> recMan = (Map<String, Object>) f.valueAddedClient().lastInterceptParams.get("recManInfo");
        assertNotNull(recMan);
        assertEquals("新收件人", recMan.get("name"));
        assertEquals("北京市朝阳区新地址1号", recMan.get("printAddr"));

        var cancelled = f.intercepts().cancelIntercept(f.merchantId(), f.actor(), waybill, "客户取消");
        assertEquals("CANCELLED", cancelled.status());
        assertEquals(1, f.valueAddedClient().cancelInterceptCalls.get());
    }

    // ---- Item 4: smart ETA ----

    @Test
    void etaInTransitModeUsesTrackHistory() {
        Fixture f = fixture();
        OrderData order = paidPackedShippedOrder(f, "shunfeng", "SFV49ETA0001");
        long waybill = waybillId(f, order);
        setTracks(f, waybill, """
                [{"time":1765400000,"type":200001,"description":"快件运输中"},
                 {"time":1765410000,"type":200001,"description":"快件到达分拨中心"}]
                """);
        var eta = f.valueAdded().estimateArrival(f.merchantId(), waybill);
        assertEquals("IN_TRANSIT", eta.mode());
        assertEquals("2026-12-12 18:00:00", eta.arrivalTime());
        assertEquals("2", eta.deliveryExpendTimeDays());
        assertEquals(1, f.valueAddedClient().etaCalls.get());
        assertTrue(f.valueAddedClient().lastEtaParams.containsKey("logistics"));
    }

    @Test
    void etaFullRouteModeBeforeShipping() {
        Fixture f = fixture();
        OrderData order = paidPackedOrder(f);
        f.client().setNextTrackingNo("SFV49ETA0002");
        Kuaidi100LabelService.LabelView waybill = f.labels().createLabel(f.merchantId(), f.actor(),
                new Kuaidi100LabelService.CreateLabelCommand(
                        order.orderNo(), "shunfeng", key("label"), new BigDecimal("1.000"), "测试服装", "V49"));
        var eta = f.valueAdded().estimateArrival(f.merchantId(), waybill.id());
        assertEquals("FULL_ROUTE", eta.mode());
        assertEquals("2026-12-12 18:00:00", eta.arrivalTime());
        assertFalse(f.valueAddedClient().lastEtaParams.containsKey("logistics"));
    }

    // ---- Item 5: price + availability ----

    @Test
    void quoteReturnsPerCarrierPriceAndReachability() {
        Fixture f = fixture();
        OrderData order = paidPackedOrder(f);
        var rows = f.valueAdded().quote(f.merchantId(),
                new Kuaidi100ValueAddedService.QuoteCommand(
                        order.orderNo(), null, null, null, null, null, null, null, null));
        assertEquals(2, rows.size());
        assertEquals("shunfeng", rows.get(0).carrierCode());
        assertEquals(Boolean.TRUE, rows.get(0).reachable());
        assertEquals(new BigDecimal("23.00"), rows.get(0).price());
        assertEquals("zhongtong", rows.get(1).carrierCode());
        assertEquals(new BigDecimal("12.00"), rows.get(1).price());
    }

    @Test
    void cheapestReachableSkipsUnreachableCarrier() {
        Fixture f = fixture(new Config(true, "CHEAPEST_REACHABLE", false, "TPL-V49-TEST"));
        OrderData order = paidPackedOrder(f);
        f.valueAddedClient().unreachableCarriers.add("zhongtong");
        f.client().setNextTrackingNo("SFV49CHEAP0001");
        Kuaidi100LabelService.LabelView waybill = f.labels().createLabel(f.merchantId(), f.actor(),
                new Kuaidi100LabelService.CreateLabelCommand(
                        order.orderNo(), null, key("label"), new BigDecimal("1.000"), "测试服装", "V49"));
        // zhongtong is cheaper but unreachable, so the priority carrier wins.
        assertEquals("shunfeng", waybill.carrierCode());
    }

    @Test
    void cheapestReachablePicksCheapestReachableCarrier() {
        Fixture f = fixture(new Config(true, "CHEAPEST_REACHABLE", false, "TPL-V49-TEST"));
        OrderData order = paidPackedOrder(f);
        f.client().setNextTrackingNo("ZTOV49CHEAP0002");
        Kuaidi100LabelService.LabelView waybill = f.labels().createLabel(f.merchantId(), f.actor(),
                new Kuaidi100LabelService.CreateLabelCommand(
                        order.orderNo(), null, key("label"), new BigDecimal("1.000"), "测试服装", "V49"));
        assertEquals("zhongtong", waybill.carrierCode());
    }

    @Test
    void cheapestReachableFallsBackToPriorityWhenAllUnreachable() {
        Fixture f = fixture(new Config(true, "CHEAPEST_REACHABLE", false, "TPL-V49-TEST"));
        OrderData order = paidPackedOrder(f);
        f.valueAddedClient().unreachableCarriers.add("shunfeng");
        f.valueAddedClient().unreachableCarriers.add("zhongtong");
        f.client().setNextTrackingNo("SFV49CHEAP0003");
        Kuaidi100LabelService.LabelView waybill = f.labels().createLabel(f.merchantId(), f.actor(),
                new Kuaidi100LabelService.CreateLabelCommand(
                        order.orderNo(), null, key("label"), new BigDecimal("1.000"), "测试服装", "V49"));
        assertEquals("shunfeng", waybill.carrierCode());
    }

    // ---- Item 6: map track ----

    @Test
    void mapTrackParsesNodesAndThrottlesForThirtyMinutes() {
        Fixture f = fixture();
        OrderData order = paidPackedShippedOrder(f, "shunfeng", "SFV49MAP0001");
        long waybill = waybillId(f, order);
        var first = f.valueAdded().mapTrack(f.merchantId(), waybill);
        assertEquals("https://map.kuaidi100.com/trail/TEST", first.trailUrl());
        assertEquals(2, first.nodes().size());
        assertEquals("快件已揽收", first.nodes().get(0).description());
        assertEquals(117.12, first.nodes().get(0).lng());
        assertFalse(first.fromCache());
        assertEquals(1, f.valueAddedClient().mapTrackCalls.get());
        // Second call within 30 minutes returns the cached row, no provider call.
        var second = f.valueAdded().mapTrack(f.merchantId(), waybill);
        assertTrue(second.fromCache());
        assertEquals(1, f.valueAddedClient().mapTrackCalls.get());
        assertEquals(2, second.nodes().size());
    }

    // ---- Item 7: custom print ----

    @Test
    void customPrintAssemblesPackingListParams() {
        Fixture f = fixture();
        OrderData order = paidPackedShippedOrder(f, "shunfeng", "SFV49PRINT0001");
        long waybill = waybillId(f, order);
        var view = f.customPrint().printPackingList(f.merchantId(), f.actor(), waybill);
        assertEquals("REQUESTED", view.status());
        assertEquals("https://print.kuaidi100.com/short/TEST", view.labelUrl());
        assertEquals("PRINT-TASK-1", view.providerTaskId());
        assertEquals(1, f.valueAddedClient().customPrintCalls.get());
        assertEquals("TPL-V49-TEST", f.valueAddedClient().lastCustomPrintParams.get("tempId"));
        @SuppressWarnings("unchecked")
        Map<String, Object> customParam =
                (Map<String, Object>) f.valueAddedClient().lastCustomPrintParams.get("customParam");
        assertNotNull(customParam);
        assertEquals(order.orderNo(), customParam.get("orderNo"));
        assertEquals("测试收件人", customParam.get("recipientName"));
        assertEquals("13900139000", customParam.get("recipientPhone"));
        assertEquals("SFV49PRINT0001", customParam.get("trackingNo"));
        assertNotNull(customParam.get("itemLines"));
        assertNotNull(customParam.get("totalAmount"));
    }

    @Test
    void customPrintRequiresConfiguredTemplate() {
        Fixture f = fixture(new Config(true, "PRIORITY", false, ""));
        OrderData order = paidPackedShippedOrder(f, "shunfeng", "SFV49PRINT0002");
        long waybill = waybillId(f, order);
        BusinessException missing = assertThrows(BusinessException.class, () ->
                f.customPrint().printPackingList(f.merchantId(), f.actor(), waybill));
        assertEquals("KUAIDI100_CUSTOM_PRINT_TEMPLATE_MISSING", missing.getCode());
        assertEquals(0, f.valueAddedClient().customPrintCalls.get());
    }

    // ---- Item 8: SMS ----

    @Test
    void smsDefaultOffSendsNothingOnShip() {
        Fixture f = fixture();
        OrderData order = paidPackedShippedOrder(f, "shunfeng", "SFV49SMS0001");
        assertEquals(0L, id(f.jdbc(), """
                SELECT COUNT(*) FROM logistics_provider_job
                WHERE merchant_id=? AND job_type IN ('SMS_SHIPPED','SMS_SIGNED')
                """, f.merchantId()));
        f.worker().processDueJobs();
        assertEquals(0, f.valueAddedClient().smsCalls.get());
    }

    @Test
    void smsShippedSentOnceAndDeduped() {
        Fixture f = fixture(new Config(true, "PRIORITY", true, "TPL-V49-TEST"));
        OrderData order = paidPackedShippedOrder(f, "shunfeng", "SFV49SMS0002");
        long waybill = waybillId(f, order);
        assertEquals(1L, id(f.jdbc(), """
                SELECT COUNT(*) FROM logistics_provider_job
                WHERE merchant_id=? AND waybill_id=? AND job_type='SMS_SHIPPED'
                """, f.merchantId(), waybill));
        // Re-enqueueing the same waybill/template is a no-op.
        f.sms().enqueueShippedSms(f.merchantId(), waybill);
        assertEquals(1L, id(f.jdbc(), """
                SELECT COUNT(*) FROM logistics_provider_job
                WHERE merchant_id=? AND waybill_id=? AND job_type='SMS_SHIPPED'
                """, f.merchantId(), waybill));
        f.worker().processDueJobs();
        assertEquals(1, f.valueAddedClient().smsCalls.get());
        assertEquals("13900139000", f.valueAddedClient().lastSmsPhone);
        assertEquals("TID-SHIPPED", f.valueAddedClient().lastSmsTid);
        assertEquals(order.orderNo(), f.valueAddedClient().lastSmsContent.get("orderNo"));
        assertEquals("SUCCEEDED", state(f.jdbc(), """
                SELECT status FROM logistics_provider_job
                WHERE merchant_id=? AND waybill_id=? AND job_type='SMS_SHIPPED'
                """, f.merchantId(), waybill));
        // A second worker pass sends nothing more.
        f.worker().processDueJobs();
        assertEquals(1, f.valueAddedClient().smsCalls.get());
    }

    @Test
    void smsSignedSentFromTrackCallback() {
        Fixture f = fixture(new Config(true, "PRIORITY", true, "TPL-V49-TEST"));
        OrderData order = paidPackedShippedOrder(f, "shunfeng", "SFV49SMS0003");
        long waybill = waybillId(f, order);
        boolean matched = f.logistics().applyKuaidi100Callback(f.merchantCode(),
                new Kuaidi100LogisticsGateway.CallbackPayload("shunfeng", "SFV49SMS0003",
                        List.of(new Track(1765480000L, 300003, "已签收"))));
        assertTrue(matched);
        assertEquals(1L, id(f.jdbc(), """
                SELECT COUNT(*) FROM logistics_provider_job
                WHERE merchant_id=? AND waybill_id=? AND job_type='SMS_SIGNED'
                """, f.merchantId(), waybill));
        f.worker().processDueJobs();
        // Both outbox jobs are sent: the shipped SMS (enqueued at ship) and the
        // signed SMS (enqueued by the callback); the signed one is sent last.
        assertEquals(2, f.valueAddedClient().smsCalls.get());
        assertEquals("TID-SIGNED", f.valueAddedClient().lastSmsTid);
        assertEquals("SUCCEEDED", state(f.jdbc(), """
                SELECT status FROM logistics_provider_job
                WHERE merchant_id=? AND waybill_id=? AND job_type='SMS_SIGNED'
                """, f.merchantId(), waybill));
    }

    @Test
    void smsRejectionMarksJobDeadWithoutRetry() {
        Fixture f = fixture(new Config(true, "PRIORITY", true, "TPL-V49-TEST"));
        OrderData order = paidPackedShippedOrder(f, "shunfeng", "SFV49SMS0004");
        long waybill = waybillId(f, order);
        f.valueAddedClient().smsMode = FakeKuaidi100ValueAddedClient.Mode.REJECT;
        f.worker().processDueJobs();
        assertEquals(1, f.valueAddedClient().smsCalls.get());
        assertEquals("DEAD", state(f.jdbc(), """
                SELECT status FROM logistics_provider_job
                WHERE merchant_id=? AND waybill_id=? AND job_type='SMS_SHIPPED'
                """, f.merchantId(), waybill));
        // The dead job is never retried.
        f.valueAddedClient().smsMode = FakeKuaidi100ValueAddedClient.Mode.SUCCESS;
        f.worker().processDueJobs();
        assertEquals(1, f.valueAddedClient().smsCalls.get());
    }

    // ---- Item 9: waybill attachments ----

    @Test
    void attachmentsRequireSignedTracks() {
        Fixture f = fixture();
        // Packed order: no tracks at all.
        OrderData packed = paidPackedOrder(f);
        f.client().setNextTrackingNo("SFV49ATT0001");
        Kuaidi100LabelService.LabelView packedWaybill = f.labels().createLabel(f.merchantId(), f.actor(),
                new Kuaidi100LabelService.CreateLabelCommand(
                        packed.orderNo(), "shunfeng", key("label"), new BigDecimal("1.000"), "测试服装", "V49"));
        BusinessException notSynced = assertThrows(BusinessException.class, () ->
                f.valueAdded().attachments(f.merchantId(), packedWaybill.id()));
        assertEquals("KUAIDI100_ATTACHMENTS_NOT_SIGNED", notSynced.getCode());
        assertEquals(0, f.valueAddedClient().backOrderCalls.get());

        // Shipped but not signed yet.
        OrderData order = paidPackedShippedOrder(f, "shunfeng", "SFV49ATT0002");
        long waybill = waybillId(f, order);
        setTracks(f, waybill, """
                [{"time":1765400000,"type":200001,"description":"快件运输中"}]
                """);
        BusinessException notSigned = assertThrows(BusinessException.class, () ->
                f.valueAdded().attachments(f.merchantId(), waybill));
        assertEquals("KUAIDI100_ATTACHMENTS_NOT_SIGNED", notSigned.getCode());

        // Signed: the provider is called and the file list is returned.
        setTracks(f, waybill, """
                [{"time":1765400000,"type":200001,"description":"快件运输中"},
                 {"time":1765480000,"type":300003,"description":"已签收"}]
                """);
        var result = f.valueAdded().attachments(f.merchantId(), waybill);
        assertFalse(result.preparing());
        assertEquals(1, result.files().size());
        assertEquals("https://file.kuaidi100.com/backOrder/TEST.jpg", result.files().get(0).fileUrl());
        assertEquals(1, f.valueAddedClient().backOrderCalls.get());
        assertEquals("shunfeng", f.valueAddedClient().lastBackOrderParams.get("kuaidicom"));
        assertEquals("SFV49ATT0002", f.valueAddedClient().lastBackOrderParams.get("kuaidinum"));
    }

    @Test
    void shunfengAttachmentsEmptyReturnsPreparingWithoutBlocking() {
        Fixture f = fixture();
        OrderData order = paidPackedShippedOrder(f, "shunfeng", "SFV49ATT0003");
        long waybill = waybillId(f, order);
        setTracks(f, waybill, """
                [{"time":1765400000,"type":200001,"description":"快件运输中"},
                 {"time":1765480000,"type":300003,"description":"已签收"}]
                """);
        // V6-17: SF subscribes on the first request; attachments appear on a
        // later request. The service must return "preparing" immediately
        // instead of sleeping 10s on the request thread and querying twice.
        f.valueAddedClient().backOrderEmpty = true;
        long started = System.nanoTime();
        var preparing = f.valueAdded().attachments(f.merchantId(), waybill);
        long elapsedMs = (System.nanoTime() - started) / 1_000_000;
        assertTrue(preparing.preparing());
        assertTrue(preparing.files().isEmpty());
        assertTrue(preparing.retryAfterSeconds() >= 1);
        assertEquals(1, f.valueAddedClient().backOrderCalls.get());
        assertTrue(elapsedMs < 5_000, "attachments blocked for " + elapsedMs + "ms");

        // A later bounded client retry sees the files once SF prepared them.
        f.valueAddedClient().backOrderEmpty = false;
        var ready = f.valueAdded().attachments(f.merchantId(), waybill);
        assertFalse(ready.preparing());
        assertEquals(1, ready.files().size());
        assertEquals(2, f.valueAddedClient().backOrderCalls.get());
    }

    // ---- Consumer: ETA + map nodes ride on the refresh response ----

    @Test
    void consumerRefreshCarriesEtaAndMapNodes() {
        Fixture f = fixture();
        Buyer buyer = buyer(f);
        OrderData shipped = paidPackedShippedOrder(f, buyer, "shunfeng", "SFV49CON0001");
        f.gateway().setTracksToReturn(List.of(new Track(1765400000L, 200001, "快件运输中")));
        var result = f.consumerLogistics().refresh(
                buyer.principal(),
                shipped.orderNo(), null, f.gateway(), f.merchantCode());
        assertEquals("SUCCESS", result.syncStatus());
        assertEquals(1, result.trackCount());
        assertNotNull(result.eta());
        assertEquals("2026-12-12 18:00:00", result.eta().arrivalTime());
        assertNotNull(result.mapNodes());
        assertEquals(2, result.mapNodes().size());
        assertEquals(1, f.valueAddedClient().etaCalls.get());
        assertEquals(1, f.valueAddedClient().mapTrackCalls.get());
    }
}
