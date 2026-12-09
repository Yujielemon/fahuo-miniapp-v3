package com.jiejie.fahuo.app.integration;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import javax.sql.DataSource;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * MySQL 8.4 contract tests for the V41 package/waybill transaction protocol.
 *
 * These tests deliberately use isolated v41_test_* tables. They exercise real
 * InnoDB row locks, unique indexes, generated columns, commit/rollback and
 * recovery semantics without depending on a live Kuaidi100 account.
 *
 * They are contract tests, not a claim that every production service path is
 * already wired to this protocol. Production-service wiring is verified in
 * the follow-up V41-2 regression suite.
 */
@Testcontainers(disabledWithoutDocker = true)
class V41DatabaseConcurrencyContractTest {
    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.4")
            .withDatabaseName("fahuo_v41_contract")
            .withUsername("test")
            .withPassword("test");

    private JdbcTemplate jdbc;
    private TransactionTemplate tx;

    @BeforeEach
    void resetDatabase() {
        DataSource ds = new DriverManagerDataSource(
                MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
        jdbc = new JdbcTemplate(ds);
        tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        jdbc.execute("SET FOREIGN_KEY_CHECKS=0");
        for (String table : List.of("v41_test_callback", "v41_test_print_attempt",
                "v41_test_waybill", "v41_test_label_order", "v41_test_package_item",
                "v41_test_allocation", "v41_test_package", "v41_test_fulfillment",
                "v41_test_order")) {
            jdbc.execute("DROP TABLE IF EXISTS " + table);
        }
        jdbc.execute("SET FOREIGN_KEY_CHECKS=1");
        jdbc.execute("""
                CREATE TABLE v41_test_order (
                  id BIGINT PRIMARY KEY,
                  fulfillment_status VARCHAR(24) NOT NULL
                ) ENGINE=InnoDB
                """);
        jdbc.execute("""
                CREATE TABLE v41_test_fulfillment (
                  id BIGINT PRIMARY KEY,
                  order_id BIGINT NOT NULL,
                  status VARCHAR(24) NOT NULL,
                  UNIQUE KEY uk_test_fulfillment_order(order_id,id),
                  CONSTRAINT fk_test_fulfillment_order FOREIGN KEY(order_id)
                    REFERENCES v41_test_order(id)
                ) ENGINE=InnoDB
                """);
        jdbc.execute("""
                CREATE TABLE v41_test_package (
                  id BIGINT PRIMARY KEY,
                  fulfillment_id BIGINT NOT NULL,
                  status VARCHAR(16) NOT NULL,
                  cancel_status VARCHAR(16) NOT NULL DEFAULT 'NONE',
                  print_status VARCHAR(16) NOT NULL DEFAULT 'SUCCESS',
                  current_print_attempt_id BIGINT NULL,
                  CONSTRAINT fk_test_package_fulfillment FOREIGN KEY(fulfillment_id)
                    REFERENCES v41_test_fulfillment(id)
                ) ENGINE=InnoDB
                """);
        jdbc.execute("""
                CREATE TABLE v41_test_allocation (
                  fulfillment_id BIGINT NOT NULL,
                  item_id BIGINT NOT NULL,
                  quantity BIGINT NOT NULL,
                  PRIMARY KEY(fulfillment_id,item_id)
                ) ENGINE=InnoDB
                """);
        jdbc.execute("""
                CREATE TABLE v41_test_package_item (
                  fulfillment_id BIGINT NOT NULL,
                  package_id BIGINT NOT NULL,
                  item_id BIGINT NOT NULL,
                  quantity BIGINT NOT NULL CHECK(quantity>0),
                  PRIMARY KEY(package_id,item_id),
                  CONSTRAINT fk_test_package_item_package FOREIGN KEY(package_id)
                    REFERENCES v41_test_package(id)
                ) ENGINE=InnoDB
                """);
        jdbc.execute("""
                CREATE TABLE v41_test_label_order (
                  id BIGINT AUTO_INCREMENT PRIMARY KEY,
                  package_id BIGINT NOT NULL,
                  request_key VARCHAR(64) NOT NULL,
                  provider_order_id VARCHAR(128) NOT NULL,
                  status VARCHAR(16) NOT NULL,
                  request_ciphertext MEDIUMTEXT NULL,
                  pending_package_id BIGINT GENERATED ALWAYS AS
                    (CASE WHEN status IN ('PENDING','UNKNOWN') THEN package_id ELSE NULL END) STORED,
                  UNIQUE KEY uk_test_label_request(request_key),
                  UNIQUE KEY uk_test_label_pending_package(pending_package_id),
                  UNIQUE KEY uk_test_label_provider_order(provider_order_id),
                  CONSTRAINT fk_test_label_package FOREIGN KEY(package_id)
                    REFERENCES v41_test_package(id)
                ) ENGINE=InnoDB
                """);
        jdbc.execute("""
                CREATE TABLE v41_test_waybill (
                  id BIGINT AUTO_INCREMENT PRIMARY KEY,
                  package_id BIGINT NOT NULL,
                  provider_order_id VARCHAR(128) NOT NULL,
                  carrier_code VARCHAR(24) NOT NULL,
                  tracking_no VARCHAR(64) NOT NULL,
                  status VARCHAR(16) NOT NULL,
                  cancel_status VARCHAR(16) NOT NULL DEFAULT 'NONE',
                  print_status VARCHAR(16) NOT NULL DEFAULT 'SUCCESS',
                  current_print_attempt_id BIGINT NULL,
                  active_package_id BIGINT GENERATED ALWAYS AS
                    (CASE WHEN status='ACTIVE' THEN package_id ELSE NULL END) STORED,
                  UNIQUE KEY uk_test_active_package(active_package_id),
                  UNIQUE KEY uk_test_tracking(carrier_code,tracking_no),
                  UNIQUE KEY uk_test_provider_order(provider_order_id),
                  CONSTRAINT fk_test_waybill_package FOREIGN KEY(package_id)
                    REFERENCES v41_test_package(id)
                ) ENGINE=InnoDB
                """);
        jdbc.execute("""
                CREATE TABLE v41_test_print_attempt (
                  id BIGINT AUTO_INCREMENT PRIMARY KEY,
                  waybill_id BIGINT NOT NULL,
                  attempt_key VARCHAR(64) NOT NULL,
                  provider_task_id VARCHAR(64) NOT NULL,
                  status VARCHAR(16) NOT NULL,
                  UNIQUE KEY uk_test_print_attempt(attempt_key),
                  UNIQUE KEY uk_test_print_provider_task(provider_task_id),
                  CONSTRAINT fk_test_print_waybill FOREIGN KEY(waybill_id)
                    REFERENCES v41_test_waybill(id)
                ) ENGINE=InnoDB
                """);
        jdbc.execute("""
                CREATE TABLE v41_test_callback (
                  event_hash CHAR(64) PRIMARY KEY,
                  provider_task_id VARCHAR(64) NOT NULL,
                  event_status VARCHAR(16) NOT NULL
                ) ENGINE=InnoDB
                """);
        jdbc.update("INSERT INTO v41_test_order(id,fulfillment_status) VALUES(1,'PACKED')");
        jdbc.update("INSERT INTO v41_test_fulfillment(id,order_id,status) VALUES(10,1,'PACKED')");
        jdbc.update("INSERT INTO v41_test_package(id,fulfillment_id,status) VALUES(101,10,'PACKED'),(102,10,'PACKED')");
        jdbc.update("INSERT INTO v41_test_allocation(fulfillment_id,item_id,quantity) VALUES(10,501,5)");
    }

    @Test
    void bT01ConcurrentLabelRequestsForOnePackageCreateOnlyOnePendingAttempt() throws Exception {
        CountDownLatch firstHasLock = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<Boolean> first = pool.submit(() -> tx.execute(s -> {
                jdbc.queryForObject("SELECT id FROM v41_test_package WHERE id=101 FOR UPDATE", Long.class);
                jdbc.update("""
                        INSERT INTO v41_test_label_order(package_id,request_key,provider_order_id,status,request_ciphertext)
                        VALUES(101,'request-first','provider-first','PENDING','ciphertext')
                        """);
                firstHasLock.countDown();
                await(releaseFirst);
                return true;
            }));
            assertTrue(firstHasLock.await(5, TimeUnit.SECONDS));
            Future<Boolean> second = pool.submit(() -> tx.execute(s -> {
                jdbc.queryForObject("SELECT id FROM v41_test_package WHERE id=101 FOR UPDATE", Long.class);
                Integer pending = jdbc.queryForObject("""
                        SELECT COUNT(*) FROM v41_test_label_order
                        WHERE package_id=101 AND status IN ('PENDING','UNKNOWN')
                        """, Integer.class);
                if (pending != null && pending > 0) return false;
                jdbc.update("""
                        INSERT INTO v41_test_label_order(package_id,request_key,provider_order_id,status,request_ciphertext)
                        VALUES(101,'request-second','provider-second','PENDING','ciphertext')
                        """);
                return true;
            }));
            releaseFirst.countDown();
            assertTrue(first.get(10, TimeUnit.SECONDS));
            assertFalse(second.get(10, TimeUnit.SECONDS));
            assertEquals(1, count("SELECT COUNT(*) FROM v41_test_label_order WHERE package_id=101"));
        } finally {
            releaseFirst.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void bT02PendingStateAndEncryptedRequestAreCommittedAtomically() {
        assertThrows(RuntimeException.class, () -> tx.executeWithoutResult(s -> {
            jdbc.update("""
                    INSERT INTO v41_test_label_order(package_id,request_key,provider_order_id,status,request_ciphertext)
                    VALUES(101,'rollback-request','rollback-provider','PENDING','encrypted-payload')
                    """);
            throw new IllegalStateException("simulated process failure before commit");
        }));
        assertEquals(0, count("SELECT COUNT(*) FROM v41_test_label_order"));
        tx.executeWithoutResult(s -> jdbc.update("""
                INSERT INTO v41_test_label_order(package_id,request_key,provider_order_id,status,request_ciphertext)
                VALUES(101,'committed-request','committed-provider','PENDING','encrypted-payload')
                """));
        assertEquals(1, count("""
                SELECT COUNT(*) FROM v41_test_label_order
                WHERE status='PENDING' AND request_ciphertext IS NOT NULL
                """));
    }

    @Test
    void bT03ProviderAcceptedButLocalCommitFailedCanReconcileOriginalOrderWithoutReordering() {
        AtomicInteger providerCalls = new AtomicInteger();
        String providerOrder = "stable-provider-order";
        tx.executeWithoutResult(s -> jdbc.update("""
                INSERT INTO v41_test_label_order(package_id,request_key,provider_order_id,status,request_ciphertext)
                VALUES(101,'stable-request',?,'PENDING','encrypted-original-request')
                """, providerOrder));
        providerCalls.incrementAndGet(); // Provider accepted the original request.
        assertThrows(RuntimeException.class, () -> tx.executeWithoutResult(s -> {
            jdbc.update("""
                    INSERT INTO v41_test_waybill(package_id,provider_order_id,carrier_code,tracking_no,status)
                    VALUES(101,?,'shunfeng','SF-ORIGINAL','ACTIVE')
                    """, providerOrder);
            throw new IllegalStateException("simulated local commit failure");
        }));
        assertEquals(0, count("SELECT COUNT(*) FROM v41_test_waybill"));
        assertEquals("PENDING", jdbc.queryForObject(
                "SELECT status FROM v41_test_label_order WHERE request_key='stable-request'", String.class));
        // Reconcile using the exact persisted provider order ID; never call provider.order again.
        tx.executeWithoutResult(s -> {
            jdbc.update("""
                    INSERT INTO v41_test_waybill(package_id,provider_order_id,carrier_code,tracking_no,status)
                    VALUES(101,?,'shunfeng','SF-ORIGINAL','ACTIVE')
                    """, providerOrder);
            jdbc.update("UPDATE v41_test_label_order SET status='SUCCESS' WHERE request_key='stable-request'");
        });
        assertEquals(1, providerCalls.get());
        assertEquals(1, count("SELECT COUNT(*) FROM v41_test_waybill WHERE provider_order_id='stable-provider-order'"));
    }

    @Test
    void bT04FallbackCarrierRejectionThenSuccessLeavesOneActiveWaybill() {
        tx.executeWithoutResult(s -> {
            jdbc.update("""
                    INSERT INTO v41_test_label_order(package_id,request_key,provider_order_id,status,request_ciphertext)
                    VALUES(101,'fallback-primary','provider-primary','FAILED','ciphertext')
                    """);
            jdbc.update("""
                    INSERT INTO v41_test_label_order(package_id,request_key,provider_order_id,status,request_ciphertext)
                    VALUES(101,'fallback-secondary','provider-secondary','PENDING','ciphertext')
                    """);
        });
        tx.executeWithoutResult(s -> {
            jdbc.update("""
                    INSERT INTO v41_test_waybill(package_id,provider_order_id,carrier_code,tracking_no,status)
                    VALUES(101,'provider-secondary','jd','JD-SECONDARY','ACTIVE')
                    """);
            jdbc.update("UPDATE v41_test_label_order SET status='SUCCESS' WHERE request_key='fallback-secondary'");
        });
        assertEquals(1, count("SELECT COUNT(*) FROM v41_test_waybill WHERE package_id=101 AND status='ACTIVE'"));
        assertEquals("FAILED", jdbc.queryForObject(
                "SELECT status FROM v41_test_label_order WHERE request_key='fallback-primary'", String.class));
    }

    @Test
    void bT05SameTrackingNumberCannotBeBoundToTwoPackagesConcurrently() throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        Callable<Boolean> insertA = () -> insertTrackingAfter(start, 101);
        Callable<Boolean> insertB = () -> insertTrackingAfter(start, 102);
        try {
            Future<Boolean> a = pool.submit(insertA);
            Future<Boolean> b = pool.submit(insertB);
            start.countDown();
            boolean first = a.get(10, TimeUnit.SECONDS);
            boolean second = b.get(10, TimeUnit.SECONDS);
            assertNotEquals(first, second);
            assertEquals(1, count("SELECT COUNT(*) FROM v41_test_waybill WHERE carrier_code='shunfeng' AND tracking_no='SAME-TRACKING'"));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void bT06CancelAndShipSerializeOnPackageRowAndCannotBothSucceed() throws Exception {
        CountDownLatch cancelHasLock = new CountDownLatch(1);
        CountDownLatch releaseCancel = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<Boolean> cancel = pool.submit(() -> tx.execute(s -> {
                jdbc.queryForObject("SELECT id FROM v41_test_package WHERE id=101 FOR UPDATE", Long.class);
                jdbc.update("UPDATE v41_test_package SET cancel_status='PENDING' WHERE id=101");
                jdbc.update("UPDATE v41_test_package SET cancel_status='SUCCESS',status='CANCELLED' WHERE id=101");
                cancelHasLock.countDown();
                await(releaseCancel);
                return true;
            }));
            assertTrue(cancelHasLock.await(5, TimeUnit.SECONDS));
            Future<Boolean> ship = pool.submit(() -> tx.execute(s -> {
                jdbc.queryForObject("SELECT id FROM v41_test_package WHERE id=101 FOR UPDATE", Long.class);
                String state = jdbc.queryForObject("SELECT status FROM v41_test_package WHERE id=101", String.class);
                String cancelState = jdbc.queryForObject("SELECT cancel_status FROM v41_test_package WHERE id=101", String.class);
                if (!"PACKED".equals(state) || "PENDING".equals(cancelState) || "SUCCESS".equals(cancelState)) return false;
                jdbc.update("UPDATE v41_test_package SET status='SHIPPED' WHERE id=101");
                return true;
            }));
            releaseCancel.countDown();
            assertTrue(cancel.get(10, TimeUnit.SECONDS));
            assertFalse(ship.get(10, TimeUnit.SECONDS));
            assertEquals("CANCELLED", jdbc.queryForObject("SELECT status FROM v41_test_package WHERE id=101", String.class));
        } finally {
            releaseCancel.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void bT07ConcurrentPackagesUpdateOrderFulfillmentWithoutLostUpdates() throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        Callable<Void> shipA = () -> shipPackageWithOrderLock(start, 101);
        Callable<Void> shipB = () -> shipPackageWithOrderLock(start, 102);
        try {
            Future<Void> a = pool.submit(shipA);
            Future<Void> b = pool.submit(shipB);
            start.countDown();
            a.get(10, TimeUnit.SECONDS);
            b.get(10, TimeUnit.SECONDS);
            assertEquals("SHIPPED", jdbc.queryForObject(
                    "SELECT fulfillment_status FROM v41_test_order WHERE id=1", String.class));
            assertEquals(2, count("SELECT COUNT(*) FROM v41_test_package WHERE status='SHIPPED'"));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void bT08PackageCannotShipWhileCurrentPrintAttemptIsPending() {
        jdbc.update("UPDATE v41_test_package SET print_status='PENDING' WHERE id=101");
        tx.executeWithoutResult(s -> {
            String print = jdbc.queryForObject("SELECT print_status FROM v41_test_package WHERE id=101", String.class);
            if (!"SUCCESS".equals(print)) return;
            jdbc.update("UPDATE v41_test_package SET status='SHIPPED' WHERE id=101");
        });
        assertEquals("PACKED", jdbc.queryForObject("SELECT status FROM v41_test_package WHERE id=101", String.class));
    }

    @Test
    void bT09LateCallbackFromPreviousPrintAttemptCannotOverwriteCurrentAttempt() {
        jdbc.update("""
                INSERT INTO v41_test_waybill(package_id,provider_order_id,carrier_code,tracking_no,status,print_status)
                VALUES(101,'print-order','shunfeng','PRINT-TRACK','ACTIVE','PENDING')
                """);
        long waybillId = jdbc.queryForObject("SELECT id FROM v41_test_waybill WHERE provider_order_id='print-order'", Long.class);
        jdbc.update("""
                INSERT INTO v41_test_print_attempt(waybill_id,attempt_key,provider_task_id,status)
                VALUES(?,'attempt-old','task-old','SUCCESS'),(?,'attempt-current','task-current','PENDING')
                """, waybillId, waybillId);
        long oldAttempt = jdbc.queryForObject("SELECT id FROM v41_test_print_attempt WHERE attempt_key='attempt-old'", Long.class);
        long currentAttempt = jdbc.queryForObject("SELECT id FROM v41_test_print_attempt WHERE attempt_key='attempt-current'", Long.class);
        jdbc.update("UPDATE v41_test_waybill SET current_print_attempt_id=?,print_status='PENDING' WHERE id=?",
                currentAttempt, waybillId);
        jdbc.update("""
                UPDATE v41_test_waybill SET print_status='SUCCESS'
                WHERE id=? AND current_print_attempt_id=?
                """, waybillId, oldAttempt);
        assertEquals("PENDING", jdbc.queryForObject(
                "SELECT print_status FROM v41_test_waybill WHERE id=?", String.class, waybillId));
        jdbc.update("""
                UPDATE v41_test_waybill SET print_status='SUCCESS'
                WHERE id=? AND current_print_attempt_id=?
                """, waybillId, currentAttempt);
        assertEquals("SUCCESS", jdbc.queryForObject(
                "SELECT print_status FROM v41_test_waybill WHERE id=?", String.class, waybillId));
    }

    @Test
    void bT10CallbackAfterWaybillVoidedCannotMutateTerminalWaybill() {
        jdbc.update("""
                INSERT INTO v41_test_waybill(package_id,provider_order_id,carrier_code,tracking_no,status,print_status)
                VALUES(101,'void-order','shunfeng','VOID-TRACK','VOID','FAILED')
                """);
        long id = jdbc.queryForObject("SELECT id FROM v41_test_waybill WHERE provider_order_id='void-order'", Long.class);
        jdbc.update("""
                UPDATE v41_test_waybill SET print_status='SUCCESS'
                WHERE id=? AND status='ACTIVE'
                """, id);
        assertEquals("FAILED", jdbc.queryForObject(
                "SELECT print_status FROM v41_test_waybill WHERE id=?", String.class, id));
        assertEquals("VOID", jdbc.queryForObject(
                "SELECT status FROM v41_test_waybill WHERE id=?", String.class, id));
    }

    @Test
    void bT11ConcurrentPackageSplitsCannotExceedAllocatedQuantity() throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        Callable<Boolean> splitA = () -> allocatePackageQuantity(start, 101, 3);
        Callable<Boolean> splitB = () -> allocatePackageQuantity(start, 102, 3);
        try {
            Future<Boolean> a = pool.submit(splitA);
            Future<Boolean> b = pool.submit(splitB);
            start.countDown();
            boolean aResult = a.get(10, TimeUnit.SECONDS);
            boolean bResult = b.get(10, TimeUnit.SECONDS);
            assertNotEquals(aResult, bResult);
            assertEquals(3, countLong("""
                    SELECT COALESCE(SUM(pi.quantity),0) FROM v41_test_package_item pi
                    WHERE pi.fulfillment_id=10 AND pi.item_id=501
                    """));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void bT12RestartRecoveryReconcilesPendingRowsAndReplaysUnmatchedCallbackIdempotently() {
        jdbc.update("""
                INSERT INTO v41_test_label_order(package_id,request_key,provider_order_id,status,request_ciphertext)
                VALUES(101,'restart-request','restart-provider','UNKNOWN','encrypted-request')
                """);
        jdbc.update("""
                INSERT INTO v41_test_callback(event_hash,provider_task_id,event_status)
                VALUES(REPEAT('a',64),'task-before-waybill','UNMATCHED')
                """);
        // New JdbcTemplate/transaction manager simulates a fresh process after restart.
        DataSource freshDs = new DriverManagerDataSource(
                MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
        JdbcTemplate restarted = new JdbcTemplate(freshDs);
        TransactionTemplate restartedTx = new TransactionTemplate(new DataSourceTransactionManager(freshDs));
        restartedTx.executeWithoutResult(s -> {
            String providerOrder = restarted.queryForObject("""
                    SELECT provider_order_id FROM v41_test_label_order
                    WHERE request_key='restart-request' AND request_ciphertext IS NOT NULL
                    """, String.class);
            restarted.update("""
                    INSERT INTO v41_test_waybill(package_id,provider_order_id,carrier_code,tracking_no,status)
                    VALUES(101,?,'jd','RESTART-TRACK','ACTIVE')
                    ON DUPLICATE KEY UPDATE id=LAST_INSERT_ID(id)
                    """, providerOrder);
            restarted.update("UPDATE v41_test_label_order SET status='SUCCESS' WHERE request_key='restart-request'");
            restarted.update("""
                    UPDATE v41_test_callback SET event_status='MATCHED'
                    WHERE event_hash=REPEAT('a',64) AND event_status='UNMATCHED'
                    """);
        });
        assertEquals("SUCCESS", restarted.queryForObject(
                "SELECT status FROM v41_test_label_order WHERE request_key='restart-request'", String.class));
        assertEquals("MATCHED", restarted.queryForObject(
                "SELECT event_status FROM v41_test_callback WHERE event_hash=REPEAT('a',64)", String.class));
        assertEquals(1, count("SELECT COUNT(*) FROM v41_test_waybill WHERE provider_order_id='restart-provider'"));
    }

    private boolean insertTrackingAfter(CountDownLatch start, long packageId) throws Exception {
        start.await(5, TimeUnit.SECONDS);
        try {
            tx.executeWithoutResult(s -> jdbc.update("""
                    INSERT INTO v41_test_waybill(package_id,provider_order_id,carrier_code,tracking_no,status)
                    VALUES(?,?, 'shunfeng','SAME-TRACKING','ACTIVE')
                    """, packageId, "tracking-provider-" + packageId));
            return true;
        } catch (org.springframework.dao.DuplicateKeyException expected) {
            return false;
        }
    }

    private Void shipPackageWithOrderLock(CountDownLatch start, long packageId) throws Exception {
        start.await(5, TimeUnit.SECONDS);
        tx.executeWithoutResult(s -> {
            jdbc.queryForObject("SELECT id FROM v41_test_order WHERE id=1 FOR UPDATE", Long.class);
            jdbc.queryForObject("SELECT id FROM v41_test_package WHERE id=? FOR UPDATE", Long.class, packageId);
            jdbc.update("UPDATE v41_test_package SET status='SHIPPED' WHERE id=? AND status='PACKED'", packageId);
            Integer remaining = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM v41_test_package WHERE fulfillment_id=10 AND status<>'SHIPPED'",
                    Integer.class);
            jdbc.update("UPDATE v41_test_order SET fulfillment_status=? WHERE id=1",
                    remaining != null && remaining == 0 ? "SHIPPED" : "PARTIALLY_SHIPPED");
        });
        return null;
    }

    private boolean allocatePackageQuantity(CountDownLatch start, long packageId, long quantity) throws Exception {
        start.await(5, TimeUnit.SECONDS);
        try {
            return tx.execute(s -> {
                jdbc.queryForObject("SELECT id FROM v41_test_fulfillment WHERE id=10 FOR UPDATE", Long.class);
                long allocated = jdbc.queryForObject("""
                        SELECT quantity FROM v41_test_allocation WHERE fulfillment_id=10 AND item_id=501
                        """, Long.class);
                Long already = jdbc.queryForObject("""
                        SELECT COALESCE(SUM(pi.quantity),0) FROM v41_test_package_item pi
                        JOIN v41_test_package p ON p.id=pi.package_id
                        WHERE pi.fulfillment_id=10 AND pi.item_id=501 AND p.status<>'CANCELLED'
                        """, Long.class);
                if ((already == null ? 0 : already) + quantity > allocated) return false;
                jdbc.update("""
                        INSERT INTO v41_test_package_item(fulfillment_id,package_id,item_id,quantity)
                        VALUES(10,?,?,?)
                        """, packageId, 501, quantity);
                return true;
            });
        } catch (org.springframework.dao.DuplicateKeyException expected) {
            return false;
        }
    }

    private int count(String sql) {
        Integer value = jdbc.queryForObject(sql, Integer.class);
        return value == null ? 0 : value;
    }

    private long countLong(String sql) {
        Long value = jdbc.queryForObject(sql, Long.class);
        return value == null ? 0 : value;
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("Timed out waiting for test gate");
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting for test gate", ex);
        }
    }
}
