package com.jiejie.fahuo.app.integration;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import javax.sql.DataSource;
import java.util.List;
import java.util.Map;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * V40-2A parent-lock scope regressions.
 *
 * Uses disposable MySQL 8.4 to prove that merchant/warehouse shared parent
 * fences permit independent orders, while exact inventory rows and true
 * configuration writes retain their exclusive locking guarantees.
 */
@Testcontainers(disabledWithoutDocker = true)
class V40ParentRowLockScopeTest {
    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.4")
            .withDatabaseName("fahuo_v40_parent_lock_scope")
            .withUsername("test")
            .withPassword("test")
            .withTmpFs(Map.of("/var/lib/mysql", "rw,noexec,nosuid,size=4g"));

    @RegisterExtension
    static final MysqlLockDiagnostics DIAGNOSTICS = new MysqlLockDiagnostics(MYSQL);

    private JdbcTemplate jdbc;
    private TransactionTemplate tx;

    @BeforeEach
    void setUp() {
        DataSource ds = new DriverManagerDataSource(
                MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
        jdbc = new JdbcTemplate(ds);
        tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);

        jdbc.execute("DROP TABLE IF EXISTS inventory");
        jdbc.execute("DROP TABLE IF EXISTS warehouse");
        jdbc.execute("DROP TABLE IF EXISTS merchant_shipping_config");
        jdbc.execute("DROP TABLE IF EXISTS sys_merchant");
        jdbc.execute("""
                CREATE TABLE sys_merchant (
                    id BIGINT UNSIGNED NOT NULL,
                    status TINYINT NOT NULL DEFAULT 1,
                    PRIMARY KEY(id)
                ) ENGINE=InnoDB
                """);
        jdbc.execute("""
                CREATE TABLE merchant_shipping_config (
                    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
                    merchant_id BIGINT UNSIGNED NOT NULL,
                    flat_shipping_fee DECIMAL(12,2) NOT NULL DEFAULT 0,
                    status TINYINT NOT NULL DEFAULT 1,
                    PRIMARY KEY(id),
                    UNIQUE KEY uk_parent_scope_shipping_merchant(merchant_id),
                    CONSTRAINT fk_parent_scope_shipping_merchant
                        FOREIGN KEY(merchant_id) REFERENCES sys_merchant(id)
                ) ENGINE=InnoDB
                """);
        jdbc.execute("""
                CREATE TABLE warehouse (
                    id BIGINT UNSIGNED NOT NULL,
                    merchant_id BIGINT UNSIGNED NOT NULL,
                    status TINYINT NOT NULL DEFAULT 1,
                    is_default TINYINT NOT NULL DEFAULT 0,
                    PRIMARY KEY(id),
                    UNIQUE KEY uk_warehouse_merchant_id(merchant_id,id),
                    CONSTRAINT fk_parent_scope_warehouse_merchant
                        FOREIGN KEY(merchant_id) REFERENCES sys_merchant(id)
                ) ENGINE=InnoDB
                """);
        jdbc.execute("""
                CREATE TABLE inventory (
                    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
                    merchant_id BIGINT UNSIGNED NOT NULL,
                    warehouse_id BIGINT UNSIGNED NOT NULL,
                    sku_id BIGINT UNSIGNED NOT NULL,
                    on_hand_qty BIGINT UNSIGNED NOT NULL DEFAULT 0,
                    reserved_qty BIGINT UNSIGNED NOT NULL DEFAULT 0,
                    PRIMARY KEY(id),
                    UNIQUE KEY uk_inventory_warehouse_sku(merchant_id,warehouse_id,sku_id),
                    KEY idx_inventory_sku(merchant_id,sku_id,warehouse_id),
                    CONSTRAINT fk_parent_scope_inventory_warehouse
                        FOREIGN KEY(merchant_id,warehouse_id)
                        REFERENCES warehouse(merchant_id,id)
                ) ENGINE=InnoDB
                """);
        jdbc.update("INSERT INTO sys_merchant(id,status) VALUES(1,1)");
        jdbc.update("INSERT INTO merchant_shipping_config(merchant_id,flat_shipping_fee,status) VALUES(1,8.00,1)");
        jdbc.update("""
                INSERT INTO warehouse(id,merchant_id,status,is_default)
                VALUES(10,1,1,1),(11,1,1,0),(12,1,1,0)
                """);
        jdbc.update("""
                INSERT INTO inventory(merchant_id,warehouse_id,sku_id,on_hand_qty,reserved_qty)
                VALUES(1,10,100,5,0),(1,10,101,5,0),(1,11,101,7,0),(1,12,999,9,0)
                """);
    }

    @AfterEach
    void verifyNoDeadlockOrLockTimeoutEvidence() throws Exception {
        DIAGNOSTICS.verifyNoUnexpectedDeadlocks();
    }

    @Test
    void sharedMerchantAndWarehouseParentsAllowDifferentSkuOrdersToProceedTogether() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch firstLocked = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        try {
            Future<Integer> first = pool.submit(() -> tx.execute(status -> {
                lockMerchantShared();
                lockShippingConfigShared();
                lockWarehouseShared(10);
                lockInventory(10, 100);
                firstLocked.countDown();
                await(releaseFirst);
                return jdbc.update("""
                        UPDATE inventory SET reserved_qty=reserved_qty+1
                        WHERE merchant_id=1 AND warehouse_id=10 AND sku_id=100
                        """);
            }));
            assertTrue(firstLocked.await(5, TimeUnit.SECONDS), "first order did not acquire shared parent locks");

            CountDownLatch secondAtWarehouse = new CountDownLatch(1);
            Future<Integer> second = pool.submit(() -> tx.execute(status -> {
                lockMerchantShared();
                secondAtWarehouse.countDown();
                lockShippingConfigShared();
                lockWarehouseShared(10);
                lockInventory(10, 101);
                return jdbc.update("""
                        UPDATE inventory SET reserved_qty=reserved_qty+1
                        WHERE merchant_id=1 AND warehouse_id=10 AND sku_id=101
                        """);
            }));
            assertTrue(secondAtWarehouse.await(5, TimeUnit.SECONDS));
            assertEquals(1, second.get(3, TimeUnit.SECONDS),
                    "different SKUs in one warehouse must not wait on an exclusive warehouse parent lock");
            releaseFirst.countDown();
            assertEquals(1, first.get(5, TimeUnit.SECONDS));
            assertEquals(1L, reserved(10, 100));
            assertEquals(1L, reserved(10, 101));
        } finally {
            releaseFirst.countDown();
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void sameWarehouseSameSkuStillSerializesOnTheExactInventoryRow() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch firstLocked = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        try {
            Future<Integer> first = pool.submit(() -> tx.execute(status -> {
                lockMerchantShared();
                lockWarehouseShared(10);
                lockInventory(10, 100);
                int changed = jdbc.update("""
                        UPDATE inventory SET reserved_qty=reserved_qty+3
                        WHERE merchant_id=1 AND warehouse_id=10 AND sku_id=100
                          AND on_hand_qty-reserved_qty>=3
                        """);
                firstLocked.countDown();
                await(releaseFirst);
                return changed;
            }));
            assertTrue(firstLocked.await(5, TimeUnit.SECONDS));

            CountDownLatch secondAtInventory = new CountDownLatch(1);
            Future<Integer> second = pool.submit(() -> tx.execute(status -> {
                lockMerchantShared();
                lockWarehouseShared(10);
                secondAtInventory.countDown();
                lockInventory(10, 100);
                return jdbc.update("""
                        UPDATE inventory SET reserved_qty=reserved_qty+3
                        WHERE merchant_id=1 AND warehouse_id=10 AND sku_id=100
                          AND on_hand_qty-reserved_qty>=3
                        """);
            }));
            assertTrue(secondAtInventory.await(5, TimeUnit.SECONDS));
            assertThrows(TimeoutException.class, () -> second.get(300, TimeUnit.MILLISECONDS),
                    "the same inventory row must remain exclusive");
            releaseFirst.countDown();
            assertEquals(1, first.get(5, TimeUnit.SECONDS));
            assertEquals(0, second.get(5, TimeUnit.SECONDS));
            assertEquals(3L, reserved(10, 100), "conditional reservation must prevent overselling");
        } finally {
            releaseFirst.countDown();
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void exclusiveWarehouseConfigurationLockStillBlocksNewAllocations() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch configLocked = new CountDownLatch(1);
        CountDownLatch releaseConfig = new CountDownLatch(1);
        try {
            Future<Boolean> config = pool.submit(() -> tx.execute(status -> {
                lockMerchantShared();
                jdbc.queryForObject("""
                        SELECT id FROM warehouse FORCE INDEX (uk_warehouse_merchant_id)
                        WHERE merchant_id=1 AND id=10 FOR UPDATE
                        """, Long.class);
                jdbc.update("UPDATE warehouse SET status=0 WHERE merchant_id=1 AND id=10");
                configLocked.countDown();
                await(releaseConfig);
                return true;
            }));
            assertTrue(configLocked.await(5, TimeUnit.SECONDS));

            CountDownLatch orderAtWarehouse = new CountDownLatch(1);
            Future<Integer> order = pool.submit(() -> tx.execute(status -> {
                lockMerchantShared();
                orderAtWarehouse.countDown();
                return jdbc.queryForObject("""
                        SELECT status FROM warehouse FORCE INDEX (uk_warehouse_merchant_id)
                        WHERE merchant_id=1 AND id=10 FOR SHARE
                        """, Integer.class);
            }));
            assertTrue(orderAtWarehouse.await(5, TimeUnit.SECONDS));
            assertThrows(TimeoutException.class, () -> order.get(300, TimeUnit.MILLISECONDS),
                    "warehouse configuration must wait for an in-flight shared allocation fence");
            releaseConfig.countDown();
            assertTrue(config.get(5, TimeUnit.SECONDS));
            assertEquals(0, order.get(5, TimeUnit.SECONDS),
                    "the next allocation must re-read and reject the disabled warehouse");
        } finally {
            releaseConfig.countDown();
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void warehouseScopedConfigurationLockDoesNotBlockOtherWarehouses() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch configLocked = new CountDownLatch(1);
        CountDownLatch releaseConfig = new CountDownLatch(1);
        try {
            Future<Boolean> config = pool.submit(() -> tx.execute(status -> {
                lockMerchantShared();
                jdbc.queryForObject("""
                        SELECT id FROM warehouse FORCE INDEX (uk_warehouse_merchant_id)
                        WHERE merchant_id=1 AND id=10 FOR UPDATE
                        """, Long.class);
                configLocked.countDown();
                await(releaseConfig);
                return true;
            }));
            assertTrue(configLocked.await(5, TimeUnit.SECONDS));

            Future<Integer> otherWarehouseOrder = pool.submit(() -> tx.execute(status -> {
                lockMerchantShared();
                return jdbc.queryForObject("""
                        SELECT status FROM warehouse FORCE INDEX (uk_warehouse_merchant_id)
                        WHERE merchant_id=1 AND id=11 FOR SHARE
                        """, Integer.class);
            }));
            assertEquals(1, otherWarehouseOrder.get(3, TimeUnit.SECONDS),
                    "a single-warehouse configuration write must not fence orders in another warehouse");
            releaseConfig.countDown();
            assertTrue(config.get(5, TimeUnit.SECONDS));
        } finally {
            releaseConfig.countDown();
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void merchantExclusiveFenceIsOnlyNeededForMerchantWideConfigurationChanges() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch configLocked = new CountDownLatch(1);
        CountDownLatch releaseConfig = new CountDownLatch(1);
        try {
            Future<Boolean> config = pool.submit(() -> tx.execute(status -> {
                jdbc.queryForObject("SELECT id FROM sys_merchant WHERE id=1 FOR UPDATE", Long.class);
                configLocked.countDown();
                await(releaseConfig);
                return true;
            }));
            assertTrue(configLocked.await(5, TimeUnit.SECONDS));

            CountDownLatch orderAtMerchant = new CountDownLatch(1);
            Future<Long> order = pool.submit(() -> tx.execute(status -> {
                orderAtMerchant.countDown();
                return jdbc.queryForObject("SELECT id FROM sys_merchant WHERE id=1 FOR SHARE", Long.class);
            }));
            assertTrue(orderAtMerchant.await(5, TimeUnit.SECONDS));
            assertThrows(TimeoutException.class, () -> order.get(300, TimeUnit.MILLISECONDS),
                    "merchant-wide exclusive changes must fence new merchant-scoped transactions");
            releaseConfig.countDown();
            assertTrue(config.get(5, TimeUnit.SECONDS));
            assertEquals(1L, order.get(5, TimeUnit.SECONDS));
        } finally {
            releaseConfig.countDown();
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void checkoutCandidateDiscoveryExcludesWarehousesWithoutAvailableCartSkuStock() {
        List<Long> candidates = jdbc.queryForList("""
                SELECT DISTINCT i.warehouse_id
                FROM inventory i FORCE INDEX (idx_inventory_sku)
                JOIN warehouse w ON w.merchant_id=i.merchant_id AND w.id=i.warehouse_id
                WHERE i.merchant_id=1 AND i.sku_id IN (100,101) AND w.status=1
                  AND i.on_hand_qty>i.reserved_qty
                ORDER BY i.warehouse_id
                """, Long.class);
        assertEquals(List.of(10L, 11L), candidates,
                "checkout should not parent-lock warehouses where selected cart SKUs have no available stock");
    }

    private void lockMerchantShared() {
        jdbc.queryForObject("SELECT id FROM sys_merchant WHERE id=1 FOR SHARE", Long.class);
    }

    private void lockShippingConfigShared() {
        jdbc.queryForObject("""
                SELECT id FROM merchant_shipping_config WHERE merchant_id=1 FOR SHARE
                """, Long.class);
    }

    private void lockWarehouseShared(long warehouseId) {
        jdbc.queryForObject("""
                SELECT id FROM warehouse FORCE INDEX (uk_warehouse_merchant_id)
                WHERE merchant_id=1 AND id=? FOR SHARE
                """, Long.class, warehouseId);
    }

    private void lockInventory(long warehouseId, long skuId) {
        jdbc.queryForObject("""
                SELECT id FROM inventory FORCE INDEX (uk_inventory_warehouse_sku)
                WHERE merchant_id=1 AND warehouse_id=? AND sku_id=? FOR UPDATE
                """, Long.class, warehouseId, skuId);
    }

    private long reserved(long warehouseId, long skuId) {
        return jdbc.queryForObject("""
                SELECT reserved_qty FROM inventory
                WHERE merchant_id=1 AND warehouse_id=? AND sku_id=?
                """, Long.class, warehouseId, skuId);
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(8, TimeUnit.SECONDS)) {
                throw new AssertionError("concurrency test latch timed out");
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("concurrency test interrupted", exception);
        }
    }
}
