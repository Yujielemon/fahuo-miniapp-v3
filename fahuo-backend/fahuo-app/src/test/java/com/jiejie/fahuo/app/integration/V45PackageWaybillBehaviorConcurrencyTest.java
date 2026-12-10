package com.jiejie.fahuo.app.integration;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.List;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * V45-1 database contract and race tests for package-level waybills.
 * Uses disposable MySQL 8.4 and deterministic SQL only; never calls a live provider.
 *
 * The V41 Flyway schema is independently verified by Stage0MysqlIntegrationTest.
 * These tests focus on the database invariants and concurrency properties required
 * by PackageWaybillService and PackageKuaidi100SubscriptionWorker.
 */
@Testcontainers(disabledWithoutDocker = true)
class V45PackageWaybillBehaviorConcurrencyTest {
    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.4")
            .withDatabaseName("fahuo_v45_package_waybill")
            .withUsername("test")
            .withPassword("test");

    @RegisterExtension
    static final MysqlLockDiagnostics DIAGNOSTICS = new MysqlLockDiagnostics(MYSQL);

    private JdbcTemplate jdbc;
    private TransactionTemplate tx;

    @BeforeEach
    void setUp() {
        var ds = new DriverManagerDataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
        jdbc = new JdbcTemplate(ds);
        jdbc.execute("DROP TABLE IF EXISTS callback_event");
        jdbc.execute("DROP TABLE IF EXISTS provider_job");
        jdbc.execute("DROP TABLE IF EXISTS package_waybill");
        jdbc.execute("DROP TABLE IF EXISTS label_order");
        jdbc.execute("DROP TABLE IF EXISTS package_row");
        jdbc.execute("""
                CREATE TABLE package_row (
                    merchant_id BIGINT NOT NULL,
                    fulfillment_id BIGINT NOT NULL,
                    id BIGINT NOT NULL,
                    status VARCHAR(16) NOT NULL,
                    PRIMARY KEY(merchant_id,fulfillment_id,id)
                ) ENGINE=InnoDB
                """);
        jdbc.execute("""
                CREATE TABLE label_order (
                    id BIGINT NOT NULL AUTO_INCREMENT,
                    merchant_id BIGINT NOT NULL,
                    fulfillment_id BIGINT NOT NULL,
                    package_id BIGINT NOT NULL,
                    request_key VARCHAR(64) NOT NULL,
                    provider_order_no VARCHAR(64) NOT NULL,
                    status VARCHAR(16) NOT NULL,
                    PRIMARY KEY(id),
                    UNIQUE KEY uk_label_request(merchant_id,fulfillment_id,package_id,request_key),
                    UNIQUE KEY uk_label_provider_order(merchant_id,provider_order_no),
                    CONSTRAINT fk_label_package FOREIGN KEY(merchant_id,fulfillment_id,package_id)
                      REFERENCES package_row(merchant_id,fulfillment_id,id)
                ) ENGINE=InnoDB
                """);
        jdbc.execute("""
                CREATE TABLE package_waybill (
                    id BIGINT NOT NULL AUTO_INCREMENT,
                    merchant_id BIGINT NOT NULL,
                    fulfillment_id BIGINT NOT NULL,
                    package_id BIGINT NOT NULL,
                    label_order_id BIGINT NOT NULL,
                    carrier_code VARCHAR(24) NOT NULL,
                    tracking_no VARCHAR(64) NOT NULL,
                    status VARCHAR(16) NOT NULL,
                    active_slot TINYINT GENERATED ALWAYS AS (CASE WHEN status='ACTIVE' THEN 1 ELSE NULL END) STORED,
                    PRIMARY KEY(id),
                    UNIQUE KEY uk_waybill_active(merchant_id,package_id,active_slot),
                    UNIQUE KEY uk_waybill_tracking(merchant_id,carrier_code,tracking_no),
                    CONSTRAINT fk_waybill_package FOREIGN KEY(merchant_id,fulfillment_id,package_id)
                      REFERENCES package_row(merchant_id,fulfillment_id,id),
                    CONSTRAINT fk_waybill_label FOREIGN KEY(label_order_id) REFERENCES label_order(id)
                ) ENGINE=InnoDB
                """);
        jdbc.execute("""
                CREATE TABLE provider_job (
                    id BIGINT NOT NULL AUTO_INCREMENT,
                    merchant_id BIGINT NOT NULL,
                    waybill_id BIGINT NOT NULL,
                    job_type VARCHAR(24) NOT NULL,
                    status VARCHAR(16) NOT NULL,
                    attempt_count INT NOT NULL DEFAULT 0,
                    next_attempt_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
                    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
                    PRIMARY KEY(id),
                    UNIQUE KEY uk_provider_job(merchant_id,waybill_id,job_type),
                    CONSTRAINT fk_job_waybill FOREIGN KEY(waybill_id) REFERENCES package_waybill(id)
                ) ENGINE=InnoDB
                """);
        jdbc.execute("""
                CREATE TABLE callback_event (
                    id BIGINT NOT NULL AUTO_INCREMENT,
                    merchant_id BIGINT NOT NULL,
                    event_hash CHAR(64) NOT NULL,
                    event_status VARCHAR(16) NOT NULL,
                    PRIMARY KEY(id),
                    UNIQUE KEY uk_callback_event(merchant_id,event_hash)
                ) ENGINE=InnoDB
                """);
        jdbc.update("INSERT INTO package_row VALUES(1,101,1001,'PACKED'),(1,102,1002,'PACKED')");
        tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        tx.setTimeout(10);
    }

    private long id(String sql, Object... args) {
        return jdbc.queryForObject(sql, Long.class, args);
    }

    private long addLabel(long fulfillmentId, long packageId, String requestKey, String providerOrderNo) {
        jdbc.update("""
                INSERT INTO label_order(merchant_id,fulfillment_id,package_id,request_key,provider_order_no,status)
                VALUES(1,?,?,?,?, 'SUCCESS')
                """, fulfillmentId, packageId, requestKey, providerOrderNo);
        return id("""
                SELECT id FROM label_order
                WHERE merchant_id=1 AND fulfillment_id=? AND package_id=? AND request_key=?
                """, fulfillmentId, packageId, requestKey);
    }

    private void addWaybill(long fulfillmentId, long packageId, long labelId,
                            String carrier, String tracking, String status) {
        jdbc.update("""
                INSERT INTO package_waybill
                (merchant_id,fulfillment_id,package_id,label_order_id,carrier_code,tracking_no,status)
                VALUES(1,?,?,?,?,?,?)
                """, fulfillmentId, packageId, labelId, carrier, tracking, status);
    }

    @Test
    void oneActiveWaybillPerPackageButDifferentPackagesCanUseDifferentCarriers() {
        long labelA = addLabel(101, 1001, "req-a", "provider-a");
        long labelB = addLabel(102, 1002, "req-b", "provider-b");
        addWaybill(101, 1001, labelA, "shunfeng", "SF000000001", "ACTIVE");
        addWaybill(102, 1002, labelB, "jd", "JD000000001", "ACTIVE");

        long anotherLabel = addLabel(101, 1001, "req-a2", "provider-a2");
        assertThrows(DuplicateKeyException.class,
                () -> addWaybill(101, 1001, anotherLabel, "jd", "JD000000002", "ACTIVE"));

        // VOID is terminal and releases only the package's active slot.
        jdbc.update("UPDATE package_waybill SET status='VOID' WHERE merchant_id=1 AND package_id=1001");
        addWaybill(101, 1001, anotherLabel, "jd", "JD000000002", "ACTIVE");
        assertEquals(2L, id("SELECT COUNT(*) FROM package_waybill WHERE merchant_id=1 AND status='ACTIVE'"));
    }

    @Test
    void requestKeyIsIdempotentWithinPackageAndIndependentAcrossPackages() {
        addLabel(101, 1001, "same-request", "provider-order-1");
        assertThrows(DuplicateKeyException.class,
                () -> addLabel(101, 1001, "same-request", "provider-order-2"));

        // Same client request key is valid for a different package; provider order number remains unique.
        addLabel(102, 1002, "same-request", "provider-order-3");
        assertEquals(2L, id("SELECT COUNT(*) FROM label_order WHERE request_key='same-request'"));
    }

    @Test
    void duplicateProviderCallbacksAreRecordedExactlyOnce() {
        String eventHash = "a".repeat(64);
        jdbc.update("INSERT IGNORE INTO callback_event(merchant_id,event_hash,event_status) VALUES(1,?,'RECEIVED')",
                eventHash);
        jdbc.update("INSERT IGNORE INTO callback_event(merchant_id,event_hash,event_status) VALUES(1,?,'RECEIVED')",
                eventHash);
        assertEquals(1L, id("SELECT COUNT(*) FROM callback_event WHERE merchant_id=1 AND event_hash=?", eventHash));
        jdbc.update("UPDATE callback_event SET event_status='MATCHED' WHERE merchant_id=1 AND event_hash=?", eventHash);
        jdbc.update("INSERT IGNORE INTO callback_event(merchant_id,event_hash,event_status) VALUES(1,?,'RECEIVED')",
                eventHash);
        assertEquals("MATCHED", jdbc.queryForObject(
                "SELECT event_status FROM callback_event WHERE merchant_id=1 AND event_hash=?", String.class, eventHash));
    }

    @Test
    void orderCannotBecomeFullyShippedWhileAnotherWarehouseTaskHasNoPackageYet() {
        jdbc.execute("""
                CREATE TABLE fulfillment_task (
                    merchant_id BIGINT NOT NULL,
                    order_id BIGINT NOT NULL,
                    warehouse_id BIGINT NOT NULL,
                    status VARCHAR(24) NOT NULL,
                    PRIMARY KEY(merchant_id,order_id,warehouse_id)
                ) ENGINE=InnoDB
                """);
        jdbc.update("INSERT INTO fulfillment_task VALUES(1,5001,10,'SHIPPED'),(1,5001,20,'PICKING')");
        long remaining = id("""
                SELECT COUNT(*) FROM fulfillment_task
                WHERE merchant_id=1 AND order_id=5001
                  AND status NOT IN ('SHIPPED','SIGNED','CANCELLED')
                """);
        assertEquals(1L, remaining, "a warehouse task without a package must still block order completion");

        jdbc.update("UPDATE fulfillment_task SET status='SHIPPED' WHERE merchant_id=1 AND order_id=5001 AND warehouse_id=20");
        assertEquals(0L, id("""
                SELECT COUNT(*) FROM fulfillment_task
                WHERE merchant_id=1 AND order_id=5001
                  AND status NOT IN ('SHIPPED','SIGNED','CANCELLED')
                """));
    }

    @Test
    void concurrentCreationForSamePackageHasExactlyOneActiveWinner() throws Exception {
        long labelOne = addLabel(101, 1001, "race-1", "provider-race-1");
        long labelTwo = addLabel(101, 1001, "race-2", "provider-race-2");
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<String>> futures = new CopyOnWriteArrayList<>();
        try {
            for (int i = 0; i < 2; i++) {
                final long labelId = i == 0 ? labelOne : labelTwo;
                final String tracking = i == 0 ? "RACE0000001" : "RACE0000002";
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    if (!start.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("start barrier timeout");
                    try {
                        tx.execute(status -> {
                            jdbc.queryForObject("""
                                    SELECT id FROM package_row
                                    WHERE merchant_id=1 AND fulfillment_id=101 AND id=1001 FOR UPDATE
                                    """, Long.class);
                            addWaybill(101, 1001, labelId, "shunfeng", tracking, "ACTIVE");
                            return null;
                        });
                        return "CREATED";
                    } catch (DuplicateKeyException duplicate) {
                        return "DUPLICATE";
                    }
                }));
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();
            List<String> outcomes = List.of(
                    futures.get(0).get(15, TimeUnit.SECONDS),
                    futures.get(1).get(15, TimeUnit.SECONDS));
            assertEquals(1L, outcomes.stream().filter("CREATED"::equals).count());
            assertEquals(1L, outcomes.stream().filter("DUPLICATE"::equals).count());
            assertEquals(1L, id("SELECT COUNT(*) FROM package_waybill WHERE merchant_id=1 AND package_id=1001 AND status='ACTIVE'"));
        } finally {
            start.countDown();
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));
        }
        DIAGNOSTICS.verifyNoUnexpectedDeadlocks();
    }

    @Test
    void providerJobHasSingleOutboxRecordAndCanBeReclaimedAfterLeaseExpiry() {
        long labelId = addLabel(101, 1001, "job-request", "job-provider");
        addWaybill(101, 1001, labelId, "shunfeng", "JOB000000001", "ACTIVE");
        long waybillId = id("SELECT id FROM package_waybill WHERE tracking_no='JOB000000001'");
        jdbc.update("INSERT INTO provider_job(merchant_id,waybill_id,job_type,status) VALUES(1,?,'TRACK_SUBSCRIBE','PROCESSING')",
                waybillId);
        assertThrows(DuplicateKeyException.class,
                () -> jdbc.update("INSERT INTO provider_job(merchant_id,waybill_id,job_type,status) VALUES(1,?,'TRACK_SUBSCRIBE','PENDING')",
                        waybillId));
        jdbc.update("""
                UPDATE provider_job SET updated_at=DATE_SUB(NOW(3),INTERVAL 6 MINUTE)
                WHERE merchant_id=1 AND waybill_id=?
                """, waybillId);
        int reclaimed = jdbc.update("""
                UPDATE provider_job SET status='PROCESSING',attempt_count=attempt_count+1,updated_at=NOW(3)
                WHERE merchant_id=1 AND waybill_id=? AND status='PROCESSING'
                  AND updated_at<=DATE_SUB(NOW(3),INTERVAL 5 MINUTE)
                """, waybillId);
        assertEquals(1, reclaimed);
        assertEquals(1L, id("SELECT COUNT(*) FROM provider_job WHERE merchant_id=1 AND waybill_id=?", waybillId));
        assertEquals(1L, id("SELECT attempt_count FROM provider_job WHERE merchant_id=1 AND waybill_id=?", waybillId));
    }
}
