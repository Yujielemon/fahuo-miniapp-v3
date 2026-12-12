package com.jiejie.fahuo.app.integration;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jiejie.fahuo.app.logistics.Kuaidi100CredentialCipher;
import com.jiejie.fahuo.app.logistics.Kuaidi100ElectronicWaybillClient;
import com.jiejie.fahuo.app.logistics.Kuaidi100LogisticsGateway;
import com.jiejie.fahuo.app.logistics.PackageKuaidi100SubscriptionWorker;
import com.jiejie.fahuo.app.service.AdminAftersaleService;
import com.jiejie.fahuo.app.service.AdminLogisticsService;
import com.jiejie.fahuo.app.service.AdminOrderService;
import com.jiejie.fahuo.app.service.ConsumerAddressService;
import com.jiejie.fahuo.app.service.ConsumerCartService;
import com.jiejie.fahuo.app.service.ConsumerOrderService;
import com.jiejie.fahuo.app.service.ConsumerPaymentService;
import com.jiejie.fahuo.app.service.Kuaidi100AccountService;
import com.jiejie.fahuo.app.service.PackageWaybillService;
import com.jiejie.fahuo.app.wechat.WechatLogisticsGateway;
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
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * V45-1-IT: exercise the real package-waybill services against the migrated MySQL schema.
 * All provider boundaries are faked; no live Kuaidi100 credentials, quota, or network calls.
 *
 * Docker is mandatory for this suite. A missing Docker daemon must fail the test rather
 * than silently report the package integration suite as skipped.
 */
@Testcontainers
class V45PackageWaybillServiceIntegrationTest {
    private static final String MERCHANT_CODE = "v45-it";
    private static final String CALLBACK_JSON = "{\"status\":\"200\",\"message\":\"打印成功\"}";

    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.4")
            .withDatabaseName("fahuo_v45_package_waybill_it")
            .withUsername("test")
            .withPassword("test")
            .withEnv("MYSQL_ROOT_HOST", "%");

    @RegisterExtension
    static final MysqlLockDiagnostics DIAGNOSTICS = new MysqlLockDiagnostics(MYSQL);

    private JdbcTemplate jdbc;
    private DataSourceTransactionManager transactionManager;
    private OperationLogService logs;
    private ConsumerOrderService consumerOrders;
    private ConsumerPrincipal consumerPrincipal;
    private long merchantId;
    private long actorId;
    private long warehouseA;
    private long warehouseB;
    private long fulfillmentA;
    private long fulfillmentB;
    private long packageA;
    private long packageB;
    private long orderId;
    private String orderNo;
    private String carrierB;
    private PackageWaybillService waybills;
    private AdminLogisticsService adminLogistics;
    private PackageKuaidi100SubscriptionWorker subscriptionWorker;
    private FakeLabelClient labelClient;
    private FakeLogisticsGateway logisticsGateway;

    @BeforeEach
    void setUp() {
        DriverManagerDataSource dataSource = new DriverManagerDataSource(
                MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
        jdbc = new JdbcTemplate(dataSource);
        Flyway.configure().dataSource(dataSource)
                .locations("classpath:db/migration")
                .cleanDisabled(false)
                .load().clean();
        Flyway.configure().dataSource(dataSource)
                .locations("classpath:db/migration")
                .load().migrate();

        transactionManager = new DataSourceTransactionManager(dataSource);
        logs = new OperationLogService(jdbc);
        seedPaidMultiWarehouseOrder();

        ObjectMapper json = new ObjectMapper();
        byte[] testKey = new byte[32];
        Kuaidi100CredentialCipher cipher = new Kuaidi100CredentialCipher(
                java.util.Base64.getEncoder().encodeToString(testKey));
        Kuaidi100AccountService accounts = new Kuaidi100AccountService(
                jdbc, transactionManager, logs, cipher, json);

        carrierB = jdbc.queryForObject("""
                SELECT carrier_code
                FROM logistics_carrier
                WHERE status=1 AND supports_label_template=1
                  AND carrier_code IN ('jd','ems','yuantong','shentong','yunda','zhongtong')
                ORDER BY FIELD(carrier_code,'jd','ems','yuantong','shentong','yunda','zhongtong')
                LIMIT 1
                """, String.class);

        assertNotNull(carrierB, "MySQL carrier dictionary must contain a second template-capable carrier");
        configureCarrier(accounts, warehouseA, "shunfeng", "V45-IT-SF", "IMAGE", null);
        configureCarrier(accounts, warehouseB, carrierB, "V45-IT-WH-B", "CLOUD", "V45-IT-SIID");

        AdminOrderService adminOrders = new AdminOrderService(
                jdbc, transactionManager, consumerOrders, logs);
        labelClient = new FakeLabelClient();
        logisticsGateway = new FakeLogisticsGateway();
        waybills = new PackageWaybillService(
                jdbc, transactionManager, adminOrders, accounts, labelClient, logisticsGateway,
                cipher, logs, json,
                "https://api.kuaidi100.com/v45-it/callback", "v45-it-callback-salt", MERCHANT_CODE);
        adminLogistics = new AdminLogisticsService(jdbc, transactionManager, adminOrders, logs, null);
        subscriptionWorker = new PackageKuaidi100SubscriptionWorker(
                jdbc, transactionManager, logisticsGateway, logs, true);
    }

    private void seedPaidMultiWarehouseOrder() {
        jdbc.update("""
                INSERT INTO sys_merchant(merchant_code,merchant_name,status)
                VALUES(?, 'V45-1-IT MySQL 测试商家', 1)
                """, MERCHANT_CODE);
        merchantId = jdbc.queryForObject(
                "SELECT id FROM sys_merchant WHERE merchant_code=?", Long.class, MERCHANT_CODE);

        jdbc.update("""
                INSERT INTO sys_staff
                    (merchant_id,username,password_hash,display_name,status,failed_login_count,password_changed_at)
                VALUES(?, 'v45-it-admin', 'test-only-hash', 'V45-1-IT 测试管理员', 1, 0, NOW(3))
                """, merchantId);
        actorId = jdbc.queryForObject(
                "SELECT id FROM sys_staff WHERE merchant_id=? AND username='v45-it-admin'",
                Long.class, merchantId);

        jdbc.update("""
                INSERT INTO customer(merchant_id,customer_no,wx_openid,display_name,status)
                VALUES(?, 'V45IT-CUSTOMER', 'v45-it-openid', 'V45-1-IT 测试客户', 1)
                """, merchantId);
        long customerId = jdbc.queryForObject(
                "SELECT id FROM customer WHERE merchant_id=? AND wx_openid='v45-it-openid'",
                Long.class, merchantId);
        ConsumerPrincipal principal = new ConsumerPrincipal(customerId, merchantId, "V45-1-IT 测试客户");
        consumerPrincipal = principal;

        jdbc.update("""
                INSERT INTO product(merchant_id,style_code,product_name,status,deleted,base_price)
                VALUES(?, 'V45IT-STYLE', 'V45-1-IT 测试商品', 1, 0, 50.00)
                """, merchantId);
        long productId = jdbc.queryForObject(
                "SELECT id FROM product WHERE merchant_id=? AND style_code='V45IT-STYLE'",
                Long.class, merchantId);
        jdbc.update("""
                INSERT INTO product_sku(merchant_id,product_id,sku_code,color_name,size_name,status)
                VALUES(?, ?, 'V45IT-SKU', '蓝色', 'XL', 1)
                """, merchantId, productId);
        long skuId = jdbc.queryForObject(
                "SELECT id FROM product_sku WHERE merchant_id=? AND sku_code='V45IT-SKU'",
                Long.class, merchantId);

        jdbc.update("""
                INSERT INTO warehouse
                    (merchant_id,warehouse_code,warehouse_name,status,is_default,sort_order)
                VALUES(?, 'V45IT-WH-A', 'V45-1-IT 测试仓 A', 1, 1, 0),
                      (?, 'V45IT-WH-B', 'V45-1-IT 测试仓 B', 1, 0, 1)
                """, merchantId, merchantId);
        warehouseA = jdbc.queryForObject(
                "SELECT id FROM warehouse WHERE merchant_id=? AND warehouse_code='V45IT-WH-A'",
                Long.class, merchantId);
        warehouseB = jdbc.queryForObject(
                "SELECT id FROM warehouse WHERE merchant_id=? AND warehouse_code='V45IT-WH-B'",
                Long.class, merchantId);
        jdbc.update("""
                INSERT INTO inventory(merchant_id,warehouse_id,sku_id,on_hand_qty,reserved_qty)
                VALUES(?,?,?,10,0),(?,?,?,1,0)
                """, merchantId, warehouseA, skuId, merchantId, warehouseB, skuId);
        jdbc.update("""
                INSERT INTO merchant_shipping_config(merchant_id,flat_shipping_fee,status)
                VALUES(?, 0.00, 1)
                """, merchantId);

        ConsumerAddressService addresses = new ConsumerAddressService(jdbc, MERCHANT_CODE);
        ConsumerPriceQuoteService quotes = new ConsumerPriceQuoteService(
                jdbc, new SchemeEPricingService(jdbc), MERCHANT_CODE);
        ConsumerCartService carts = new ConsumerCartService(jdbc, quotes, MERCHANT_CODE);
        consumerOrders = new ConsumerOrderService(
                jdbc, quotes, addresses, MERCHANT_CODE);
        TransactionTemplate transaction = new TransactionTemplate(transactionManager);
        var address = transaction.execute(status -> addresses.create(principal,
                new ConsumerAddressService.AddressCommand(
                        "张三", "13800138000", "浙江省", "杭州市", "余杭区",
                        "文一西路100号", null, true)));
        transaction.executeWithoutResult(status -> carts.addItem(principal, skuId, 11, null));
        ReflectionTestUtils.setField(consumerOrders, "multiWarehouseCheckoutEnabled", true);

        var confirmation = consumerOrders.getConfirmation(principal, address.id());
        assertTrue(confirmation.canCreateOrder(), "10+1 库存应允许创建 MULTI 订单");
        var order = transaction.execute(status -> consumerOrders.createOrder(
                principal, address.id(), "v45-it-order-request-0001", "",
                confirmation.confirmationFingerprint()));
        orderId = order.orderId();
        orderNo = order.orderNo();

        String tradeNo = "V45IT000000000000000000000000001"; // 32 chars: refund entry requires it
        jdbc.update("""
                INSERT INTO payment_transaction
                    (merchant_id,order_id,customer_id,payment_channel,attempt_no,out_trade_no,amount,currency,status)
                VALUES(?,?,?,'WECHAT',1,?,?,'CNY','PREPAY')
                """, merchantId, orderId, customerId, tradeNo, order.payableAmount());

        WechatPayGateway fakeWechat = new WechatPayGateway() {
            @Override public boolean isEnabled() { return true; }
            @Override public String appId() { return "wx-v45-it"; }
            @Override public String merchantId() { return "1900000001"; }
            @Override public PaymentInvocation createPrepay(
                    String outTradeNo, int totalFen, String openid, String description, String timeExpire) {
                throw new UnsupportedOperationException("V45-1-IT must not call WeChat");
            }
            @Override public Transaction query(String outTradeNo) {
                throw new UnsupportedOperationException("V45-1-IT must not query WeChat");
            }
            @Override public void close(String outTradeNo) {
                throw new UnsupportedOperationException("V45-1-IT must not close WeChat orders");
            }
            @Override public Transaction parseNotification(
                    String serialNumber, String nonce, String signature, String timestamp,
                    String signatureType, String rawBody) {
                throw new UnsupportedOperationException("V45-1-IT supplies a verified notification fixture");
            }
        };
        ConsumerPaymentService payments = new ConsumerPaymentService(
                jdbc, fakeWechat, consumerOrders, new ObjectMapper(), transactionManager, MERCHANT_CODE);
        Transaction settled = new Transaction();
        settled.setAppid("wx-v45-it");
        settled.setMchid("1900000001");
        settled.setOutTradeNo(tradeNo);
        settled.setTransactionId("4200000000000000000000000000000099");
        settled.setTradeState(Transaction.TradeStateEnum.SUCCESS);
        settled.setTradeType(Transaction.TradeTypeEnum.JSAPI);
        TransactionAmount amount = new TransactionAmount();
        amount.setCurrency("CNY");
        amount.setTotal(order.payableAmount().movePointRight(2).intValueExact());
        settled.setAmount(amount);
        TransactionPayer payer = new TransactionPayer();
        payer.setOpenid("v45-it-openid");
        settled.setPayer(payer);
        settled.setSuccessTime(OffsetDateTime.now(ZoneOffset.ofHours(8)).toString());
        payments.handleVerifiedNotification(settled);

        long orderItemId = jdbc.queryForObject("""
                SELECT id FROM sales_order_item
                WHERE merchant_id=? AND order_id=? ORDER BY id LIMIT 1
                """, Long.class, merchantId, orderId);
        fulfillmentA = jdbc.queryForObject("""
                SELECT id FROM order_fulfillment
                WHERE merchant_id=? AND order_id=? AND warehouse_id=?
                """, Long.class, merchantId, orderId, warehouseA);
        fulfillmentB = jdbc.queryForObject("""
                SELECT id FROM order_fulfillment
                WHERE merchant_id=? AND order_id=? AND warehouse_id=?
                """, Long.class, merchantId, orderId, warehouseB);
        long quantityA = deductedQuantity(orderItemId, warehouseA);
        long quantityB = deductedQuantity(orderItemId, warehouseB);
        assertEquals(10L, quantityA);
        assertEquals(1L, quantityB);

        packageA = createPackedPackage(
                fulfillmentA, warehouseA, orderItemId, quantityA, "V45IT-PACKAGE-A", "v45-it-package-a");
        packageB = createPackedPackage(
                fulfillmentB, warehouseB, orderItemId, quantityB, "V45IT-PACKAGE-B", "v45-it-package-b");
    }

    private long deductedQuantity(long orderItemId, long warehouseId) {
        Long quantity = jdbc.queryForObject("""
                SELECT COALESCE(SUM(quantity),0)
                FROM sales_order_item_reservation
                WHERE merchant_id=? AND order_id=? AND order_item_id=?
                  AND warehouse_id=? AND status='DEDUCTED'
                """, Long.class, merchantId, orderId, orderItemId, warehouseId);
        return quantity == null ? 0L : quantity;
    }

    private long createPackedPackage(long fulfillmentId, long warehouseId, long orderItemId,
                                     long quantity, String packageNo, String requestKey) {
        jdbc.update("""
                UPDATE order_fulfillment SET status='PACKED'
                WHERE merchant_id=? AND id=? AND order_id=?
                """, merchantId, fulfillmentId, orderId);
        jdbc.update("""
                INSERT INTO logistics_package
                    (merchant_id,fulfillment_id,order_id,warehouse_id,package_no,request_key,selection_mode,status)
                VALUES(?,?,?,?,?,?,?,'PACKED')
                """, merchantId, fulfillmentId, orderId, warehouseId, packageNo, requestKey, "AUTO");
        long packageId = jdbc.queryForObject(
                "SELECT id FROM logistics_package WHERE merchant_id=? AND package_no=?",
                Long.class, merchantId, packageNo);
        jdbc.update("""
                INSERT INTO logistics_package_item
                    (merchant_id,fulfillment_id,package_id,order_item_id,quantity)
                VALUES(?,?,?,?,?)
                """, merchantId, fulfillmentId, packageId, orderItemId, quantity);
        return packageId;
    }

    private void configureCarrier(Kuaidi100AccountService accounts, long warehouseId,
                                  String carrierCode, String accountName, String printType, String siid) {
        var account = accounts.saveAccount(merchantId, actorId,
                new Kuaidi100AccountService.AccountCommand(
                        null, warehouseId, carrierCode, accountName, true,
                        new Kuaidi100AccountService.CredentialsCommand(
                                "v45-it-partner-id", "v45-it-partner-key", "v45-it-partner-secret",
                                "v45-it-partner-name", "taobao", "taobao", "v45-it-code", "v45-it-checkman")));
        accounts.saveSender(merchantId, actorId,
                new Kuaidi100AccountService.SenderCommand(
                        warehouseId, "V45-1-IT 测试寄件人", "13800138000", "V45-1-IT",
                        "浙江省", "杭州市", "余杭区", "V45-1-IT 测试仓库地址"));
        accounts.savePolicies(merchantId, actorId, warehouseId, List.of(
                new Kuaidi100AccountService.PolicyCommand(
                        account.id(), carrierCode, 1, true, true, "SHIPPER", null, printType,
                        "V45-IT-TEMPLATE-" + carrierCode, null, null, siid, "服装",
                        new BigDecimal("0.500"))));
    }

    private PackageWaybillService.WaybillView createLabel(
            long fulfillmentId, long packageId, String carrierCode, String requestKey) {
        return waybills.createLabel(merchantId, actorId, fulfillmentId, packageId,
                new PackageWaybillService.CreateCommand(
                        carrierCode, requestKey, new BigDecimal("0.500"), "服装", "V45-1-IT MySQL 集成测试"));
    }

    private String packageStatus(long packageId) {
        return jdbc.queryForObject("""
                SELECT status FROM logistics_package WHERE merchant_id=? AND id=?
                """, String.class, merchantId, packageId);
    }

    private long providerJobCount(long waybillId) {
        Long count = jdbc.queryForObject("""
                SELECT COUNT(*) FROM logistics_package_provider_job
                WHERE merchant_id=? AND package_waybill_id=? AND job_type='TRACK_SUBSCRIBE'
                """, Long.class, merchantId, waybillId);
        return count == null ? 0L : count;
    }

    @Test
    void packageLabelLifecycleCallbacksMultiWarehouseTrackingAndSubscriptionRetryUseMysql() throws Exception {
        var first = createLabel(fulfillmentA, packageA, "shunfeng", "V45IT-LABEL-A-REQUEST-0001");
        assertEquals("SUCCESS", first.requestStatus());
        assertEquals("PENDING", first.printStatus());
        assertEquals(1, labelClient.orderCalls.get());

        var idempotent = createLabel(fulfillmentA, packageA, "shunfeng", "V45IT-LABEL-A-REQUEST-0001");
        assertEquals(first.waybillId(), idempotent.waybillId());
        assertEquals(1, labelClient.orderCalls.get(), "重复申请必须复用原包裹运单");

        String expectedProviderOrderNo = jdbc.queryForObject("""
                SELECT kd_com_order_num FROM logistics_package_waybill
                WHERE merchant_id=? AND id=?
                """, String.class, merchantId, first.waybillId());
        labelClient.failNextCancel = true;
        BusinessException unknownCancel = assertThrows(BusinessException.class,
                () -> waybills.cancel(merchantId, actorId, fulfillmentA, packageA,
                        first.waybillId(), "V45-1-IT 取消未知结果测试"));
        assertEquals("PACKAGE_LABEL_CANCEL_UNKNOWN", unknownCancel.getCode());
        assertEquals("UNKNOWN", waybills.get(
                merchantId, fulfillmentA, packageA, first.waybillId()).cancelStatus());
        assertThrows(BusinessException.class,
                () -> waybills.confirmShipped(merchantId, actorId, fulfillmentA, packageA));

        var reconciled = waybills.reconcileCancel(
                merchantId, actorId, fulfillmentA, packageA, first.waybillId(),
                "CONFIRMED_ACTIVE", "K100-V45IT-VERIFY-0001", "快递100后台核实该运单仍然有效");
        assertEquals("FAILED", reconciled.cancelStatus());
        var cancelled = waybills.cancel(
                merchantId, actorId, fulfillmentA, packageA, first.waybillId(), "核实后重新取消");
        assertEquals("VOID", cancelled.status());
        assertEquals("CANCELLED", cancelled.requestStatus());
        assertEquals(expectedProviderOrderNo, labelClient.lastCancelOrderId,
                "取消请求必须使用原面单返回的网点订单号");

        var replacement = createLabel(
                fulfillmentA, packageA, "shunfeng", "V45IT-LABEL-A-REQUEST-0002");
        assertNotEquals(first.waybillId(), replacement.waybillId());
        waybills.confirmPrint(merchantId, actorId, fulfillmentA, packageA, replacement.waybillId(), false);
        assertEquals("SUCCESS", waybills.get(
                merchantId, fulfillmentA, packageA, replacement.waybillId()).printStatus());

        var cloud = createLabel(
                fulfillmentB, packageB, carrierB, "V45IT-LABEL-B-REQUEST-0001");
        assertEquals("PENDING", cloud.printStatus());
        assertTrue(waybills.applyLabelCallback(cloud.providerTaskId(), CALLBACK_JSON, "print", null));
        assertTrue(waybills.applyLabelCallback(cloud.providerTaskId(), CALLBACK_JSON, "print", null),
                "重复打印回调必须幂等");
        assertEquals("SUCCESS", waybills.get(
                merchantId, fulfillmentB, packageB, cloud.waybillId()).printStatus());
        assertEquals(1, jdbc.queryForObject("""
                SELECT COUNT(*) FROM logistics_callback_event
                WHERE merchant_id=? AND event_type='LABEL_PRINT' AND provider_task_id=?
                  AND event_status='MATCHED'
                """, Integer.class, merchantId, cloud.providerTaskId()));

        waybills.confirmShipped(merchantId, actorId, fulfillmentA, packageA);
        assertEquals("SHIPPED", packageStatus(packageA));
        assertEquals("PACKED", packageStatus(packageB),
                "仓库 A 的包裹发货不得改变仓库 B 的包裹状态");
        // No refund/cancellation here: package B is still PACKED, so the
        // order stays PAID/PARTIALLY_SHIPPED until B ships (the V45-3
        // recompute to SHIPPED only applies after the unshipped part is
        // refunded and cancelled).
        assertEquals("PAID", jdbc.queryForObject(
                "SELECT order_status FROM sales_order WHERE merchant_id=? AND id=?",
                String.class, merchantId, orderId));
        assertEquals("PARTIALLY_SHIPPED", jdbc.queryForObject(
                "SELECT fulfillment_status FROM sales_order WHERE merchant_id=? AND id=?",
                String.class, merchantId, orderId),
                "部分包裹发货后订单履约状态必须为 PARTIALLY_SHIPPED");
        assertEquals(1L, providerJobCount(replacement.waybillId()));
        assertEquals(0L, providerJobCount(cloud.waybillId()));

        waybills.confirmShipped(merchantId, actorId, fulfillmentB, packageB);
        assertEquals("SHIPPED", packageStatus(packageB));
        assertEquals("SHIPPED", jdbc.queryForObject(
                "SELECT order_status FROM sales_order WHERE merchant_id=? AND id=?",
                String.class, merchantId, orderId));
        assertEquals("SHIPPED", jdbc.queryForObject(
                "SELECT fulfillment_status FROM sales_order WHERE merchant_id=? AND id=?",
                String.class, merchantId, orderId));
        assertEquals(1L, providerJobCount(cloud.waybillId()));

        logisticsGateway.failSubscriptions.set(1);
        subscriptionWorker.processDueJobs();
        assertEquals(1, jdbc.queryForObject("""
                SELECT COUNT(*) FROM logistics_package_provider_job
                WHERE merchant_id=? AND job_type='TRACK_SUBSCRIBE' AND status='RETRY'
                """, Integer.class, merchantId));
        assertEquals(1, jdbc.queryForObject("""
                SELECT COUNT(*) FROM logistics_package_provider_job
                WHERE merchant_id=? AND job_type='TRACK_SUBSCRIBE' AND status='SUCCEEDED'
                """, Integer.class, merchantId));
        jdbc.update("""
                UPDATE logistics_package_provider_job
                SET next_attempt_at=DATE_SUB(NOW(3),INTERVAL 1 SECOND)
                WHERE merchant_id=? AND job_type='TRACK_SUBSCRIBE' AND status='RETRY'
                """, merchantId);
        subscriptionWorker.processDueJobs();
        assertEquals(2, jdbc.queryForObject("""
                SELECT COUNT(*) FROM logistics_package_provider_job
                WHERE merchant_id=? AND job_type='TRACK_SUBSCRIBE' AND status='SUCCEEDED'
                """, Integer.class, merchantId));

        var trackingPayload = new Kuaidi100LogisticsGateway.CallbackPayload(
                carrierB, cloud.trackingNo(),
                List.of(new WechatLogisticsGateway.Track(Instant.now().getEpochSecond(), 1, "V45-1-IT 包裹已揽收")));
        assertTrue(adminLogistics.applyKuaidi100Callback(MERCHANT_CODE, trackingPayload));
        assertTrue(adminLogistics.applyKuaidi100Callback(MERCHANT_CODE, trackingPayload),
                "重复物流轨迹回调必须幂等");
        assertEquals(1, jdbc.queryForObject("""
                SELECT COUNT(*) FROM logistics_callback_event
                WHERE merchant_id=? AND event_type='TRACK' AND tracking_no=? AND event_status='MATCHED'
                """, Integer.class, merchantId, cloud.trackingNo()));
        String callbackTrack = jdbc.queryForObject("""
                SELECT CAST(track_json AS CHAR) FROM logistics_package_waybill
                WHERE merchant_id=? AND id=?
                """, String.class, merchantId, cloud.waybillId());
        assertTrue(callbackTrack.contains("V45-1-IT 包裹已揽收"));

        var manualTrack = waybills.syncTrack(
                merchantId, actorId, fulfillmentA, packageA, replacement.waybillId());
        assertEquals("SUCCESS", manualTrack.syncStatus());
        assertTrue(manualTrack.trackJson().contains("Fake Kuaidi100 track"));
        BusinessException throttled = assertThrows(BusinessException.class,
                () -> waybills.syncTrack(
                        merchantId, actorId, fulfillmentA, packageA, replacement.waybillId()));
        assertEquals("PACKAGE_TRACK_QUERY_LIMIT", throttled.getCode());
        assertEquals(1, logisticsGateway.queryCalls.get());

        // Warehouse A signed callback is "lost": manual sync must advance the
        // same aggregation. Order stays SHIPPED until warehouse B also signs.
        logisticsGateway.signedTracks=true;
        jdbc.update("""
                UPDATE logistics_package_waybill
                SET sync_at=DATE_SUB(NOW(3),INTERVAL 61 SECOND)
                WHERE merchant_id=? AND id=?
                """,merchantId,replacement.waybillId());
        var manualSigned=waybills.syncTrack(
                merchantId,actorId,fulfillmentA,packageA,replacement.waybillId());
        assertEquals("SUCCESS",manualSigned.syncStatus());
        assertEquals("SIGNED",packageStatus(packageA));
        assertEquals("SIGNED",jdbc.queryForObject(
                "SELECT status FROM order_fulfillment WHERE merchant_id=? AND id=?",
                String.class,merchantId,fulfillmentA));
        assertEquals("SHIPPED",jdbc.queryForObject(
                "SELECT order_status FROM sales_order WHERE merchant_id=? AND id=?",
                String.class,merchantId,orderId),
                "另一仓包裹尚未签收时订单不得提前完成");

        // Aggregation failure must not half-advance: with the order row in an
        // inconsistent fulfillment state, the signed callback is rejected
        // (503 -> provider redelivers), package/task stay SHIPPED, and the
        // event stays UNMATCHED so the same payload can be reprocessed.
        var signedWarehouseB=new Kuaidi100LogisticsGateway.CallbackPayload(
                carrierB,cloud.trackingNo(),
                List.of(new WechatLogisticsGateway.Track(Instant.now().getEpochSecond()+2,300003,"V50-P0-2 仓库 B 包裹已签收")));
        jdbc.update("UPDATE sales_order SET fulfillment_status='PACKED' WHERE merchant_id=? AND id=?",
                merchantId,orderId);
        assertFalse(adminLogistics.applyKuaidi100Callback(MERCHANT_CODE,signedWarehouseB),
                "聚合失败回调不得 ack，必须让承运商重投");
        assertEquals("SHIPPED",packageStatus(packageB),
                "聚合失败不得留下包裹已签收的半截状态");
        assertEquals("SHIPPED",jdbc.queryForObject(
                "SELECT status FROM order_fulfillment WHERE merchant_id=? AND id=?",
                String.class,merchantId,fulfillmentB));
        assertEquals(1,jdbc.queryForObject("""
                SELECT COUNT(*) FROM logistics_callback_event
                WHERE merchant_id=? AND event_type='TRACK' AND tracking_no=? AND event_status='UNMATCHED'
                """,Integer.class,merchantId,cloud.trackingNo()));

        // Repair the order state and redeliver the identical payload.
        jdbc.update("UPDATE sales_order SET fulfillment_status='SHIPPED' WHERE merchant_id=? AND id=?",
                merchantId,orderId);
        assertTrue(adminLogistics.applyKuaidi100Callback(MERCHANT_CODE,signedWarehouseB));
        assertEquals("SIGNED",packageStatus(packageB));
        assertEquals("SIGNED",jdbc.queryForObject(
                "SELECT status FROM order_fulfillment WHERE merchant_id=? AND id=?",
                String.class,merchantId,fulfillmentB));
        assertEquals("COMPLETED",jdbc.queryForObject(
                "SELECT order_status FROM sales_order WHERE merchant_id=? AND id=?",
                String.class,merchantId,orderId));
        assertEquals("SIGNED",jdbc.queryForObject(
                "SELECT fulfillment_status FROM sales_order WHERE merchant_id=? AND id=?",
                String.class,merchantId,orderId));
        var consumerOrderView=consumerOrders.getOrder(consumerPrincipal,orderNo);
        assertEquals(2,consumerOrderView.packageShipments().size());
        assertTrue(consumerOrderView.packageShipments().stream().allMatch(p->"SIGNED".equals(p.status())));

        // V51 return P0-1/P0-2: signed/completed MULTI order can return
        // within the 7-day window; stock restocks per original warehouse.
        var aftersale=new AdminAftersaleService(jdbc,transactionManager);
        jdbc.update("UPDATE sales_order SET completed_at=DATE_SUB(NOW(3),INTERVAL 8 DAY) WHERE merchant_id=? AND id=?",
                merchantId,orderId);
        BusinessException expired=assertThrows(BusinessException.class,
                ()->aftersale.submit(consumerPrincipal,orderNo,"签收超期退货"));
        assertEquals("AFTERSALE_RETURN_WINDOW_EXPIRED",expired.getCode());
        jdbc.update("UPDATE sales_order SET completed_at=NOW(3) WHERE merchant_id=? AND id=?",
                merchantId,orderId);
        var submitted=aftersale.submit(consumerPrincipal,orderNo,"签收后七天内退货");
        assertEquals("RETURN_REFUND",submitted.type());
        long inspector=insertStaff("v51-return-inspector");
        long finance=insertStaff("v51-return-finance");
        long reviewer2=insertStaff("v51-return-restock-reviewer");
        aftersale.review(merchantId,submitted.id(),actorId,true,"同意退货","请寄回原仓并登记单号");
        aftersale.sendReturn(consumerPrincipal,orderNo,submitted.id(),"shunfeng","SF-V51-RETURN-0001");
        aftersale.inspect(merchantId,submitted.id(),inspector,"SELLABLE",true,"整单实物已收到且可售");
        var approvedCase=aftersale.approve(merchantId,submitted.id(),finance,"资金审批通过");
        assertNotNull(approvedCase.refundNo());
        jdbc.update("UPDATE payment_refund SET status='SUCCESS' WHERE merchant_id=? AND out_refund_no=?",
                merchantId,approvedCase.refundNo());
        long skuId=jdbc.queryForObject("SELECT id FROM product_sku WHERE merchant_id=? AND sku_code='V45IT-SKU'",
                Long.class,merchantId);
        var restocks=new com.jiejie.fahuo.app.service.AdminRefundRestockService(jdbc,transactionManager,
                new com.jiejie.fahuo.app.service.AdminWarehouseService(jdbc,transactionManager,logs),logs);
        var pendingRestock=restocks.submit(merchantId,actorId,
                new com.jiejie.fahuo.app.service.AdminRefundRestockService.Command(
                        orderNo,"v51-return-restock-0001","两仓退货实物均已核实可售",true));
        var approvedRestock=restocks.review(merchantId,pendingRestock.id(),reviewer2,true,true,"逐仓复核通过");
        assertEquals("APPROVED",approvedRestock.status());
        assertEquals(10L,jdbc.queryForObject(
                "SELECT on_hand_qty FROM inventory WHERE merchant_id=? AND warehouse_id=? AND sku_id=?",
                Long.class,merchantId,warehouseA,skuId));
        assertEquals(1L,jdbc.queryForObject(
                "SELECT on_hand_qty FROM inventory WHERE merchant_id=? AND warehouse_id=? AND sku_id=?",
                Long.class,merchantId,warehouseB,skuId));
        assertEquals("REFUNDED",jdbc.queryForObject(
                "SELECT order_status FROM sales_order WHERE merchant_id=? AND id=?",
                String.class,merchantId,orderId));
        // Replay must not restock twice.
        restocks.review(merchantId,pendingRestock.id(),reviewer2,true,true,"逐仓复核通过");
        assertEquals(10L,jdbc.queryForObject(
                "SELECT on_hand_qty FROM inventory WHERE merchant_id=? AND warehouse_id=? AND sku_id=?",
                Long.class,merchantId,warehouseA,skuId));

        DIAGNOSTICS.verifyNoUnexpectedDeadlocks();
    }

    @Test
    void concurrentDuplicateShipmentHasExactlyOneWinnerAndOneOutboxJob() throws Exception {
        var label = createLabel(fulfillmentA, packageA, "shunfeng", "V45IT-RACE-SHIP-REQUEST-0001");
        waybills.confirmPrint(merchantId, actorId, fulfillmentA, packageA, label.waybillId(), false);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Future<String> first = pool.submit(() -> shipRaceCall(ready, start));
            Future<String> second = pool.submit(() -> shipRaceCall(ready, start));
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();
            List<String> results = List.of(
                    first.get(20, TimeUnit.SECONDS), second.get(20, TimeUnit.SECONDS));
            // confirmShipped is idempotent: the loser returns the same ACTIVE
            // waybill; exactly one transition/outbox side effect may exist.
            assertEquals(2L, results.stream().filter(r -> r.startsWith("SHIPPED:")).count());
            assertEquals(results.get(0), results.get(1),
                    "并发重复发货必须返回同一有效运单");
        } finally {
            start.countDown();
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));
        }
        assertEquals("SHIPPED", packageStatus(packageA));
        assertEquals(1L, providerJobCount(label.waybillId()));
        DIAGNOSTICS.verifyNoUnexpectedDeadlocks();
    }

    private String shipRaceCall(CountDownLatch ready, CountDownLatch start) throws Exception {
        ready.countDown();
        if (!start.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("ship race start timeout");
        try {
            var view = waybills.confirmShipped(merchantId, actorId, fulfillmentA, packageA);
            return "SHIPPED:" + view.waybillId();
        } catch (BusinessException blocked) {
            return "BLOCKED:" + blocked.getCode();
        }
    }

    @Test
    void cancelVersusShipKeepsPackageBlockedWhileProviderCancellationIsPending() throws Exception {
        var label = createLabel(fulfillmentA, packageA, "shunfeng", "V45IT-RACE-CANCEL-REQUEST-0001");
        waybills.confirmPrint(merchantId, actorId, fulfillmentA, packageA, label.waybillId(), false);
        labelClient.blockNextCancel();

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<PackageWaybillService.WaybillView> cancellation = pool.submit(
                    () -> waybills.cancel(merchantId, actorId, fulfillmentA, packageA,
                            label.waybillId(), "V45-1-IT 并发取消发货测试"));
            assertTrue(labelClient.cancelEntered.await(10, TimeUnit.SECONDS),
                    "取消请求应先提交本地 PENDING，再调用 Fake Provider");
            BusinessException blockedShip = assertThrows(BusinessException.class,
                    () -> waybills.confirmShipped(merchantId, actorId, fulfillmentA, packageA));
            assertEquals("PACKAGE_SHIP_WAYBILL_NOT_READY", blockedShip.getCode());
            labelClient.releaseCancel.countDown();
            var cancelled = cancellation.get(20, TimeUnit.SECONDS);
            assertEquals("VOID", cancelled.status());
        } finally {
            if (labelClient.releaseCancel != null) labelClient.releaseCancel.countDown();
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));
        }
        assertEquals("PACKED", packageStatus(packageA));
        assertEquals(0L, providerJobCount(label.waybillId()));
        DIAGNOSTICS.verifyNoUnexpectedDeadlocks();
    }

    @Test
    void printCallbackVersusShipmentNeverShipsBeforePrintIsConfirmed() throws Exception {
        var label = createLabel(fulfillmentB, packageB, carrierB, "V45IT-RACE-PRINT-REQUEST-0001");
        assertEquals("PENDING", label.printStatus());
        BusinessException printNotReady = assertThrows(BusinessException.class,
                () -> waybills.confirmShipped(merchantId, actorId, fulfillmentB, packageB));
        assertEquals("PACKAGE_SHIP_PRINT_NOT_READY", printNotReady.getCode(),
                "打印未确认时必须拒绝发货");
        assertEquals("PACKED", packageStatus(packageB));
        assertEquals(0L, providerJobCount(label.waybillId()));
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<Boolean> callback = pool.submit(() -> {
                ready.countDown();
                if (!start.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("callback race start timeout");
                return waybills.applyLabelCallback(label.providerTaskId(), CALLBACK_JSON, "print", null);
            });
            Future<String> shipment = pool.submit(() -> {
                ready.countDown();
                if (!start.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("ship race start timeout");
                try {
                    waybills.confirmShipped(merchantId, actorId, fulfillmentB, packageB);
                    return "SHIPPED";
                } catch (BusinessException blocked) {
                    return blocked.getCode();
                }
            });
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();
            assertTrue(callback.get(20, TimeUnit.SECONDS));
            String shipmentResult = shipment.get(20, TimeUnit.SECONDS);
            if ("SHIPPED".equals(shipmentResult)) {
                assertEquals("SHIPPED", packageStatus(packageB),
                        "并发发货成功只能发生在打印回调确认之后");
            } else {
                assertEquals("PACKAGE_SHIP_PRINT_NOT_READY", shipmentResult,
                        "打印未确认时并发发货必须以打印未就绪拒绝");
                assertEquals("PACKED", packageStatus(packageB));
            }
        } finally {
            start.countDown();
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));
        }

        assertEquals("SUCCESS", waybills.get(
                merchantId, fulfillmentB, packageB, label.waybillId()).printStatus());
        if ("PACKED".equals(packageStatus(packageB))) {
            waybills.confirmShipped(merchantId, actorId, fulfillmentB, packageB);
        }
        assertEquals("SHIPPED", packageStatus(packageB));
        assertEquals(1L, providerJobCount(label.waybillId()));
        DIAGNOSTICS.verifyNoUnexpectedDeadlocks();
    }

    @Test
    void partiallyShippedMultiOrderBlocksWholeOrderRefundCreation() throws Exception {
        var label=createLabel(fulfillmentA,packageA,"shunfeng","V50P02-PARTIAL-REFUND-LABEL-0001");
        waybills.confirmPrint(merchantId,actorId,fulfillmentA,packageA,label.waybillId(),false);
        waybills.confirmShipped(merchantId,actorId,fulfillmentA,packageA);
        String tradeNo=jdbc.queryForObject("""
                SELECT out_trade_no FROM payment_transaction WHERE merchant_id=? AND order_id=?
                """,String.class,merchantId,orderId);
        BigDecimal payable=jdbc.queryForObject(
                "SELECT payable_amount FROM sales_order WHERE merchant_id=? AND id=?",
                BigDecimal.class,merchantId,orderId);
        var noNetworkRefundGateway=new com.jiejie.fahuo.app.wechat.WechatRefundGateway() {
            @Override public boolean refundCreationEnabled(){return true;}
            @Override public boolean isEnabled(){return true;}
            @Override public com.jiejie.fahuo.app.wechat.WechatRefundGateway.RefundResult createRefund(
                    String transactionId,String outRefundNo,long refundFen,long totalFen,String reason){
                throw new AssertionError("Partial-shipment refund must be rejected before provider call");
            }
            @Override public com.jiejie.fahuo.app.wechat.WechatRefundGateway.RefundResult queryRefund(String outRefundNo){
                throw new AssertionError("Unexpected refund query");
            }
            @Override public String parseRefundNotification(String serial,String nonce,String signature,String timestamp,String signType,String body){
                throw new AssertionError("Unexpected refund notification");
            }
        };
        var refunds=new com.jiejie.fahuo.app.service.AdminRefundService(jdbc,noNetworkRefundGateway,transactionManager);
        BusinessException blocked=assertThrows(BusinessException.class,()->refunds.create(
                merchantId,actorId,tradeNo,payable,"V50-P0-2 部分发货整单退款拦截","V50P02-PARTIAL-REFUND-0001"));
        assertEquals("REFUND_PARTIAL_SHIPMENT",blocked.getCode());
        assertEquals(0,jdbc.queryForObject(
                "SELECT COUNT(*) FROM payment_refund WHERE merchant_id=? AND payment_id=(SELECT id FROM payment_transaction WHERE out_trade_no=?)",
                Integer.class,merchantId,tradeNo));
        DIAGNOSTICS.verifyNoUnexpectedDeadlocks();
    }

    @Test
    void unshippedMultiWarehouseRestockRequiresPackageWaybillsVoidedAndRestoresStock() throws Exception {
        var label=createLabel(fulfillmentA,packageA,"shunfeng","V50P02-RESTOCK-LABEL-0001");
        // Direct refund must not jump ahead of unresolved labels / ACTIVE
        // waybills: refunding first deadlocks restock vs label reconcile.
        String tradeNo=jdbc.queryForObject("""
                SELECT out_trade_no FROM payment_transaction WHERE merchant_id=? AND order_id=?
                """,String.class,merchantId,orderId);
        BigDecimal payableForRefund=jdbc.queryForObject(
                "SELECT payable_amount FROM sales_order WHERE merchant_id=? AND id=?",
                BigDecimal.class,merchantId,orderId);
        var noNetworkRefundGateway=new com.jiejie.fahuo.app.wechat.WechatRefundGateway() {
            @Override public boolean refundCreationEnabled(){return true;}
            @Override public boolean isEnabled(){return true;}
            @Override public com.jiejie.fahuo.app.wechat.WechatRefundGateway.RefundResult createRefund(
                    String transactionId,String outRefundNo,long refundFen,long totalFen,String reason){
                throw new AssertionError("Refund must be rejected before provider call");
            }
            @Override public com.jiejie.fahuo.app.wechat.WechatRefundGateway.RefundResult queryRefund(String outRefundNo){
                throw new AssertionError("Unexpected refund query");
            }
            @Override public String parseRefundNotification(String serial,String nonce,String signature,String timestamp,String signType,String body){
                throw new AssertionError("Unexpected refund notification");
            }
        };
        var refunds=new com.jiejie.fahuo.app.service.AdminRefundService(jdbc,noNetworkRefundGateway,transactionManager);
        BusinessException activeBlocked=assertThrows(BusinessException.class,()->refunds.create(
                merchantId,actorId,tradeNo,payableForRefund,"面单未取消直接退款拦截","V50P02-REFUND-ACTIVE-0001"));
        assertEquals("REFUND_WAYBILL_ACTIVE",activeBlocked.getCode());
        jdbc.update("""
                UPDATE logistics_package_label_order SET status='UNKNOWN'
                WHERE merchant_id=? AND fulfillment_id=? AND package_id=?
                """,merchantId,fulfillmentA,packageA);
        BusinessException unknownBlocked=assertThrows(BusinessException.class,()->refunds.create(
                merchantId,actorId,tradeNo,payableForRefund,"面单结果未知直接退款拦截","V50P02-REFUND-UNKNOWN-0001"));
        assertEquals("REFUND_LABEL_UNKNOWN",unknownBlocked.getCode());
        assertEquals(0,jdbc.queryForObject(
                "SELECT COUNT(*) FROM payment_refund WHERE merchant_id=?",Integer.class,merchantId));
        jdbc.update("""
                UPDATE logistics_package_label_order SET status='SUCCESS'
                WHERE merchant_id=? AND fulfillment_id=? AND package_id=?
                """,merchantId,fulfillmentA,packageA);
        long skuId=jdbc.queryForObject(
                "SELECT id FROM product_sku WHERE merchant_id=? AND sku_code='V45IT-SKU'",
                Long.class,merchantId);
        long paymentId=jdbc.queryForObject(
                "SELECT id FROM payment_transaction WHERE merchant_id=? AND order_id=?",
                Long.class,merchantId,orderId);
        BigDecimal payable=jdbc.queryForObject(
                "SELECT payable_amount FROM sales_order WHERE merchant_id=? AND id=?",
                BigDecimal.class,merchantId,orderId);
        long stockBefore=jdbc.queryForObject(
                "SELECT COALESCE(SUM(on_hand_qty),0) FROM inventory WHERE merchant_id=? AND sku_id=?",
                Long.class,merchantId,skuId);
        long orderQuantity=jdbc.queryForObject(
                "SELECT COALESCE(SUM(quantity),0) FROM sales_order_item WHERE merchant_id=? AND order_id=?",
                Long.class,merchantId,orderId);
        jdbc.update("""
                INSERT INTO payment_refund
                    (merchant_id,payment_id,operator_id,idempotency_key,out_refund_no,amount,reason,status)
                VALUES(?,?,?,'v50-p0-2-refund-fixture-01','V50P0200000000000000000000000001',?,
                       'V50-P0-2 未发货多仓全额退款测试','SUCCESS')
                """,merchantId,paymentId,actorId,payable);
        jdbc.update("""
                INSERT INTO sys_staff
                    (merchant_id,username,password_hash,display_name,status,failed_login_count,password_changed_at)
                VALUES(?, 'v50-p0-2-restock-reviewer', 'test-only-hash',
                       'V50-P0-2 库存恢复复核人', 1, 0, NOW(3))
                """,merchantId);
        long reviewer=jdbc.queryForObject("""
                SELECT id FROM sys_staff WHERE merchant_id=? AND username='v50-p0-2-restock-reviewer'
                """,Long.class,merchantId);
        var restocks=new com.jiejie.fahuo.app.service.AdminRefundRestockService(jdbc,transactionManager,
                new com.jiejie.fahuo.app.service.AdminWarehouseService(jdbc,transactionManager,logs),logs);

        BusinessException activeWaybill=assertThrows(BusinessException.class,()->restocks.submit(
                merchantId,actorId,new com.jiejie.fahuo.app.service.AdminRefundRestockService.Command(
                        orderNo,"v50-p0-2-restock-blocked-01","先核实所有包裹面单",true)));
        assertEquals("RESTOCK_PACKAGE_WAYBILL_ACTIVE",activeWaybill.getCode());

        waybills.cancel(merchantId,actorId,fulfillmentA,packageA,label.waybillId(),"全额退款前取消包裹面单");
        var pending=restocks.submit(merchantId,actorId,new com.jiejie.fahuo.app.service.AdminRefundRestockService.Command(
                orderNo,"v50-p0-2-restock-approved-01","两仓实物均已核实未发货",true));
        var approved=restocks.review(merchantId,pending.id(),reviewer,true,true,"两仓包裹及库存已复核");
        assertEquals("APPROVED",approved.status());
        assertEquals("CANCELLED",packageStatus(packageA));
        assertEquals("CANCELLED",packageStatus(packageB));
        assertEquals(2,jdbc.queryForObject("""
                SELECT COUNT(*) FROM order_fulfillment
                WHERE merchant_id=? AND order_id=? AND status='CANCELLED'
                """,Integer.class,merchantId,orderId));
        assertEquals("REFUNDED",jdbc.queryForObject(
                "SELECT order_status FROM sales_order WHERE merchant_id=? AND id=?",
                String.class,merchantId,orderId));
        assertEquals(stockBefore+orderQuantity,jdbc.queryForObject(
                "SELECT COALESCE(SUM(on_hand_qty),0) FROM inventory WHERE merchant_id=? AND sku_id=?",
                Long.class,merchantId,skuId));
        DIAGNOSTICS.verifyNoUnexpectedDeadlocks();
    }

    @Test
    void partiallyShippedMultiOrderBlocksAftersaleWholeOrderRefund() throws Exception {
        // Auto-apply (deterministic AUTO-PKG key) creates the label; a repeat
        // trigger returns the same waybill instead of ordering twice.
        var auto = waybills.autoApplyForPackage(merchantId, actorId, fulfillmentA, packageA);
        assertNotNull(auto, "任务打包后自动申请面单应成功");
        assertEquals("SUCCESS", auto.requestStatus());
        var autoAgain = waybills.autoApplyForPackage(merchantId, actorId, fulfillmentA, packageA);
        assertNotNull(autoAgain);
        assertEquals(auto.waybillId(), autoAgain.waybillId(), "自动申请重复触发必须幂等");
        assertEquals(1, labelClient.orderCalls.get(), "自动申请不得重复下单");

        waybills.confirmPrint(merchantId, actorId, fulfillmentA, packageA, auto.waybillId(), false);
        waybills.confirmShipped(merchantId, actorId, fulfillmentA, packageA);
        assertEquals("PARTIALLY_SHIPPED", jdbc.queryForObject(
                "SELECT fulfillment_status FROM sales_order WHERE merchant_id=? AND id=?",
                String.class, merchantId, orderId));

        var aftersale = new AdminAftersaleService(jdbc, transactionManager);
        // Defense in depth: a pre-existing ACCEPTED REFUND_ONLY case cannot be
        // finance-approved into a whole-order refund after partial shipment.
        BigDecimal payable = jdbc.queryForObject(
                "SELECT payable_amount FROM sales_order WHERE merchant_id=? AND id=?",
                BigDecimal.class, merchantId, orderId);
        long customerId = consumerPrincipal.customerId();
        jdbc.update("""
                INSERT INTO aftersale_case
                    (merchant_id,order_id,customer_id,case_type,status,reason,amount,reviewed_by,review_note)
                VALUES(?,?,?,'REFUND_ONLY','ACCEPTED','部分发货前已受理的售后',?,?,'商家已审核')
                """, merchantId, orderId, customerId, payable, actorId);
        long legacyCaseId = jdbc.queryForObject(
                "SELECT id FROM aftersale_case WHERE merchant_id=? AND order_id=?",
                Long.class, merchantId, orderId);
        long financeActor = insertStaff("v50-p0-2-finance");
        BusinessException approveBlocked = assertThrows(BusinessException.class,
                () -> aftersale.approve(merchantId, legacyCaseId, financeActor, "资金审批"));
        assertEquals("AFTERSALE_PARTIAL_SHIPMENT", approveBlocked.getCode());
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM payment_refund WHERE merchant_id=?",
                Integer.class, merchantId));
        jdbc.update("DELETE FROM aftersale_case WHERE merchant_id=? AND id=?", merchantId, legacyCaseId);

        // V51 return P0-3: consumer refunds only the unshipped part
        // (warehouse B package, 1 x 50.00, original shipping fee not refunded).
        var partial = aftersale.submit(consumerPrincipal, orderNo, "部分发货退未发部分");
        assertEquals("PARTIAL_REFUND", partial.type());
        assertEquals(0, new BigDecimal("50.00").compareTo(partial.amount()));
        aftersale.review(merchantId, partial.id(), actorId, true, "同意退未发部分", null);
        var partialApproved = aftersale.approve(merchantId, partial.id(), financeActor, "资金审批通过");
        assertNotNull(partialApproved.refundNo());
        assertEquals("CANCELLED", packageStatus(packageB));
        assertEquals("SHIPPED", packageStatus(packageA), "已发包裹不受影响");
        assertEquals("CANCELLED", jdbc.queryForObject(
                "SELECT status FROM order_fulfillment WHERE merchant_id=? AND id=?",
                String.class, merchantId, fulfillmentB));
        jdbc.update("UPDATE payment_refund SET status='SUCCESS' WHERE merchant_id=? AND out_refund_no=?",
                merchantId, partialApproved.refundNo());
        long skuId = jdbc.queryForObject(
                "SELECT id FROM product_sku WHERE merchant_id=? AND sku_code='V45IT-SKU'",
                Long.class, merchantId);
        long stockBBefore = jdbc.queryForObject(
                "SELECT on_hand_qty FROM inventory WHERE merchant_id=? AND warehouse_id=? AND sku_id=?",
                Long.class, merchantId, warehouseB, skuId);
        var restocks = new com.jiejie.fahuo.app.service.AdminRefundRestockService(jdbc, transactionManager,
                new com.jiejie.fahuo.app.service.AdminWarehouseService(jdbc, transactionManager, logs), logs);
        long restockReviewer = insertStaff("v51-partial-restock-reviewer");
        var pendingRestock = restocks.submit(merchantId, actorId,
                new com.jiejie.fahuo.app.service.AdminRefundRestockService.Command(
                        orderNo, "v51-partial-restock-0001", "未发包裹实物已核实", true));
        restocks.review(merchantId, pendingRestock.id(), restockReviewer, true, true, "复核通过");
        assertEquals(stockBBefore + 1, jdbc.queryForObject(
                "SELECT on_hand_qty FROM inventory WHERE merchant_id=? AND warehouse_id=? AND sku_id=?",
                Long.class, merchantId, warehouseB, skuId));
        // V45-3: partial refund does not close the order; with the
        // unshipped package cancelled and the remaining package shipped,
        // fulfillment recomputes to SHIPPED/SHIPPED so the shipped part
        // can later be signed (COMPLETED) and returned.
        assertEquals("SHIPPED", jdbc.queryForObject(
                "SELECT order_status FROM sales_order WHERE merchant_id=? AND id=?",
                String.class, merchantId, orderId), "部分退款不关单，已发部分继续履约");
        assertEquals("SHIPPED", jdbc.queryForObject(
                "SELECT fulfillment_status FROM sales_order WHERE merchant_id=? AND id=?",
                String.class, merchantId, orderId));
        DIAGNOSTICS.verifyNoUnexpectedDeadlocks();
    }

    private long insertStaff(String username) {
        jdbc.update("""
                INSERT INTO sys_staff
                    (merchant_id,username,password_hash,display_name,status,failed_login_count,password_changed_at)
                VALUES(?, ?, 'test-only-hash', ?, 1, 0, NOW(3))
                """, merchantId, username, username);
        return jdbc.queryForObject(
                "SELECT id FROM sys_staff WHERE merchant_id=? AND username=?",
                Long.class, merchantId, username);
    }

    private static final class FakeLabelClient extends Kuaidi100ElectronicWaybillClient {
        private final AtomicInteger orderCalls = new AtomicInteger();
        private final AtomicInteger cancelCalls = new AtomicInteger();
        private volatile boolean failNextCancel;
        private volatile String lastCancelOrderId;
        private volatile CountDownLatch cancelEntered;
        private volatile CountDownLatch releaseCancel;

        FakeLabelClient() {
            super(true, "v45-it-key", "v45-it-secret",
                    "https://api.kuaidi100.com/label/order",
                    "https://api.kuaidi100.com/label/order",
                    "https://api.kuaidi100.com/label/order", new ObjectMapper());
        }
        @Override public boolean enabled() { return true; }

        @Override
        public LabelOrderResponse order(Map<String, Object> parameters) {
            int sequence = orderCalls.incrementAndGet();
            return new LabelOrderResponse(
                    "V45ITTRACK" + String.format("%08d", sequence),
                    "V45IT-TASK-" + sequence,
                    "V45IT-CARRIER-ORDER-" + sequence,
                    "https://api.kuaidi100.com/label/V45IT-" + sequence + ".pdf",
                    null, null, null, "200", "success");
        }

        @Override
        public void cancel(Map<String, Object> parameters) {
            cancelCalls.incrementAndGet();
            lastCancelOrderId = String.valueOf(parameters.get("orderId"));
            CountDownLatch entered = cancelEntered;
            CountDownLatch release = releaseCancel;
            if (entered != null && release != null) {
                entered.countDown();
                try {
                    if (!release.await(15, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Fake Provider cancel gate timeout");
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("Fake Provider cancel interrupted", interrupted);
                } finally {
                    cancelEntered = null;
                    releaseCancel = null;
                }
            }
            if (failNextCancel) {
                failNextCancel = false;
                throw new IllegalStateException("simulated Kuaidi100 cancel timeout");
            }
        }

        void blockNextCancel() {
            cancelEntered = new CountDownLatch(1);
            releaseCancel = new CountDownLatch(1);
        }
    }

    private static final class FakeLogisticsGateway implements Kuaidi100LogisticsGateway {
        private final AtomicInteger queryCalls = new AtomicInteger();
        private final AtomicInteger subscribeCalls = new AtomicInteger();
        private final AtomicInteger failSubscriptions = new AtomicInteger();
        private volatile boolean signedTracks;

        @Override public boolean enabled() { return true; }
        @Override public boolean subscriptionEnabled() { return true; }
        @Override public boolean callbackEnabled() { return true; }

        @Override
        public List<WechatLogisticsGateway.Track> query(
                String carrierCode, String trackingNo, String recipientPhone) {
            queryCalls.incrementAndGet();
            if (signedTracks) return List.of(
                    new WechatLogisticsGateway.Track(
                            Instant.now().getEpochSecond(), 1, "Fake Kuaidi100 track: 已揽收"),
                    new WechatLogisticsGateway.Track(
                            Instant.now().getEpochSecond() + 1, 300003, "Fake Kuaidi100 track: 已签收"));
            return List.of(new WechatLogisticsGateway.Track(
                    Instant.now().getEpochSecond(), 1, "Fake Kuaidi100 track: 已揽收"));
        }

        @Override
        public void subscribe(String carrierCode, String trackingNo, String recipientPhone, String toAddress) {
            int failuresRemaining = failSubscriptions.getAndUpdate(value -> Math.max(0, value - 1));
            if (failuresRemaining > 0) throw new IllegalStateException("simulated subscription timeout");
            subscribeCalls.incrementAndGet();
        }

        @Override public boolean verifyCallbackSign(String rawParam, String sign) { return true; }

        @Override
        public CallbackPayload parseCallback(String rawParam) {
            return new CallbackPayload("shunfeng", "V45ITTRACK00000001", List.of());
        }
    }
}