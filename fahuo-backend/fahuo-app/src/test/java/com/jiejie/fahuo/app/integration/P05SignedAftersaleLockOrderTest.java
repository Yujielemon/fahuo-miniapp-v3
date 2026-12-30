package com.jiejie.fahuo.app.integration;

import com.jiejie.fahuo.app.logistics.Kuaidi100LogisticsGateway;
import com.jiejie.fahuo.app.service.AdminAftersaleService;
import com.jiejie.fahuo.app.service.AdminLogisticsService;
import com.jiejie.fahuo.app.service.ConsumerLogisticsService;
import com.jiejie.fahuo.app.service.PackageSignedAggregator;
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
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * P0-5: unified lock order for signed-logistics vs aftersale/cancel paths.
 *
 * Canonical order: sales_order main row first (merchant fence +
 * uk_sales_order_merchant_no via SalesOrderLock), then shipping/fulfillment
 * task, then package/waybill rows in stable primary-key order. External
 * provider queries stay outside any transaction.
 *
 * The two probe tests are deterministic: a blocker transaction holds the
 * order row (as aftersale/cancel do first), the signed path is started, and
 * a third connection probes the waybill row with FOR UPDATE NOWAIT. Before
 * the fix the SINGLE callback and the consumer refresh updated/locked the
 * waybill before the order, so the probe failed while they waited for the
 * order row -- the exact inversion that deadlocks against an order-first
 * path that next locks task/waybill. After the fix they wait on the order
 * row holding no waybill lock, so the probe succeeds.
 *
 * Real MySQL 8.4 via Testcontainers; provider boundaries are faked.
 */
@Testcontainers
class P05SignedAftersaleLockOrderTest {
    private static final String MERCHANT_CODE = "p05-it";
    private static final int ROUNDS = 8;

    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.4")
            .withDatabaseName("fahuo_p05_lock_order_it")
            .withUsername("test")
            .withPassword("test")
            .withEnv("MYSQL_ROOT_HOST", "%");

    @RegisterExtension
    static final MysqlLockDiagnostics DIAGNOSTICS = new MysqlLockDiagnostics(MYSQL);

    private JdbcTemplate jdbc;
    private DataSourceTransactionManager tm;
    private AdminLogisticsService adminLogistics;
    private ConsumerLogisticsService consumerLogistics;
    private AdminAftersaleService aftersale;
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
        tm = new DataSourceTransactionManager(dataSource);
        OperationLogService logs = new OperationLogService(jdbc);
        aftersale = new AdminAftersaleService(jdbc, tm, logs);
        adminLogistics = new AdminLogisticsService(jdbc, tm, null, logs, null,
                new PackageSignedAggregator(jdbc), aftersale);
        consumerLogistics = new ConsumerLogisticsService(jdbc, tm, null, aftersale, null);
        seedMerchant();
    }

    private void seedMerchant() {
        jdbc.update("INSERT INTO sys_merchant(merchant_code,merchant_name,status) VALUES(?,?,1)",
                MERCHANT_CODE, "P0-5 测试商家");
        merchantId = id("SELECT id FROM sys_merchant WHERE merchant_code=?", MERCHANT_CODE);
        jdbc.update("""
                INSERT INTO sys_staff(merchant_id,username,password_hash,display_name,status,
                    failed_login_count,password_changed_at)
                VALUES(?,'p05-it-admin','test-only-hash','P0-5 测试管理员',1,0,NOW(3))
                """, merchantId);
        staffId = id("SELECT id FROM sys_staff WHERE merchant_id=?", merchantId);
        jdbc.update("""
                INSERT INTO customer(merchant_id,customer_no,wx_openid,display_name,status)
                VALUES(?,'P05IT-OWNER','p05-it-owner','订单主人',1)
                """, merchantId);
        long ownerId = id("SELECT id FROM customer WHERE merchant_id=?", merchantId);
        owner = new ConsumerPrincipal(ownerId, merchantId, "订单主人");
        jdbc.update("""
                INSERT INTO warehouse(merchant_id,warehouse_code,warehouse_name,status,is_default,sort_order)
                VALUES(?,'P05IT-WH','测试仓',1,1,0)
                """, merchantId);
        warehouseId = id("SELECT id FROM warehouse WHERE merchant_id=?", merchantId);
        jdbc.update("""
                INSERT INTO logistics_carrier_account(merchant_id,warehouse_id,carrier_code,account_name,
                    credentials_ciphertext,enabled,created_by,updated_by)
                VALUES(?,?,'shunfeng','P05-IT-SF','test-ciphertext',1,?,?)
                """, merchantId, warehouseId, staffId, staffId);
    }

    private record SingleOrder(String orderNo, long orderId, long waybillId, String trackingNo) {}

    private SingleOrder seedSingleShippedOrder() {
        int n = serial.incrementAndGet();
        String orderNo = "P05SINGLE" + n;
        String tracking = "SFP05SINGLE" + n;
        jdbc.update("""
                INSERT INTO sales_order(merchant_id,order_no,customer_id,address_id,warehouse_id,
                    fulfillment_mode,idempotency_key,order_status,payment_status,fulfillment_status,
                    item_amount,shipping_fee,payable_amount,paid_amount,recipient_name_snapshot,
                    recipient_phone_snapshot,address_snapshot,created_at,payment_deadline_at,paid_at)
                VALUES(?,?,?,0,?,'SINGLE',?,'SHIPPED','PAID','SHIPPED',
                    90.00,10.00,100.00,100.00,'张三','13800138000',
                    CAST('{"province":"北京市","city":"北京市","district":"朝阳区","detailAddress":"望京街1号"}' AS JSON),
                    NOW(3),DATE_ADD(NOW(3),INTERVAL 15 MINUTE),NOW(3))
                """, merchantId, orderNo, owner.customerId(), warehouseId, "p05-single-" + n);
        long orderId = id("SELECT id FROM sales_order WHERE merchant_id=? AND order_no=?",
                merchantId, orderNo);
        seedPayment(orderId, n);
        jdbc.update("""
                INSERT INTO shipping_task(merchant_id,order_id,warehouse_id,status,carrier_code,
                    tracking_no,created_by,shipped_by,shipped_at)
                VALUES(?,?,?,'SHIPPED','shunfeng',?,?,?,NOW(3))
                """, merchantId, orderId, warehouseId, tracking, staffId, staffId);
        long taskId = id("SELECT id FROM shipping_task WHERE merchant_id=? AND order_id=?",
                merchantId, orderId);
        jdbc.update("""
                INSERT INTO logistics_waybill(merchant_id,task_id,provider,provider_order_no,
                    carrier_code,tracking_no,status,created_by)
                VALUES(?,?,'EXTERNAL',?,'shunfeng',?,'ACTIVE',?)
                """, merchantId, taskId, orderNo, tracking, staffId);
        long waybillId = id("SELECT id FROM logistics_waybill WHERE merchant_id=? AND task_id=?",
                merchantId, taskId);
        return new SingleOrder(orderNo, orderId, waybillId, tracking);
    }

    private record MultiOrder(String orderNo, long orderId, long fulfillmentId,
                              List<Long> packageIds, List<String> trackingNos) {}

    private MultiOrder seedMultiShippedOrder(int packages) {
        int n = serial.incrementAndGet();
        String orderNo = "P05MULTI" + n;
        jdbc.update("""
                INSERT INTO sales_order(merchant_id,order_no,customer_id,address_id,warehouse_id,
                    fulfillment_mode,idempotency_key,order_status,payment_status,fulfillment_status,
                    item_amount,shipping_fee,payable_amount,paid_amount,recipient_name_snapshot,
                    recipient_phone_snapshot,address_snapshot,created_at,payment_deadline_at,paid_at)
                VALUES(?,?,?,0,?,'MULTI',?,'SHIPPED','PAID','SHIPPED',
                    90.00,10.00,100.00,100.00,'张三','13800138000',
                    CAST('{"province":"北京市","city":"北京市","district":"朝阳区","detailAddress":"望京街1号"}' AS JSON),
                    NOW(3),DATE_ADD(NOW(3),INTERVAL 15 MINUTE),NOW(3))
                """, merchantId, orderNo, owner.customerId(), warehouseId, "p05-multi-" + n);
        long orderId = id("SELECT id FROM sales_order WHERE merchant_id=? AND order_no=?",
                merchantId, orderNo);
        seedPayment(orderId, 1000 + n);
        jdbc.update("INSERT INTO order_fulfillment(merchant_id,order_id,warehouse_id,status) VALUES(?,?,?,'SHIPPED')",
                merchantId, orderId, warehouseId);
        long fulfillmentId = id("SELECT id FROM order_fulfillment WHERE merchant_id=? AND order_id=?",
                merchantId, orderId);
        long accountId = id("SELECT id FROM logistics_carrier_account WHERE merchant_id=?", merchantId);
        List<Long> packageIds = new ArrayList<>();
        List<String> trackings = new ArrayList<>();
        for (int i = 0; i < packages; i++) {
            String packageNo = "P05IT-PKG-" + n + "-" + i;
            String tracking = "SFP05MULTI" + n + "P" + i;
            jdbc.update("""
                    INSERT INTO logistics_package(merchant_id,fulfillment_id,order_id,warehouse_id,
                        package_no,request_key,selection_mode,status)
                    VALUES(?,?,?,?,?,?,'AUTO','SHIPPED')
                    """, merchantId, fulfillmentId, orderId, warehouseId, packageNo,
                    "p05-package-" + n + "-" + i);
            long packageId = id("SELECT id FROM logistics_package WHERE merchant_id=? AND package_no=?",
                    merchantId, packageNo);
            jdbc.update("""
                    INSERT INTO logistics_package_label_order(merchant_id,fulfillment_id,package_id,request_key,
                        provider_order_no,carrier_code,account_id,status,tracking_no,created_by)
                    VALUES(?,?,?,?,?,'shunfeng',?,'SUCCESS',?,?)
                    """, merchantId, fulfillmentId, packageId, "p05-label-" + n + "-" + i,
                    "P05IT-LABEL-" + n + "-" + i, accountId, tracking, staffId);
            long labelOrderId = id("SELECT id FROM logistics_package_label_order WHERE merchant_id=? AND package_id=?",
                    merchantId, packageId);
            jdbc.update("""
                    INSERT INTO logistics_package_waybill(merchant_id,fulfillment_id,package_id,label_order_id,
                        provider_order_no,account_id,carrier_code,tracking_no,status,created_by,
                        shipped_by,shipped_at)
                    VALUES(?,?,?,?,?,?,'shunfeng',?,'ACTIVE',?,?,NOW(3))
                    """, merchantId, fulfillmentId, packageId, labelOrderId,
                    "P05IT-LABEL-" + n + "-" + i, accountId, tracking, staffId, staffId);
            packageIds.add(packageId);
            trackings.add(tracking);
        }
        return new MultiOrder(orderNo, orderId, fulfillmentId, packageIds, trackings);
    }

    private void seedPayment(long orderId, int n) {
        jdbc.update("""
                INSERT INTO payment_transaction(merchant_id,order_id,customer_id,payment_channel,
                    attempt_no,out_trade_no,transaction_id,amount,currency,status,success_time)
                VALUES(?,?,?,'WECHAT',1,?,?,100.00,'CNY','SUCCESS',NOW(3))
                """, merchantId, orderId, owner.customerId(),
                String.format("P05TRADE%024d", n), String.format("P05TXN%026d", n));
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

    private static Kuaidi100LogisticsGateway.CallbackPayload signedPayload(String trackingNo) {
        long now = Instant.now().getEpochSecond();
        return new Kuaidi100LogisticsGateway.CallbackPayload("shunfeng", trackingNo, List.of(
                new WechatLogisticsGateway.Track(now, 1, "已揽收"),
                new WechatLogisticsGateway.Track(now + 60, 300003, "已签收")));
    }

    private static Kuaidi100LogisticsGateway signedGateway() {
        return new Kuaidi100LogisticsGateway() {
            @Override public boolean enabled() { return true; }
            @Override public boolean subscriptionEnabled() { return true; }
            @Override public boolean callbackEnabled() { return true; }
            @Override public List<WechatLogisticsGateway.Track> query(
                    String carrierCode, String trackingNo, String recipientPhone) {
                long now = Instant.now().getEpochSecond();
                return List.of(new WechatLogisticsGateway.Track(now, 1, "已揽收"),
                        new WechatLogisticsGateway.Track(now + 60, 300003, "已签收"));
            }
            @Override public void subscribe(String c, String t, String p, String a) {
                throw new UnsupportedOperationException();
            }
            @Override public boolean verifyCallbackSign(String rawParam, String sign) { return true; }
            @Override public CallbackPayload parseCallback(String rawParam) {
                throw new UnsupportedOperationException();
            }
        };
    }

    /** Holds the order row lock in its own transaction until released. */
    private final class OrderBlocker implements AutoCloseable {
        private final CountDownLatch locked = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);
        private final Thread thread;

        OrderBlocker(long orderId) {
            TransactionTemplate tx = new TransactionTemplate(tm);
            thread = new Thread(() -> tx.executeWithoutResult(status -> {
                jdbc.query("SELECT id FROM sales_order WHERE merchant_id=? AND id=? FOR UPDATE",
                        r -> r.next() ? r.getLong(1) : null, merchantId, orderId);
                locked.countDown();
                try {
                    if (!release.await(30, TimeUnit.SECONDS))
                        throw new IllegalStateException("blocker release timeout");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                }
            }), "p05-order-blocker");
            thread.start();
        }

        void awaitLocked() throws Exception {
            assertTrue(locked.await(10, TimeUnit.SECONDS), "blocker must hold the order row");
        }

        @Override public void close() throws Exception {
            release.countDown();
            thread.join(30_000);
            assertFalse(thread.isAlive(), "blocker transaction must finish");
        }
    }

    private void assertWaybillProbeFree(long waybillId, String path) {
        // A fresh connection must be able to lock the waybill row NOWAIT:
        // the signed path waiting on the order row must not already hold it.
        TransactionTemplate tx = new TransactionTemplate(tm);
        tx.executeWithoutResult(status -> {
            Long locked = jdbc.query(
                    "SELECT id FROM logistics_waybill WHERE merchant_id=? AND id=? FOR UPDATE NOWAIT",
                    r -> r.next() ? r.getLong(1) : null, merchantId, waybillId);
            assertEquals(waybillId, locked, path + " must not hold the waybill lock before the order lock");
        });
    }

    @Test
    void singleCallbackWaitsOnOrderBeforeLockingWaybill() throws Exception {
        SingleOrder order = seedSingleShippedOrder();
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try (OrderBlocker blocker = new OrderBlocker(order.orderId())) {
            blocker.awaitLocked();
            Future<Boolean> callback = pool.submit(() ->
                    adminLogistics.applyKuaidi100Callback(MERCHANT_CODE, signedPayload(order.trackingNo())));
            Thread.sleep(1500);
            assertFalse(callback.isDone(), "callback must wait for the order row lock");
            assertWaybillProbeFree(order.waybillId(), "SINGLE track callback");
            blocker.close();
            assertTrue(callback.get(30, TimeUnit.SECONDS), "callback applies after order lock release");
        } finally {
            pool.shutdownNow();
        }
        assertEquals("COMPLETED/SIGNED", orderState(order.orderId()));
    }

    @Test
    void consumerRefreshWaitsOnOrderBeforeLockingWaybill() throws Exception {
        SingleOrder order = seedSingleShippedOrder();
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try (OrderBlocker blocker = new OrderBlocker(order.orderId())) {
            blocker.awaitLocked();
            Future<ConsumerLogisticsService.SyncResult> refresh = pool.submit(() ->
                    consumerLogistics.refresh(owner, order.orderNo(), null, signedGateway(), MERCHANT_CODE));
            Thread.sleep(1500);
            assertFalse(refresh.isDone(), "consumer refresh must wait for the order row lock");
            assertWaybillProbeFree(order.waybillId(), "consumer SINGLE refresh");
            blocker.close();
            assertEquals("SUCCESS", refresh.get(30, TimeUnit.SECONDS).syncStatus());
        } finally {
            pool.shutdownNow();
        }
        assertEquals("COMPLETED/SIGNED", orderState(order.orderId()));
    }

    private record Outcome<T>(T value, Throwable error) {}

    private <T> List<Outcome<T>> race(List<Callable<T>> tasks) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(tasks.size());
        try {
            CyclicBarrier barrier = new CyclicBarrier(tasks.size());
            List<Future<Outcome<T>>> futures = new ArrayList<>();
            for (Callable<T> task : tasks) {
                futures.add(pool.submit(() -> {
                    try {
                        barrier.await(10, TimeUnit.SECONDS);
                        return new Outcome<>(task.call(), null);
                    } catch (Throwable e) {
                        return new Outcome<>(null, e);
                    }
                }));
            }
            List<Outcome<T>> results = new ArrayList<>();
            for (Future<Outcome<T>> future : futures)
                results.add(future.get(60, TimeUnit.SECONDS));
            return results;
        } finally {
            pool.shutdownNow();
        }
    }

    private void assertNoDeadlock(List<? extends Outcome<?>> outcomes, String scenario) {
        for (Outcome<?> outcome : outcomes) {
            Throwable e = outcome.error();
            if (e == null) continue;
            StringBuilder chain = new StringBuilder();
            for (Throwable t = e; t != null; t = t.getCause())
                chain.append(t.getClass().getName()).append(": ").append(t.getMessage()).append(" | ");
            String text = chain.toString();
            assertFalse(text.contains("Deadlock") || text.contains("Lock wait timeout")
                            || text.contains("CannotAcquireLock") || text.contains("DeadlockLoser"),
                    scenario + " must not deadlock or time out on locks: " + text);
        }
    }

    @Test
    void signedCallbackRacingAftersaleSubmitNeverDeadlocksOrDoubleCompletes() throws Exception {
        for (int round = 0; round < ROUNDS; round++) {
            SingleOrder order = seedSingleShippedOrder();
            List<Outcome<Object>> outcomes = race(List.of(
                    () -> adminLogistics.applyKuaidi100Callback(MERCHANT_CODE, signedPayload(order.trackingNo())),
                    () -> aftersale.submit(owner, order.orderNo(), "签收与售后并发测试")));
            assertNoDeadlock(outcomes, "signed callback vs aftersale submit round " + round);
            assertNull(outcomes.get(0).error(), "callback must succeed: " + outcomes.get(0).error());
            assertEquals(Boolean.TRUE, outcomes.get(0).value());
            assertNull(outcomes.get(1).error(), "aftersale submit must succeed: " + outcomes.get(1).error());
            assertEquals("COMPLETED/SIGNED", orderState(order.orderId()), "round " + round);
            assertEquals(1L, jdbc.queryForObject(
                    "SELECT COUNT(*) FROM aftersale_case WHERE merchant_id=? AND order_id=?",
                    Long.class, merchantId, order.orderId()), "exactly one aftersale case, round " + round);
            assertNotNull(jdbc.queryForObject(
                    "SELECT completed_at FROM sales_order WHERE merchant_id=? AND id=?",
                    java.time.LocalDateTime.class, merchantId, order.orderId()));
        }
    }

    @Test
    void consumerSignedRefreshRacingAftersaleSubmitNeverDeadlocks() throws Exception {
        for (int round = 0; round < ROUNDS; round++) {
            SingleOrder order = seedSingleShippedOrder();
            List<Outcome<Object>> outcomes = race(List.of(
                    () -> consumerLogistics.refresh(owner, order.orderNo(), null, signedGateway(), MERCHANT_CODE),
                    () -> aftersale.submit(owner, order.orderNo(), "消费者刷新与售后并发测试")));
            assertNoDeadlock(outcomes, "consumer refresh vs aftersale submit round " + round);
            assertNull(outcomes.get(0).error(), "refresh must succeed: " + outcomes.get(0).error());
            assertNull(outcomes.get(1).error(), "aftersale submit must succeed: " + outcomes.get(1).error());
            assertEquals("COMPLETED/SIGNED", orderState(order.orderId()), "round " + round);
            assertEquals(1L, jdbc.queryForObject(
                    "SELECT COUNT(*) FROM aftersale_case WHERE merchant_id=? AND order_id=?",
                    Long.class, merchantId, order.orderId()));
        }
    }

    @Test
    void twoPackagesSignedConcurrentlyCompleteOrderExactlyOnce() throws Exception {
        for (int round = 0; round < ROUNDS; round++) {
            MultiOrder order = seedMultiShippedOrder(2);
            List<Outcome<Object>> outcomes = race(List.of(
                    () -> adminLogistics.applyKuaidi100Callback(MERCHANT_CODE,
                            signedPayload(order.trackingNos().get(0))),
                    () -> adminLogistics.applyKuaidi100Callback(MERCHANT_CODE,
                            signedPayload(order.trackingNos().get(1)))));
            assertNoDeadlock(outcomes, "two-package signed round " + round);
            assertNull(outcomes.get(0).error(), "package 0 callback: " + outcomes.get(0).error());
            assertNull(outcomes.get(1).error(), "package 1 callback: " + outcomes.get(1).error());
            assertEquals(Boolean.TRUE, outcomes.get(0).value());
            assertEquals(Boolean.TRUE, outcomes.get(1).value());
            assertEquals("COMPLETED/SIGNED", orderState(order.orderId()), "round " + round);
            assertEquals(2L, jdbc.queryForObject(
                    "SELECT COUNT(*) FROM logistics_package WHERE merchant_id=? AND order_id=? AND status='SIGNED'",
                    Long.class, merchantId, order.orderId()));
            assertEquals("SIGNED", jdbc.queryForObject(
                    "SELECT status FROM order_fulfillment WHERE merchant_id=? AND id=?",
                    String.class, merchantId, order.fulfillmentId()));
        }
    }

    @Test
    void oneOfTwoPackagesSignedDoesNotCompleteOrderEarly() {
        MultiOrder order = seedMultiShippedOrder(2);
        assertTrue(adminLogistics.applyKuaidi100Callback(MERCHANT_CODE,
                signedPayload(order.trackingNos().get(0))));
        assertNotEquals("COMPLETED/SIGNED", orderState(order.orderId()),
                "order must not complete before every package is signed");
        assertEquals("PARTIALLY_SIGNED", jdbc.queryForObject(
                "SELECT status FROM order_fulfillment WHERE merchant_id=? AND id=?",
                String.class, merchantId, order.fulfillmentId()));
        assertTrue(adminLogistics.applyKuaidi100Callback(MERCHANT_CODE,
                signedPayload(order.trackingNos().get(1))));
        assertEquals("COMPLETED/SIGNED", orderState(order.orderId()));
    }

    @Test
    void duplicateAndLateSignedCallbacksAreIdempotent() throws Exception {
        SingleOrder order = seedSingleShippedOrder();
        var payload = signedPayload(order.trackingNo());
        List<Outcome<Object>> outcomes = race(List.of(
                () -> adminLogistics.applyKuaidi100Callback(MERCHANT_CODE, payload),
                () -> adminLogistics.applyKuaidi100Callback(MERCHANT_CODE, payload)));
        assertNoDeadlock(outcomes, "duplicate signed callback");
        assertNull(outcomes.get(0).error(), "duplicate callback 0: " + outcomes.get(0).error());
        assertNull(outcomes.get(1).error(), "duplicate callback 1: " + outcomes.get(1).error());
        assertEquals("COMPLETED/SIGNED", orderState(order.orderId()));
        java.time.LocalDateTime completedAt = jdbc.queryForObject(
                "SELECT completed_at FROM sales_order WHERE merchant_id=? AND id=?",
                java.time.LocalDateTime.class, merchantId, order.orderId());
        assertNotNull(completedAt);
        // Sequential redelivery of the same payload and a late, different
        // signed observation must neither fail nor move completed_at.
        assertTrue(adminLogistics.applyKuaidi100Callback(MERCHANT_CODE, payload));
        long later = Instant.now().getEpochSecond() + 3600;
        assertTrue(adminLogistics.applyKuaidi100Callback(MERCHANT_CODE,
                new Kuaidi100LogisticsGateway.CallbackPayload("shunfeng", order.trackingNo(), List.of(
                        new WechatLogisticsGateway.Track(later, 300003, "已签收（晚到）")))));
        assertEquals("COMPLETED/SIGNED", orderState(order.orderId()));
        assertEquals(completedAt, jdbc.queryForObject(
                "SELECT completed_at FROM sales_order WHERE merchant_id=? AND id=?",
                java.time.LocalDateTime.class, merchantId, order.orderId()),
                "completed_at must be written exactly once");
        assertEquals(2L, jdbc.queryForObject(
                "SELECT COUNT(*) FROM logistics_callback_event WHERE merchant_id=? AND tracking_no=? AND event_status='MATCHED'",
                Long.class, merchantId, order.trackingNo()),
                "duplicate payload deduped to one event; the distinct late payload is the second");
    }

    @Test
    void lateSignedCallbackDoesNotResurrectCancelledOrder() {
        SingleOrder order = seedSingleShippedOrder();
        jdbc.update("""
                UPDATE sales_order SET order_status='CLOSED',fulfillment_status='CANCELLED',
                    closed_at=NOW(3) WHERE merchant_id=? AND id=?
                """, merchantId, order.orderId());
        // Track data is still accepted, but the cancelled order state wins.
        assertTrue(adminLogistics.applyKuaidi100Callback(MERCHANT_CODE, signedPayload(order.trackingNo())));
        assertEquals("CLOSED/CANCELLED", orderState(order.orderId()),
                "late signed track must not overwrite a cancelled order");
        assertNull(jdbc.queryForObject(
                "SELECT completed_at FROM sales_order WHERE merchant_id=? AND id=?",
                java.time.LocalDateTime.class, merchantId, order.orderId()));
    }
}
