package com.jiejie.fahuo.app.integration;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jiejie.fahuo.app.logistics.FakeKuaidi100ValueAddedClient;
import com.jiejie.fahuo.app.logistics.Kuaidi100CredentialCipher;
import com.jiejie.fahuo.app.logistics.Kuaidi100LogisticsGateway;
import com.jiejie.fahuo.app.service.AdminAftersaleService;
import com.jiejie.fahuo.app.service.ConsumerAddressService;
import com.jiejie.fahuo.app.service.ConsumerLogisticsService;
import com.jiejie.fahuo.app.service.ConsumerOrderService;
import com.jiejie.fahuo.app.service.Kuaidi100AccountService;
import com.jiejie.fahuo.app.service.Kuaidi100ValueAddedService;
import com.jiejie.fahuo.app.service.PackageWaybillService;
import com.jiejie.fahuo.app.wechat.WechatLogisticsGateway;
import com.jiejie.fahuo.auth.model.ConsumerPrincipal;
import com.jiejie.fahuo.common.exception.BusinessException;
import com.jiejie.fahuo.product.ConsumerPriceQuoteService;
import com.jiejie.fahuo.product.SchemeEPricingService;
import com.jiejie.fahuo.system.service.OperationLogService;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * V45-3 W02: consumer per-package logistics refresh / ETA / map track for
 * MULTI orders. All provider boundaries are faked; no live Kuaidi100 calls.
 *
 * Docker is mandatory for this suite, matching the other integration tests.
 */
@Testcontainers
class V453ConsumerPackageLogisticsTest {
    private static final String MERCHANT_CODE = "v453-it";
    private static final String ORDER_NO = "V453ITORDER0001";
    private static final String TRACKING_NO = "SFV453IT0000001";

    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.4")
            .withDatabaseName("fahuo_v453_consumer_package_it")
            .withUsername("test")
            .withPassword("test")
            .withEnv("MYSQL_ROOT_HOST", "%");

    @RegisterExtension
    static final MysqlLockDiagnostics DIAGNOSTICS = new MysqlLockDiagnostics(MYSQL);

    private JdbcTemplate jdbc;
    private ConsumerLogisticsService consumerLogistics;
    private ConsumerOrderService consumerOrders;
    private Kuaidi100ValueAddedService valueAdded;
    private FakeKuaidi100ValueAddedClient valueAddedClient;
    private FakeLogisticsGateway logisticsGateway;
    private ConsumerPrincipal owner;
    private ConsumerPrincipal other;
    private long merchantId;
    private long fulfillmentB;
    private long shippedPackageId;
    private long packedPackageId;
    private long packageWaybillId;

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
        // The package map-track cache migration lands separately; create the
        // table with the agreed shape when it is not there yet so this suite
        // exercises the cache path either way.
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS kuaidi100_package_map_track_query (
                    merchant_id BIGINT UNSIGNED NOT NULL,
                    package_waybill_id BIGINT UNSIGNED NOT NULL,
                    trail_url VARCHAR(1024) NULL,
                    nodes_json JSON NULL,
                    queried_at DATETIME(3) NOT NULL,
                    PRIMARY KEY(merchant_id,package_waybill_id),
                    CONSTRAINT fk_pkg_maptrack_waybill FOREIGN KEY(merchant_id,package_waybill_id)
                        REFERENCES logistics_package_waybill(merchant_id,id)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci
                """);

        DataSourceTransactionManager transactionManager = new DataSourceTransactionManager(dataSource);
        OperationLogService logs = new OperationLogService(jdbc);
        seedPartiallyShippedMultiOrder();

        ObjectMapper json = new ObjectMapper();
        Kuaidi100CredentialCipher cipher = new Kuaidi100CredentialCipher(
                java.util.Base64.getEncoder().encodeToString(new byte[32]));
        Kuaidi100AccountService accounts = new Kuaidi100AccountService(
                jdbc, transactionManager, logs, cipher, json);
        logisticsGateway = new FakeLogisticsGateway();
        PackageWaybillService packageWaybills = new PackageWaybillService(
                jdbc, transactionManager, null, accounts, null, logisticsGateway,
                cipher, logs, json, "", "", MERCHANT_CODE);
        valueAddedClient = new FakeKuaidi100ValueAddedClient();
        valueAdded = new Kuaidi100ValueAddedService(jdbc, valueAddedClient, accounts, json);
        consumerLogistics = new ConsumerLogisticsService(jdbc, transactionManager, valueAdded,
                new AdminAftersaleService(jdbc, transactionManager, logs), packageWaybills);
        consumerOrders = new ConsumerOrderService(jdbc,
                new ConsumerPriceQuoteService(jdbc, new SchemeEPricingService(jdbc), MERCHANT_CODE),
                new ConsumerAddressService(jdbc, MERCHANT_CODE),
                json, MERCHANT_CODE, null, logisticsGateway);
    }

    /** MULTI order: warehouse B package shipped, warehouse A package still packed. */
    private void seedPartiallyShippedMultiOrder() {
        jdbc.update("INSERT INTO sys_merchant(merchant_code,merchant_name,status) VALUES(?,?,1)",
                MERCHANT_CODE, "V45-3 W02 测试商家");
        merchantId = id("SELECT id FROM sys_merchant WHERE merchant_code=?", MERCHANT_CODE);
        jdbc.update("""
                INSERT INTO sys_staff(merchant_id,username,password_hash,display_name,status,
                    failed_login_count,password_changed_at)
                VALUES(?,'v453-it-admin','test-only-hash','V45-3 测试管理员',1,0,NOW(3))
                """, merchantId);
        long staffId = id("SELECT id FROM sys_staff WHERE merchant_id=?", merchantId);
        jdbc.update("""
                INSERT INTO customer(merchant_id,customer_no,wx_openid,display_name,status)
                VALUES(?,'V453IT-OWNER','v453-it-owner','订单主人',1),
                      (?,'V453IT-OTHER','v453-it-other','他人',1)
                """, merchantId, merchantId);
        long ownerId = id("SELECT id FROM customer WHERE merchant_id=? AND wx_openid='v453-it-owner'", merchantId);
        long otherId = id("SELECT id FROM customer WHERE merchant_id=? AND wx_openid='v453-it-other'", merchantId);
        owner = new ConsumerPrincipal(ownerId, merchantId, "订单主人");
        other = new ConsumerPrincipal(otherId, merchantId, "他人");

        jdbc.update("""
                INSERT INTO warehouse(merchant_id,warehouse_code,warehouse_name,status,is_default,sort_order)
                VALUES(?,'V453IT-WH-A','测试仓 A',1,1,0),(?,'V453IT-WH-B','测试仓 B',1,0,1)
                """, merchantId, merchantId);
        long warehouseA = id("SELECT id FROM warehouse WHERE merchant_id=? AND warehouse_code='V453IT-WH-A'", merchantId);
        long warehouseB = id("SELECT id FROM warehouse WHERE merchant_id=? AND warehouse_code='V453IT-WH-B'", merchantId);
        // Distinct sender addresses prove ETA/map use the fulfillment warehouse.
        jdbc.update("""
                INSERT INTO warehouse_sender_profile(merchant_id,warehouse_id,sender_name,sender_mobile,
                    province,city,district,detail_address,updated_by)
                VALUES(?,?,'A仓寄件人','13800138000','山东省','济南市','历下区','A仓地址1号',?),
                      (?,?,'B仓寄件人','13800138001','浙江省','杭州市','余杭区','B仓地址2号',?)
                """, merchantId, warehouseA, staffId, merchantId, warehouseB, staffId);

        jdbc.update("""
                INSERT INTO sales_order(merchant_id,order_no,customer_id,address_id,warehouse_id,
                    fulfillment_mode,idempotency_key,order_status,payment_status,fulfillment_status,
                    item_amount,shipping_fee,payable_amount,paid_amount,recipient_name_snapshot,
                    recipient_phone_snapshot,address_snapshot,created_at,payment_deadline_at,paid_at)
                VALUES(?,?,?,0,?,'MULTI','v453-it-order-request-01','SHIPPED','PAID','PARTIALLY_SHIPPED',
                    90.00,10.00,100.00,100.00,'张三','13800138000',
                    CAST('{"province":"北京市","city":"北京市","district":"朝阳区","detailAddress":"望京街1号"}' AS JSON),
                    NOW(3),DATE_ADD(NOW(3),INTERVAL 15 MINUTE),NOW(3))
                """, merchantId, ORDER_NO, ownerId, warehouseA);
        long orderId = id("SELECT id FROM sales_order WHERE merchant_id=? AND order_no=?", merchantId, ORDER_NO);

        jdbc.update("""
                INSERT INTO order_fulfillment(merchant_id,order_id,warehouse_id,status)
                VALUES(?,?,?,'PACKED'),(?,?,?,'SHIPPED')
                """, merchantId, orderId, warehouseA, merchantId, orderId, warehouseB);
        long fulfillmentA = id("SELECT id FROM order_fulfillment WHERE merchant_id=? AND order_id=? AND warehouse_id=?",
                merchantId, orderId, warehouseA);
        fulfillmentB = id("SELECT id FROM order_fulfillment WHERE merchant_id=? AND order_id=? AND warehouse_id=?",
                merchantId, orderId, warehouseB);

        jdbc.update("""
                INSERT INTO logistics_package(merchant_id,fulfillment_id,order_id,warehouse_id,
                    package_no,request_key,selection_mode,status)
                VALUES(?,?,?,?, 'V453IT-PKG-A','v453-it-package-a','AUTO','PACKED'),
                      (?,?,?,?, 'V453IT-PKG-B','v453-it-package-b','AUTO','SHIPPED')
                """, merchantId, fulfillmentA, orderId, warehouseA,
                merchantId, fulfillmentB, orderId, warehouseB);
        packedPackageId = id("SELECT id FROM logistics_package WHERE merchant_id=? AND package_no='V453IT-PKG-A'", merchantId);
        shippedPackageId = id("SELECT id FROM logistics_package WHERE merchant_id=? AND package_no='V453IT-PKG-B'", merchantId);

        jdbc.update("""
                INSERT INTO logistics_carrier_account(merchant_id,warehouse_id,carrier_code,account_name,
                    credentials_ciphertext,enabled,created_by,updated_by)
                VALUES(?,?,'shunfeng','V453-IT-SF','test-ciphertext',1,?,?)
                """, merchantId, warehouseB, staffId, staffId);
        long accountId = id("SELECT id FROM logistics_carrier_account WHERE merchant_id=?", merchantId);
        jdbc.update("""
                INSERT INTO logistics_package_label_order(merchant_id,fulfillment_id,package_id,request_key,
                    provider_order_no,carrier_code,account_id,status,tracking_no,created_by)
                VALUES(?,?,?,'v453-it-label-b-0001','V453IT-LABEL-B','shunfeng',?,'SUCCESS',?,?)
                """, merchantId, fulfillmentB, shippedPackageId, accountId, TRACKING_NO, staffId);
        long labelOrderId = id("SELECT id FROM logistics_package_label_order WHERE merchant_id=?", merchantId);
        jdbc.update("""
                INSERT INTO logistics_package_waybill(merchant_id,fulfillment_id,package_id,label_order_id,
                    provider_order_no,account_id,carrier_code,tracking_no,status,created_by,
                    shipped_by,shipped_at)
                VALUES(?,?,?,?, 'V453IT-LABEL-B',?,'shunfeng',?,'ACTIVE',?,?,NOW(3))
                """, merchantId, fulfillmentB, shippedPackageId, labelOrderId, accountId,
                TRACKING_NO, staffId, staffId);
        packageWaybillId = id("SELECT id FROM logistics_package_waybill WHERE merchant_id=?", merchantId);
    }

    private long id(String sql, Object... args) {
        Long value = jdbc.queryForObject(sql, Long.class, args);
        assertNotNull(value);
        return value;
    }

    @Test
    void partialShipmentPackageRefreshSucceedsWithEtaAndMap() {
        var result = consumerLogistics.refreshPackage(owner, ORDER_NO, shippedPackageId, MERCHANT_CODE);

        assertEquals("SUCCESS", result.syncStatus());
        assertEquals(shippedPackageId, result.packageId());
        assertEquals(2, result.trackCount());
        assertNotNull(result.eta(), "refresh response must carry best-effort ETA");
        assertEquals("IN_TRANSIT", result.eta().mode());
        assertNotNull(result.mapNodes());
        assertEquals(2, result.mapNodes().size());
        assertEquals(1, logisticsGateway.queryCalls.get());

        // Sender must be fulfillment warehouse B, not the order's primary warehouse A.
        String from = String.valueOf(valueAddedClient.lastEtaParams.get("from"));
        assertTrue(from.contains("B仓地址2号"), "ETA sender should be warehouse B: " + from);
        assertFalse(from.contains("A仓地址1号"));

        assertEquals("SUCCESS", jdbc.queryForObject(
                "SELECT sync_status FROM logistics_package_waybill WHERE merchant_id=? AND id=?",
                String.class, merchantId, packageWaybillId));
        assertEquals(1L, jdbc.queryForObject(
                "SELECT COUNT(*) FROM kuaidi100_package_map_track_query WHERE merchant_id=? AND package_waybill_id=?",
                Long.class, merchantId, packageWaybillId));

        // Second map lookup inside 30 minutes is served from the package cache.
        var cached = valueAdded.mapTrackForPackage(merchantId, packageWaybillId);
        assertTrue(cached.fromCache());
        assertEquals(1, valueAddedClient.mapTrackCalls.get());

        // Consumer actor must not pollute the staff operation log.
        assertEquals(0L, jdbc.queryForObject(
                "SELECT COUNT(*) FROM sys_operation_log WHERE merchant_id=? AND action LIKE 'PACKAGE_TRACK_QUERY%'",
                Long.class, merchantId));

        var parcels = consumerOrders.getOrder(owner, ORDER_NO).packageShipments();
        assertEquals(2, parcels.size());
        var shipped = parcels.stream().filter(p -> p.packageId() == shippedPackageId).findFirst().orElseThrow();
        assertEquals(fulfillmentB, shipped.fulfillmentId());
        assertEquals(packageWaybillId, shipped.waybillId());
        assertEquals("SUCCESS", shipped.syncStatus());
        assertTrue(shipped.refreshSupported());
        assertTrue(shipped.refreshRemainingSeconds() > 0 && shipped.refreshRemainingSeconds() <= 60,
                "cooldown after refresh: " + shipped.refreshRemainingSeconds());
        assertEquals(2, shipped.tracks().size());
        var packed = parcels.stream().filter(p -> p.packageId() == packedPackageId).findFirst().orElseThrow();
        assertNull(packed.waybillId());
        assertFalse(packed.refreshSupported(), "packed package has no tracking to refresh");
    }

    @Test
    void otherCustomerAndUnshippedPackageRefreshAre404() {
        BusinessException stranger = assertThrows(BusinessException.class,
                () -> consumerLogistics.refreshPackage(other, ORDER_NO, shippedPackageId, MERCHANT_CODE));
        assertEquals("LOGISTICS_NOT_FOUND", stranger.getCode());
        assertEquals(404, stranger.getHttpStatus());

        BusinessException wrongOrder = assertThrows(BusinessException.class,
                () -> consumerLogistics.refreshPackage(owner, "V453ITORDER9999", shippedPackageId, MERCHANT_CODE));
        assertEquals("LOGISTICS_NOT_FOUND", wrongOrder.getCode());

        BusinessException packed = assertThrows(BusinessException.class,
                () -> consumerLogistics.refreshPackage(owner, ORDER_NO, packedPackageId, MERCHANT_CODE));
        assertEquals("LOGISTICS_NOT_FOUND", packed.getCode());

        assertEquals(0, logisticsGateway.queryCalls.get(), "no provider call for rejected refreshes");
    }

    @Test
    void secondRefreshWithin60SecondsIsRateLimited() {
        var first = consumerLogistics.refreshPackage(owner, ORDER_NO, shippedPackageId, MERCHANT_CODE);
        assertEquals("SUCCESS", first.syncStatus());

        BusinessException limited = assertThrows(BusinessException.class,
                () -> consumerLogistics.refreshPackage(owner, ORDER_NO, shippedPackageId, MERCHANT_CODE));
        assertEquals("PACKAGE_TRACK_QUERY_LIMIT", limited.getCode());
        assertEquals(1, logisticsGateway.queryCalls.get(), "rate limit must block the provider call");
    }

    @Test
    void refusalTrackLinksAftersaleCase() {
        logisticsGateway.refusalTracks = true;
        var result = consumerLogistics.refreshPackage(owner, ORDER_NO, shippedPackageId, MERCHANT_CODE);
        assertEquals("SUCCESS", result.syncStatus());

        // V6 group A: this order is PARTIALLY_SHIPPED (one package refused,
        // the other still packed), so a whole-order RETURN_REFUND case
        // would fail finance validation and stick at inspection. The
        // refusal event must instead leave a traceable manual-review
        // record and must not auto-create the stuck case.
        var cases = jdbc.query("""
                SELECT source,return_tracking,amount FROM aftersale_case
                WHERE merchant_id=? AND source='REFUSAL'
                """, (rs, n) -> new Object[]{rs.getString(1), rs.getString(2), rs.getBigDecimal(3)}, merchantId);
        assertEquals(0, cases.size(),
                "partially shipped refusal must not auto-create a whole-order case");
        var manual = jdbc.query("""
                SELECT reason_code,return_tracking,status,detail FROM aftersale_manual_review
                WHERE merchant_id=? AND source='REFUSAL'
                """, (rs, n) -> new Object[]{rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4)},
                merchantId);
        assertEquals(1, manual.size(), "refusal event must leave a manual-review record");
        assertEquals("VALIDATION_AFTERSALE_PARTIAL_SHIPMENT", manual.get(0)[0]);
        assertEquals(TRACKING_NO, manual.get(0)[1]);
        assertEquals("PENDING", manual.get(0)[2]);
        assertTrue(String.valueOf(manual.get(0)[3]).contains("100.00"),
                "manual record carries payable/shipping context: " + manual.get(0)[3]);
    }

    private static final class FakeLogisticsGateway implements Kuaidi100LogisticsGateway {
        private final AtomicInteger queryCalls = new AtomicInteger();
        private volatile boolean refusalTracks;

        @Override public boolean enabled() { return true; }
        @Override public boolean subscriptionEnabled() { return true; }
        @Override public boolean callbackEnabled() { return true; }

        @Override
        public List<WechatLogisticsGateway.Track> query(
                String carrierCode, String trackingNo, String recipientPhone) {
            queryCalls.incrementAndGet();
            long now = Instant.now().getEpochSecond();
            if (refusalTracks) return List.of(
                    new WechatLogisticsGateway.Track(now, 1, "Fake track: 已揽收"),
                    new WechatLogisticsGateway.Track(now + 60, 300004, "Fake track: 收件人拒收，快件退回中"));
            return List.of(
                    new WechatLogisticsGateway.Track(now, 1, "Fake track: 已揽收"),
                    new WechatLogisticsGateway.Track(now + 60, 2, "Fake track: 运输中"));
        }

        @Override
        public void subscribe(String carrierCode, String trackingNo, String recipientPhone, String toAddress) {
            throw new UnsupportedOperationException("V45-3 W02 test must not subscribe");
        }

        @Override public boolean verifyCallbackSign(String rawParam, String sign) { return true; }

        @Override
        public CallbackPayload parseCallback(String rawParam) {
            throw new UnsupportedOperationException("V45-3 W02 test must not parse callbacks");
        }
    }
}
