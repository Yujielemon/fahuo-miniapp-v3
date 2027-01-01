package com.jiejie.fahuo.app.integration;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import javax.sql.DataSource;
import java.util.List;
import java.util.Map;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * V40-1B database-level concurrency and transaction fault tests.
 *
 * These tests exercise the MySQL 8.4 locking/constraint contract that the
 * package write service must follow. They deliberately do not call external
 * logistics APIs and do not deploy or migrate any non-test database.
 */
@Testcontainers(disabledWithoutDocker = true)
class V40DatabaseConcurrencyTest {
    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.4")
            .withDatabaseName("fahuo_v40_concurrency")
            .withUsername("test")
            .withPassword("test")
            .withEnv("MYSQL_ROOT_HOST","%")
            .withTmpFs(Map.of("/var/lib/mysql", "rw,noexec,nosuid,size=4g"));

    @org.junit.jupiter.api.extension.RegisterExtension
    static final MysqlLockDiagnostics DIAGNOSTICS = new MysqlLockDiagnostics(MYSQL);

    private JdbcTemplate jdbc;
    private TransactionTemplate tx;

    @BeforeEach
    void setUp() {
        DataSource ds = new DriverManagerDataSource(
                MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
        jdbc = new JdbcTemplate(ds);
        tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        jdbc.execute("DROP TABLE IF EXISTS package_event");
        jdbc.execute("DROP TABLE IF EXISTS package_item");
        jdbc.execute("DROP TABLE IF EXISTS parcel");
        jdbc.execute("DROP TABLE IF EXISTS fulfillment_item");
        jdbc.execute("DROP TABLE IF EXISTS fulfillment_task");
        createSchema();
        seed();
    }

    private void createSchema() {
        jdbc.execute("""
                CREATE TABLE fulfillment_task (
                    id BIGINT UNSIGNED NOT NULL,
                    merchant_id BIGINT UNSIGNED NOT NULL,
                    order_id BIGINT UNSIGNED NOT NULL,
                    warehouse_id BIGINT UNSIGNED NOT NULL,
                    status VARCHAR(24) NOT NULL,
                    PRIMARY KEY(id),
                    UNIQUE KEY uk_task_merchant_id(merchant_id,id),
                    UNIQUE KEY uk_task_scope(merchant_id,id,order_id,warehouse_id)
                ) ENGINE=InnoDB
                """);
        jdbc.execute("""
                CREATE TABLE fulfillment_item (
                    merchant_id BIGINT UNSIGNED NOT NULL,
                    fulfillment_id BIGINT UNSIGNED NOT NULL,
                    order_item_id BIGINT UNSIGNED NOT NULL,
                    allocated_qty BIGINT UNSIGNED NOT NULL,
                    PRIMARY KEY(merchant_id,fulfillment_id,order_item_id),
                    CONSTRAINT fk_test_item_task FOREIGN KEY(merchant_id,fulfillment_id)
                        REFERENCES fulfillment_task(merchant_id,id),
                    CONSTRAINT ck_test_allocated_qty CHECK(allocated_qty>0)
                ) ENGINE=InnoDB
                """);
        jdbc.execute("""
                CREATE TABLE parcel (
                    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
                    merchant_id BIGINT UNSIGNED NOT NULL,
                    fulfillment_id BIGINT UNSIGNED NOT NULL,
                    package_no VARCHAR(48) NOT NULL,
                    request_key VARCHAR(64) NOT NULL,
                    status VARCHAR(16) NOT NULL,
                    PRIMARY KEY(id),
                    UNIQUE KEY uk_test_package_no(merchant_id,package_no),
                    UNIQUE KEY uk_test_package_request(merchant_id,fulfillment_id,request_key),
                    UNIQUE KEY uk_test_package_scope(merchant_id,fulfillment_id,id),
                    CONSTRAINT fk_test_package_task FOREIGN KEY(merchant_id,fulfillment_id)
                        REFERENCES fulfillment_task(merchant_id,id)
                ) ENGINE=InnoDB
                """);
        jdbc.execute("""
                CREATE TABLE package_item (
                    merchant_id BIGINT UNSIGNED NOT NULL,
                    fulfillment_id BIGINT UNSIGNED NOT NULL,
                    package_id BIGINT UNSIGNED NOT NULL,
                    order_item_id BIGINT UNSIGNED NOT NULL,
                    quantity BIGINT UNSIGNED NOT NULL,
                    PRIMARY KEY(merchant_id,package_id,order_item_id),
                    CONSTRAINT fk_test_package_item_package
                        FOREIGN KEY(merchant_id,fulfillment_id,package_id)
                        REFERENCES parcel(merchant_id,fulfillment_id,id),
                    CONSTRAINT fk_test_package_item_task_item
                        FOREIGN KEY(merchant_id,fulfillment_id,order_item_id)
                        REFERENCES fulfillment_item(merchant_id,fulfillment_id,order_item_id),
                    CONSTRAINT ck_test_package_qty CHECK(quantity>0)
                ) ENGINE=InnoDB
                """);
        jdbc.execute("""
                CREATE TABLE package_event (
                    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
                    merchant_id BIGINT UNSIGNED NOT NULL,
                    fulfillment_id BIGINT UNSIGNED NOT NULL,
                    package_id BIGINT UNSIGNED NOT NULL,
                    action VARCHAR(24) NOT NULL,
                    PRIMARY KEY(id),
                    CONSTRAINT fk_test_event_package
                        FOREIGN KEY(merchant_id,fulfillment_id,package_id)
                        REFERENCES parcel(merchant_id,fulfillment_id,id)
                ) ENGINE=InnoDB
                """);
    }

    private void seed() {
        jdbc.update("INSERT INTO fulfillment_task(id,merchant_id,order_id,warehouse_id,status) VALUES(100,1,200,300,'PACKED'),(101,1,201,300,'PACKED'),(102,2,202,300,'PACKED')");
        jdbc.update("INSERT INTO fulfillment_item(merchant_id,fulfillment_id,order_item_id,allocated_qty) VALUES(1,100,1001,10),(1,100,1002,5),(1,101,1001,10),(2,102,1001,10)");
    }

    private long createParcel(long merchant, long task, String packageNo, String requestKey) {
        jdbc.update("""
                INSERT INTO parcel(merchant_id,fulfillment_id,package_no,request_key,status)
                VALUES(?,?,?,?, 'DRAFT')
                """, merchant, task, packageNo, requestKey);
        return jdbc.queryForObject("""
                SELECT id FROM parcel WHERE merchant_id=? AND fulfillment_id=? AND request_key=?
                """, Long.class, merchant, task, requestKey);
    }

    private void lockTask(long merchant, long task) {
        jdbc.queryForObject("""
                SELECT id FROM fulfillment_task
                WHERE merchant_id=? AND id=? FOR UPDATE
                """, Long.class, merchant, task);
    }

    private long activeQuantity(long merchant, long task, long item) {
        Long quantity = jdbc.queryForObject("""
                SELECT COALESCE(SUM(pi.quantity),0)
                FROM package_item pi
                JOIN parcel p ON p.merchant_id=pi.merchant_id
                    AND p.fulfillment_id=pi.fulfillment_id AND p.id=pi.package_id
                WHERE pi.merchant_id=? AND pi.fulfillment_id=? AND pi.order_item_id=?
                  AND p.status<>'CANCELLED'
                """, Long.class, merchant, task, item);
        return quantity == null ? 0 : quantity;
    }

    private <T> List<T> runTogether(Callable<T> first, Callable<T> second) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Future<T> a = pool.submit(() -> { ready.countDown(); start.await(); return first.call(); });
            Future<T> b = pool.submit(() -> { ready.countDown(); start.await(); return second.call(); });
            assertTrue(ready.await(5, TimeUnit.SECONDS), "workers did not become ready");
            start.countDown();
            return List.of(a.get(15, TimeUnit.SECONDS), b.get(15, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void concurrentPackageSplitsCannotExceedWarehouseAllocation() throws Exception {
        List<Boolean> results = runTogether(
                () -> allocateSix("PK-A", "REQ-A"),
                () -> allocateSix("PK-B", "REQ-B"));
        assertEquals(1, results.stream().filter(Boolean::booleanValue).count());
        assertEquals(6L, activeQuantity(1, 100, 1001));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM package_item WHERE merchant_id=1 AND fulfillment_id=100 AND order_item_id=1001", Integer.class));
    }

    private boolean allocateSix(String packageNo, String requestKey) {
        return tx.execute(status -> {
            lockTask(1, 100);
            if (activeQuantity(1, 100, 1001) + 6 > 10) return false;
            long parcelId = createParcel(1, 100, packageNo, requestKey);
            jdbc.update("INSERT INTO package_item(merchant_id,fulfillment_id,package_id,order_item_id,quantity) VALUES(1,100,?,1001,6)", parcelId);
            return true;
        });
    }

    @Test
    void concurrentRetryWithSameIdempotencyKeyReturnsOneParcel() throws Exception {
        List<Long> ids = runTogether(
                () -> idempotentCreate("IDEM-1"),
                () -> idempotentCreate("IDEM-1"));
        assertEquals(ids.get(0), ids.get(1));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM parcel WHERE merchant_id=1 AND fulfillment_id=100 AND request_key='IDEM-1'", Integer.class));
    }

    private long idempotentCreate(String key) {
        return tx.execute(status -> {
            lockTask(1, 100);
            List<Long> existing = jdbc.query("""
                    SELECT id FROM parcel WHERE merchant_id=1 AND fulfillment_id=100 AND request_key=?
                    """, (rs, row) -> rs.getLong(1), key);
            if (!existing.isEmpty()) return existing.get(0);
            return createParcel(1, 100, "IDEM-PARCEL", key);
        });
    }

    @Test
    void concurrentDifferentPackagesCannotOverAllocateSameOrderItem() throws Exception {
        List<Boolean> results = runTogether(
                () -> allocateToItem("CAP-A", "CAP-REQ-A", 1001, 7),
                () -> allocateToItem("CAP-B", "CAP-REQ-B", 1001, 7));
        assertEquals(1, results.stream().filter(Boolean::booleanValue).count());
        assertEquals(7L, activeQuantity(1, 100, 1001));
    }

    private boolean allocateToItem(String packageNo, String requestKey, long item, long quantity) {
        return tx.execute(status -> {
            lockTask(1, 100);
            int allocated = jdbc.queryForObject("""
                    SELECT allocated_qty FROM fulfillment_item
                    WHERE merchant_id=1 AND fulfillment_id=100 AND order_item_id=? FOR UPDATE
                    """, Integer.class, item);
            if (activeQuantity(1, 100, item) + quantity > allocated) return false;
            long id = createParcel(1, 100, packageNo, requestKey);
            jdbc.update("INSERT INTO package_item VALUES(1,100,?,?,?)", id, item, quantity);
            return true;
        });
    }

    @Test
    void concurrentSameParcelItemWritesRemainUniqueAndWithinAllocation() throws Exception {
        long parcel = createParcel(1, 100, "SAME-ITEM", "SAME-ITEM-REQ");
        List<Boolean> results = runTogether(
                () -> setParcelItem(parcel, 1001, 4),
                () -> setParcelItem(parcel, 1001, 6));
        assertEquals(2, results.stream().filter(Boolean::booleanValue).count());
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM package_item WHERE package_id=?", Integer.class, parcel));
        assertTrue(jdbc.queryForObject("SELECT quantity FROM package_item WHERE package_id=?", Integer.class, parcel) == 4
                || jdbc.queryForObject("SELECT quantity FROM package_item WHERE package_id=?", Integer.class, parcel) == 6);
    }

    private boolean setParcelItem(long parcel, long item, long quantity) {
        return tx.execute(status -> {
            lockTask(1, 100);
            jdbc.queryForObject("SELECT id FROM parcel WHERE id=? FOR UPDATE", Long.class, parcel);
            long otherPackages = activeQuantity(1, 100, item)
                    - jdbc.queryForObject("SELECT COALESCE((SELECT quantity FROM package_item WHERE package_id=? AND order_item_id=?),0)",
                            Integer.class, parcel, item);
            int allocated = jdbc.queryForObject("SELECT allocated_qty FROM fulfillment_item WHERE merchant_id=1 AND fulfillment_id=100 AND order_item_id=?", Integer.class, item);
            if (otherPackages + quantity > allocated) return false;
            jdbc.update("""
                    INSERT INTO package_item(merchant_id,fulfillment_id,package_id,order_item_id,quantity)
                    VALUES(1,100,?,?,?)
                    ON DUPLICATE KEY UPDATE quantity=VALUES(quantity)
                    """, parcel, item, quantity);
            return true;
        });
    }

    @Test
    void concurrentPackAndCancelOnlyOneStateTransitionWins() throws Exception {
        long parcel = createParcel(1, 100, "STATE-RACE", "STATE-RACE-REQ");
        List<Integer> affected = runTogether(
                () -> tx.execute(status -> jdbc.update("UPDATE parcel SET status='PACKED' WHERE id=? AND status='DRAFT'", parcel)),
                () -> tx.execute(status -> jdbc.update("UPDATE parcel SET status='CANCELLED' WHERE id=? AND status='DRAFT'", parcel)));
        assertEquals(1, affected.stream().mapToInt(Integer::intValue).sum());
        assertTrue(List.of("PACKED", "CANCELLED").contains(
                jdbc.queryForObject("SELECT status FROM parcel WHERE id=?", String.class, parcel)));
    }

    @Test
    void packageHeaderAndItemsRollbackTogetherOnInjectedFailure() {
        assertThrows(RuntimeException.class, () -> tx.executeWithoutResult(status -> {
            long parcel = createParcel(1, 100, "ROLLBACK-1", "ROLLBACK-REQ-1");
            jdbc.update("INSERT INTO package_item VALUES(1,100,?,1001,2)", parcel);
            throw new IllegalStateException("injected failure after package items");
        }));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM parcel WHERE package_no='ROLLBACK-1'", Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM package_item WHERE merchant_id=1 AND fulfillment_id=100", Integer.class));

    }

    @Test
    void packageEventAndStateRollbackTogetherOnInjectedFailure() {
        long parcel = createParcel(1, 100, "EVENT-ROLLBACK", "EVENT-ROLLBACK-REQ");
        assertThrows(RuntimeException.class, () -> tx.executeWithoutResult(status -> {
            jdbc.update("UPDATE parcel SET status='PACKED' WHERE id=?", parcel);
            jdbc.update("INSERT INTO package_event(merchant_id,fulfillment_id,package_id,action) VALUES(1,100,?,'PACKAGE_PACK')", parcel);
            throw new IllegalStateException("injected failure after event");
        }));
        assertEquals("DRAFT", jdbc.queryForObject("SELECT status FROM parcel WHERE id=?", String.class, parcel));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM package_event WHERE package_id=?", Integer.class, parcel));
    }

    @Test
    void mysqlDeadlockVictimRollsBackItsWholeTransaction() throws Exception {
        jdbc.update("INSERT INTO fulfillment_task(id,merchant_id,order_id,warehouse_id,status) VALUES(103,1,203,300,'PACKED'),(104,1,204,300,'PACKED')");
        CountDownLatch bothHaveFirstLock = new CountDownLatch(2);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<Boolean> one = pool.submit(() -> deadlockParticipant(103, 104, bothHaveFirstLock, "DEADLOCK-A"));
            Future<Boolean> two = pool.submit(() -> deadlockParticipant(104, 103, bothHaveFirstLock, "DEADLOCK-B"));
            List<Boolean> committed = List.of(one.get(15, TimeUnit.SECONDS), two.get(15, TimeUnit.SECONDS));
            assertEquals(1, committed.stream().filter(Boolean::booleanValue).count());
            assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM parcel WHERE package_no LIKE 'DEADLOCK-%'", Integer.class));
            DIAGNOSTICS.verifyDeadlock();
        } finally {
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    private boolean deadlockParticipant(long first, long second, CountDownLatch latch, String packageNo) {
        try {
            return tx.execute(status -> {
                lockTask(1, first);
                latch.countDown();
                try {
                    if (!latch.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("deadlock setup timed out");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                }
                lockTask(1, second);
                createParcel(1, first, packageNo, packageNo + "-REQ");
                return true;
            });
        } catch (DataAccessException expectedDeadlockVictim) {
            assertTrue(MysqlLockDiagnostics.hasCode(expectedDeadlockVictim,1213),"Expected MySQL deadlock 1213");
            return false;
        }
    }

    @Test
    void lockWaitTimeoutDoesNotLeavePartialPackageWrites() throws Exception {
        CountDownLatch lockHeld = new CountDownLatch(1);
        CountDownLatch releaseLock = new CountDownLatch(1);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<?> holder = pool.submit(() -> tx.executeWithoutResult(status -> {
                lockTask(1, 100);
                lockHeld.countDown();
                try {
                    if (!releaseLock.await(15, TimeUnit.SECONDS)) throw new IllegalStateException("release timeout");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                }
            }));
            assertTrue(lockHeld.await(5, TimeUnit.SECONDS));
            DataAccessException timeout=assertThrows(DataAccessException.class, () -> tx.executeWithoutResult(status -> {
                jdbc.execute("SET innodb_lock_wait_timeout=2");
                lockTask(1, 100);
                createParcel(1, 100, "LOCK-TIMEOUT", "LOCK-TIMEOUT-REQ");
            }));
            assertTrue(MysqlLockDiagnostics.hasCode(timeout,1205),"Expected MySQL lock wait timeout 1205");
            DIAGNOSTICS.verifyTimeout(timeout);
            releaseLock.countDown();
            holder.get(10, TimeUnit.SECONDS);
        } finally {
            releaseLock.countDown();
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));
        }
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM parcel WHERE package_no='LOCK-TIMEOUT'", Integer.class));
    }

    @Test
    void cancellingParcelAndCreatingReplacementSerializesOnTaskLock() {
        long oldParcel = createParcel(1, 100, "CANCEL-OLD", "CANCEL-OLD-REQ");
        jdbc.update("INSERT INTO package_item VALUES(1,100,?,1001,10)", oldParcel);
        tx.executeWithoutResult(status -> {
            lockTask(1, 100);
            jdbc.update("UPDATE parcel SET status='CANCELLED' WHERE id=? AND status='DRAFT'", oldParcel);
        });
        tx.executeWithoutResult(status -> {
            lockTask(1, 100);
            assertEquals(0L, activeQuantity(1, 100, 1001));
            long replacement = createParcel(1, 100, "CANCEL-NEW", "CANCEL-NEW-REQ");
            jdbc.update("INSERT INTO package_item VALUES(1,100,?,1001,10)", replacement);
        });
        assertEquals(10L, activeQuantity(1, 100, 1001));
    }

    @Test
    void tenantScopeForeignKeysAndMerchantScopedPackageNumberConstraintsHold() {
        long parcel = createParcel(1, 100, "SCOPE-ONE", "SCOPE-ONE-REQ");
        assertThrows(DataAccessException.class, () -> jdbc.update(
                "INSERT INTO package_item VALUES(2,100,?,1001,1)", parcel));
        assertThrows(DataAccessException.class, () -> jdbc.update(
                "INSERT INTO package_item VALUES(1,101,?,1001,1)", parcel));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM package_item", Integer.class));

        createParcel(1, 100, "SAME-NO", "SAME-NO-REQ");
        assertThrows(DataAccessException.class,
                () -> createParcel(1, 100, "SAME-NO", "OTHER-REQ"));
        long otherMerchant = createParcel(2, 102, "SAME-NO", "SAME-NO-REQ");
        assertTrue(otherMerchant > 0);
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM parcel WHERE package_no='SAME-NO'", Integer.class));
    }

    @Test
    void cancelledOrShippedFulfillmentTaskCannotAcceptNewPackage() {
        jdbc.update("UPDATE fulfillment_task SET status='CANCELLED' WHERE id=100");
        assertCannotCreatePackage(100, "CLOSED-CANCELLED");
        jdbc.update("UPDATE fulfillment_task SET status='SHIPPED' WHERE id=101");
        assertCannotCreatePackage(101, "CLOSED-SHIPPED");
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM parcel WHERE package_no IN ('CLOSED-CANCELLED','CLOSED-SHIPPED')",
                Integer.class));
    }

    private void assertCannotCreatePackage(long task, String packageNo) {
        assertThrows(IllegalStateException.class, () -> tx.executeWithoutResult(status -> {
            lockTask(1, task);
            String state = jdbc.queryForObject(
                    "SELECT status FROM fulfillment_task WHERE merchant_id=1 AND id=?",
                    String.class, task);
            if (!"PICKING".equals(state) && !"PACKED".equals(state)) {
                throw new IllegalStateException("fulfillment task is not packageable: " + state);
            }
            createParcel(1, task, packageNo, packageNo + "-REQ");
        }));
    }
}
