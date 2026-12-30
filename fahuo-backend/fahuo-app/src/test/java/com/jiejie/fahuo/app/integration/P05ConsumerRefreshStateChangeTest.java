package com.jiejie.fahuo.app.integration;

import com.jiejie.fahuo.app.logistics.Kuaidi100LogisticsGateway;
import com.jiejie.fahuo.app.service.AdminAftersaleService;
import com.jiejie.fahuo.app.service.ConsumerLogisticsService;
import com.jiejie.fahuo.app.wechat.WechatLogisticsGateway;
import com.jiejie.fahuo.auth.model.ConsumerPrincipal;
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

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * P0-5 review fix: ConsumerLogisticsService.refresh runs the provider query
 * outside any transaction, so order/task/waybill state can change between
 * the claim transaction and the write-back transaction. The write-back must
 * re-validate, under the canonical order -&gt; task -&gt; waybill locks, that
 * the order is still SHIPPED/SHIPPED or COMPLETED/SIGNED for this
 * merchant/customer, the task still belongs to that order, is SHIPPED and
 * carries the queried carrier/tracking, and the waybill still belongs to
 * the task, is ACTIVE and carries the same carrier/tracking. Any drift
 * returns SUPERSEDED and writes nothing: no track overwrite, no signed
 * completion, no refusal aftersale case. The FAILED write-back is guarded
 * the same way.
 *
 * Drift is simulated deterministically: the fake gateway mutates the
 * database inside query(), i.e. after the claim transaction committed and
 * before the write-back transaction starts -- exactly the race window.
 * Real MySQL 8.4 via Testcontainers; the provider boundary is faked.
 */
@Testcontainers
class P05ConsumerRefreshStateChangeTest {
    private static final String MERCHANT_CODE = "p05rf-it";

    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.4")
            .withDatabaseName("fahuo_p05_refresh_state_it")
            .withUsername("test")
            .withPassword("test")
            .withEnv("MYSQL_ROOT_HOST", "%");

    @RegisterExtension
    static final MysqlLockDiagnostics DIAGNOSTICS = new MysqlLockDiagnostics(MYSQL);

    private JdbcTemplate jdbc;
    private ConsumerLogisticsService consumerLogistics;
    private ConsumerPrincipal owner;
    private long merchantId;
    private long staffId;
    private long warehouseId;
    private final AtomicInteger serial = new AtomicInteger();

    @BeforeEach
    void setUp() {
        DriverManagerDataSource dataSource = new DriverManagerDataSource(
                MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
        jdbc = new JdbcTemplate(dataSource);
        Flyway.configure().dataSource(dataSource).locations("classpath:db/migration")
                .cleanDisabled(false).load().clean();
        Flyway.configure().dataSource(dataSource).locations("classpath:db/migration")
                .load().migrate();
        DataSourceTransactionManager tm = new DataSourceTransactionManager(dataSource);
        AdminAftersaleService aftersale =
                new AdminAftersaleService(jdbc, tm, new OperationLogService(jdbc));
        consumerLogistics = new ConsumerLogisticsService(jdbc, tm, null, aftersale, null);
        seedMerchant();
    }

    private void seedMerchant() {
        jdbc.update("INSERT INTO sys_merchant(merchant_code,merchant_name,status) VALUES(?,?,1)",
                MERCHANT_CODE, "P0-5 复审测试商家");
        merchantId = id("SELECT id FROM sys_merchant WHERE merchant_code=?", MERCHANT_CODE);
        jdbc.update("""
                INSERT INTO sys_staff(merchant_id,username,password_hash,display_name,status,
                    failed_login_count,password_changed_at)
                VALUES(?,'p05rf-it-admin','test-only-hash','P0-5 复审测试管理员',1,0,NOW(3))
                """, merchantId);
        staffId = id("SELECT id FROM sys_staff WHERE merchant_id=?", merchantId);
        jdbc.update("""
                INSERT INTO customer(merchant_id,customer_no,wx_openid,display_name,status)
                VALUES(?,'P05RF-OWNER','p05rf-it-owner','订单主人',1)
                """, merchantId);
        long ownerId = id("SELECT id FROM customer WHERE merchant_id=?", merchantId);
        owner = new ConsumerPrincipal(ownerId, merchantId, "订单主人");
        jdbc.update("""
                INSERT INTO warehouse(merchant_id,warehouse_code,warehouse_name,status,is_default,sort_order)
                VALUES(?,'P05RF-WH','测试仓',1,1,0)
                """, merchantId);
        warehouseId = id("SELECT id FROM warehouse WHERE merchant_id=?", merchantId);
    }

    private record SingleOrder(String orderNo, long orderId, long taskId, long waybillId) {}

    /** Shipped SINGLE order whose waybill already carries an OLD track sentinel. */
    private SingleOrder seedSingleShippedOrder() {
        int n = serial.incrementAndGet();
        String orderNo = "P05RF" + n;
        String tracking = "SFP05RF" + n;
        long orderId = insertOrder(orderNo, n);
        jdbc.update("""
                INSERT INTO payment_transaction(merchant_id,order_id,customer_id,payment_channel,
                    attempt_no,out_trade_no,transaction_id,amount,currency,status,success_time)
                VALUES(?,?,?,'WECHAT',1,?,?,100.00,'CNY','SUCCESS',NOW(3))
                """, merchantId, orderId, owner.customerId(),
                String.format("P05RFTRADE%022d", n), String.format("P05RFTXN%024d", n));
        jdbc.update("""
                INSERT INTO shipping_task(merchant_id,order_id,warehouse_id,status,carrier_code,
                    tracking_no,created_by,shipped_by,shipped_at)
                VALUES(?,?,?,'SHIPPED','shunfeng',?,?,?,NOW(3))
                """, merchantId, orderId, warehouseId, tracking, staffId, staffId);
        long taskId = id("SELECT id FROM shipping_task WHERE merchant_id=? AND order_id=?",
                merchantId, orderId);
        jdbc.update("""
                INSERT INTO logistics_waybill(merchant_id,task_id,provider,provider_order_no,
                    carrier_code,tracking_no,status,created_by,sync_status,track_json,track_at)
                VALUES(?,?,'EXTERNAL',?,'shunfeng',?,'ACTIVE',?,'SUCCESS',
                    CAST('[{"time":1,"type":1,"description":"OLD"}]' AS JSON),NOW(3))
                """, merchantId, taskId, orderNo, tracking, staffId);
        long waybillId = id("SELECT id FROM logistics_waybill WHERE merchant_id=? AND task_id=?",
                merchantId, taskId);
        return new SingleOrder(orderNo, orderId, taskId, waybillId);
    }

    /** Bare SHIPPED order with no shipping task (attribution-change target). */
    private long seedBareOrder() {
        int n = serial.incrementAndGet();
        return insertOrder("P05RFBARE" + n, n);
    }

    private long insertOrder(String orderNo, int n) {
        jdbc.update("""
                INSERT INTO sales_order(merchant_id,order_no,customer_id,address_id,warehouse_id,
                    fulfillment_mode,idempotency_key,order_status,payment_status,fulfillment_status,
                    item_amount,shipping_fee,payable_amount,paid_amount,recipient_name_snapshot,
                    recipient_phone_snapshot,address_snapshot,created_at,payment_deadline_at,paid_at)
                VALUES(?,?,?,0,?,'SINGLE',?,'SHIPPED','PAID','SHIPPED',
                    90.00,10.00,100.00,100.00,'张三','13800138000',
                    CAST('{"province":"北京市","city":"北京市","district":"朝阳区","detailAddress":"望京街1号"}' AS JSON),
                    NOW(3),DATE_ADD(NOW(3),INTERVAL 15 MINUTE),NOW(3))
                """, merchantId, orderNo, owner.customerId(), warehouseId, "p05rf-" + orderNo);
        return id("SELECT id FROM sales_order WHERE merchant_id=? AND order_no=?",
                merchantId, orderNo);
    }

    private long id(String sql, Object... args) {
        Long value = jdbc.queryForObject(sql, Long.class, args);
        assertNotNull(value);
        return value;
    }

    private String orderState(long orderId) {
        return jdbc.queryForObject(
                "SELECT CONCAT(order_status,'/',fulfillment_status) FROM sales_order WHERE merchant_id=? AND id=?",
                String.class, merchantId, orderId);
    }

    private String waybillTrackJson(long waybillId) {
        return jdbc.queryForObject(
                "SELECT CAST(track_json AS CHAR) FROM logistics_waybill WHERE merchant_id=? AND id=?",
                String.class, merchantId, waybillId);
    }

    private String waybillSyncStatus(long waybillId) {
        return jdbc.queryForObject(
                "SELECT sync_status FROM logistics_waybill WHERE merchant_id=? AND id=?",
                String.class, merchantId, waybillId);
    }

    private long aftersaleCases(long orderId) {
        return jdbc.queryForObject(
                "SELECT COUNT(*) FROM aftersale_case WHERE merchant_id=? AND order_id=?",
                Long.class, merchantId, orderId);
    }

    private static List<WechatLogisticsGateway.Track> signedTracks() {
        long now = Instant.now().getEpochSecond();
        return List.of(new WechatLogisticsGateway.Track(now, 1, "已揽收"),
                new WechatLogisticsGateway.Track(now + 60, 300003, "已签收"));
    }

    private static List<WechatLogisticsGateway.Track> refusalTracks() {
        long now = Instant.now().getEpochSecond();
        return List.of(new WechatLogisticsGateway.Track(now, 1, "已揽收"),
                new WechatLogisticsGateway.Track(now + 60, 300004, "客户拒收，退回寄件人"));
    }

    /** Fake provider that mutates the DB inside query(): the race window. */
    private final class MutatingGateway implements Kuaidi100LogisticsGateway {
        private final Runnable duringQuery;
        private final List<WechatLogisticsGateway.Track> tracks;
        private final RuntimeException failure;

        MutatingGateway(Runnable duringQuery, List<WechatLogisticsGateway.Track> tracks) {
            this(duringQuery, tracks, null);
        }

        MutatingGateway(Runnable duringQuery, RuntimeException failure) {
            this(duringQuery, null, failure);
        }

        private MutatingGateway(Runnable duringQuery,
                                List<WechatLogisticsGateway.Track> tracks,
                                RuntimeException failure) {
            this.duringQuery = duringQuery;
            this.tracks = tracks;
            this.failure = failure;
        }

        @Override public boolean enabled() { return true; }
        @Override public boolean subscriptionEnabled() { return true; }
        @Override public boolean callbackEnabled() { return true; }
        @Override public List<WechatLogisticsGateway.Track> query(
                String carrierCode, String trackingNo, String recipientPhone) {
            if (duringQuery != null) duringQuery.run();
            if (failure != null) throw failure;
            return tracks;
        }
        @Override public void subscribe(String c, String t, String p, String a) {
            throw new UnsupportedOperationException();
        }
        @Override public boolean verifyCallbackSign(String rawParam, String sign) { return true; }
        @Override public CallbackPayload parseCallback(String rawParam) {
            throw new UnsupportedOperationException();
        }
    }

    private ConsumerLogisticsService.SyncResult refresh(SingleOrder order,
                                                        Kuaidi100LogisticsGateway gateway) {
        return consumerLogistics.refresh(owner, order.orderNo(), null, gateway, MERCHANT_CODE);
    }

    /** SUPERSEDED and nothing written: OLD track kept, claim status kept, no completion, no case. */
    private void assertSupersededUntouched(SingleOrder order,
                                           ConsumerLogisticsService.SyncResult result,
                                           String scenario) {
        assertEquals("SUPERSEDED", result.syncStatus(), scenario + ": must be superseded");
        assertEquals(0, result.trackCount(), scenario + ": no tracks reported");
        String trackJson = waybillTrackJson(order.waybillId());
        assertNotNull(trackJson, scenario);
        assertTrue(trackJson.contains("OLD"),
                scenario + ": stored track must not be overwritten, was " + trackJson);
        assertEquals("QUERYING", waybillSyncStatus(order.waybillId()),
                scenario + ": sync_status must not be overwritten");
        assertNull(jdbc.queryForObject(
                        "SELECT completed_at FROM sales_order WHERE merchant_id=? AND id=?",
                        LocalDateTime.class, merchantId, order.orderId()),
                scenario + ": order must not be completed");
        assertEquals(0L, aftersaleCases(order.orderId()),
                scenario + ": no refusal aftersale case may be created");
    }

    @Test
    void orderRefundedDuringSignedQueryIsSuperseded() {
        SingleOrder order = seedSingleShippedOrder();
        var result = refresh(order, new MutatingGateway(() -> jdbc.update("""
                UPDATE sales_order SET order_status='REFUNDED',closed_at=NOW(3)
                WHERE merchant_id=? AND id=?
                """, merchantId, order.orderId()), signedTracks()));
        assertSupersededUntouched(order, result, "order refunded during query");
        assertEquals("REFUNDED/SHIPPED", orderState(order.orderId()),
                "refunded order must not be resurrected or completed");
    }

    @Test
    void orderCancelledDuringRefusalQueryCreatesNoCase() {
        SingleOrder order = seedSingleShippedOrder();
        var result = refresh(order, new MutatingGateway(() -> jdbc.update("""
                UPDATE sales_order SET order_status='CLOSED',fulfillment_status='CANCELLED',
                    closed_at=NOW(3) WHERE merchant_id=? AND id=?
                """, merchantId, order.orderId()), refusalTracks()));
        assertSupersededUntouched(order, result, "order cancelled during refusal query");
        assertEquals("CLOSED/CANCELLED", orderState(order.orderId()));
    }

    @Test
    void taskCancelledDuringSignedQueryIsSuperseded() {
        SingleOrder order = seedSingleShippedOrder();
        var result = refresh(order, new MutatingGateway(() -> jdbc.update("""
                UPDATE shipping_task SET status='CANCELLED',carrier_code=NULL,tracking_no=NULL,
                    shipped_by=NULL,shipped_at=NULL WHERE merchant_id=? AND id=?
                """, merchantId, order.taskId()), signedTracks()));
        assertSupersededUntouched(order, result, "task cancelled during query");
        assertEquals("SHIPPED/SHIPPED", orderState(order.orderId()),
                "order must not complete off a cancelled task");
    }

    @Test
    void waybillVoidedDuringSignedQueryIsSuperseded() {
        SingleOrder order = seedSingleShippedOrder();
        var result = refresh(order, new MutatingGateway(() -> jdbc.update("""
                UPDATE logistics_waybill SET status='VOID',void_reason='review-fix-test'
                WHERE merchant_id=? AND id=?
                """, merchantId, order.waybillId()), signedTracks()));
        assertSupersededUntouched(order, result, "waybill voided during query");
        assertEquals("SHIPPED/SHIPPED", orderState(order.orderId()),
                "order must not complete off a void waybill");
    }

    @Test
    void attributionOrIdentityChangeDuringQueryIsSuperseded() {
        // (a) task re-pointed at another order: the signed completion must
        // not land on that other order via a waybill->task reverse lookup.
        SingleOrder a = seedSingleShippedOrder();
        long bareOrderId = seedBareOrder();
        var resultA = refresh(a, new MutatingGateway(() -> jdbc.update(
                "UPDATE shipping_task SET order_id=? WHERE merchant_id=? AND id=?",
                bareOrderId, merchantId, a.taskId()), signedTracks()));
        assertSupersededUntouched(a, resultA, "task moved to another order");
        assertEquals("SHIPPED/SHIPPED", orderState(bareOrderId),
                "the other order must not be completed by this refresh");
        assertNull(jdbc.queryForObject(
                "SELECT completed_at FROM sales_order WHERE merchant_id=? AND id=?",
                LocalDateTime.class, merchantId, bareOrderId));

        // (b) waybill re-pointed at a task of another order.
        SingleOrder b = seedSingleShippedOrder();
        long bareOrderB = seedBareOrder();
        jdbc.update("""
                INSERT INTO shipping_task(merchant_id,order_id,warehouse_id,status,created_by)
                VALUES(?,?,?,'PICKING',?)
                """, merchantId, bareOrderB, warehouseId, staffId);
        long bareTaskId = id("SELECT id FROM shipping_task WHERE merchant_id=? AND order_id=?",
                merchantId, bareOrderB);
        var resultB = refresh(b, new MutatingGateway(() -> jdbc.update(
                "UPDATE logistics_waybill SET task_id=? WHERE merchant_id=? AND id=?",
                bareTaskId, merchantId, b.waybillId()), signedTracks()));
        assertSupersededUntouched(b, resultB, "waybill moved to another task");
        assertEquals("SHIPPED/SHIPPED", orderState(bareOrderB),
                "the other order must not be completed by this refresh");

        // (c) task tracking number changed under the query.
        SingleOrder c = seedSingleShippedOrder();
        var resultC = refresh(c, new MutatingGateway(() -> jdbc.update(
                "UPDATE shipping_task SET tracking_no='SFCHANGEDTASK' WHERE merchant_id=? AND id=?",
                merchantId, c.taskId()), signedTracks()));
        assertSupersededUntouched(c, resultC, "task tracking changed during query");
        assertEquals("SHIPPED/SHIPPED", orderState(c.orderId()));

        // (d) waybill tracking number changed under the query.
        SingleOrder d = seedSingleShippedOrder();
        var resultD = refresh(d, new MutatingGateway(() -> jdbc.update(
                "UPDATE logistics_waybill SET tracking_no='SFCHANGEDWAYBILL' WHERE merchant_id=? AND id=?",
                merchantId, d.waybillId()), signedTracks()));
        assertSupersededUntouched(d, resultD, "waybill tracking changed during query");
        assertEquals("SHIPPED/SHIPPED", orderState(d.orderId()));
    }

    @Test
    void normalSignedThenCompletedRefreshStillSucceeds() {
        SingleOrder order = seedSingleShippedOrder();
        var first = refresh(order, new MutatingGateway(null, signedTracks()));
        assertEquals("SUCCESS", first.syncStatus());
        assertEquals(2, first.trackCount());
        assertEquals("COMPLETED/SIGNED", orderState(order.orderId()));
        assertEquals("SUCCESS", waybillSyncStatus(order.waybillId()));
        assertTrue(waybillTrackJson(order.waybillId()).contains("已签收"),
                "signed track must be stored");
        LocalDateTime completedAt = jdbc.queryForObject(
                "SELECT completed_at FROM sales_order WHERE merchant_id=? AND id=?",
                LocalDateTime.class, merchantId, order.orderId());
        assertNotNull(completedAt);

        // A completed/signed order keeps a working refresh (rate limit reset
        // by hand instead of waiting 60 seconds).
        jdbc.update("UPDATE logistics_waybill SET sync_at=NULL WHERE merchant_id=? AND id=?",
                merchantId, order.waybillId());
        var second = refresh(order, new MutatingGateway(null, signedTracks()));
        assertEquals("SUCCESS", second.syncStatus(),
                "refresh of an already completed order must still succeed");
        assertEquals("COMPLETED/SIGNED", orderState(order.orderId()));
        assertEquals(completedAt, jdbc.queryForObject(
                "SELECT completed_at FROM sales_order WHERE merchant_id=? AND id=?",
                LocalDateTime.class, merchantId, order.orderId()),
                "completed_at must not move on a repeat refresh");
    }

    @Test
    void failedQueryWriteBackIsGuarded() {
        // State drifted while the provider call then failed: the FAILED
        // write-back must not overwrite the waybill either.
        SingleOrder drifted = seedSingleShippedOrder();
        var driftedResult = refresh(drifted, new MutatingGateway(() -> jdbc.update("""
                UPDATE sales_order SET order_status='REFUNDED',closed_at=NOW(3)
                WHERE merchant_id=? AND id=?
                """, merchantId, drifted.orderId()),
                new IllegalStateException("provider down")));
        assertEquals("FAILED", driftedResult.syncStatus());
        assertEquals("QUERYING", waybillSyncStatus(drifted.waybillId()),
                "FAILED must not be written after the order left the refreshable state");
        assertTrue(waybillTrackJson(drifted.waybillId()).contains("OLD"));

        // No drift: a provider failure still records FAILED as before.
        SingleOrder normal = seedSingleShippedOrder();
        var normalResult = refresh(normal, new MutatingGateway(null,
                new IllegalStateException("provider down")));
        assertEquals("FAILED", normalResult.syncStatus());
        assertEquals("FAILED", waybillSyncStatus(normal.waybillId()),
                "unchanged state must still record the provider failure");
    }
}
