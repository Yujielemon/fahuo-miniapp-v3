package com.jiejie.fahuo.app.integration;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

@Testcontainers(disabledWithoutDocker = true)
class V40MigrationRecoveryTest {
    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.4")
            .withDatabaseName("fahuo_v40_migration_test")
            .withUsername("test")
            .withPassword("test")
            .withEnv("MYSQL_ROOT_HOST","%")
            .withTmpFs(Map.of("/var/lib/mysql", "rw,noexec,nosuid,size=4g"));

    @org.junit.jupiter.api.extension.RegisterExtension
    static final MysqlLockDiagnostics DIAGNOSTICS = new MysqlLockDiagnostics(MYSQL);

    private JdbcTemplate jdbc() {
        return new JdbcTemplate(new DriverManagerDataSource(
                MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword()));
    }

    @Test
    void v40DoesNotCreateDuplicateFulfillmentPackageIndex() {
        JdbcTemplate jdbc = jdbc();
        Flyway.configure().dataSource(jdbc.getDataSource())
                .locations("classpath:db/migration")
                .cleanDisabled(false)
                .load().clean();
        Flyway.configure().dataSource(jdbc.getDataSource())
                .locations("classpath:db/migration")
                .load().migrate();

        assertEquals(1, jdbc.queryForObject("""
                SELECT COUNT(DISTINCT index_name)
                FROM information_schema.statistics
                WHERE table_schema=DATABASE()
                  AND table_name='logistics_package'
                  AND index_name='idx_logistics_package_task'
                """, Integer.class));
        assertEquals(0, jdbc.queryForObject("""
                SELECT COUNT(DISTINCT index_name)
                FROM information_schema.statistics
                WHERE table_schema=DATABASE()
                  AND table_name='logistics_package'
                  AND index_name='idx_logistics_package_fulfillment_state'
                """, Integer.class));
    }

    @Test
    void legacyPackageBackfillCanResumeAfterPackageCommitAndReplaySafely() throws IOException {
        JdbcTemplate jdbc = jdbc();
        // Reset the entire disposable Testcontainers schema before creating
        // minimal replay fixtures. Never depend on JUnit method execution order.
        Flyway.configure().dataSource(jdbc.getDataSource())
                .locations("classpath:db/migration")
                .cleanDisabled(false)
                .load().clean();

        jdbc.execute("""
                CREATE TABLE order_fulfillment (
                    id BIGINT UNSIGNED NOT NULL,
                    merchant_id BIGINT UNSIGNED NOT NULL,
                    order_id BIGINT UNSIGNED NOT NULL,
                    warehouse_id BIGINT UNSIGNED NOT NULL,
                    status VARCHAR(24) NOT NULL,
                    packed_by BIGINT UNSIGNED NULL,
                    packed_at DATETIME(3) NULL,
                    created_at DATETIME(3) NOT NULL,
                    updated_at DATETIME(3) NOT NULL,
                    PRIMARY KEY(id)
                ) ENGINE=InnoDB
                """);
        jdbc.execute("""
                CREATE TABLE logistics_package (
                    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
                    merchant_id BIGINT UNSIGNED NOT NULL,
                    fulfillment_id BIGINT UNSIGNED NOT NULL,
                    order_id BIGINT UNSIGNED NOT NULL,
                    warehouse_id BIGINT UNSIGNED NOT NULL,
                    package_no VARCHAR(48) NOT NULL,
                    request_key VARCHAR(64) NOT NULL,
                    status VARCHAR(16) NOT NULL,
                    selection_mode VARCHAR(12) NOT NULL,
                    weight_kg DECIMAL(10,3) NULL,
                    packed_by BIGINT UNSIGNED NULL,
                    packed_at DATETIME(3) NULL,
                    created_at DATETIME(3) NOT NULL,
                    updated_at DATETIME(3) NOT NULL,
                    PRIMARY KEY(id),
                    UNIQUE KEY uk_package_no(merchant_id,package_no),
                    UNIQUE KEY uk_package_request(merchant_id,fulfillment_id,request_key)
                ) ENGINE=InnoDB
                """);
        jdbc.execute("""
                CREATE TABLE order_fulfillment_item (
                    merchant_id BIGINT UNSIGNED NOT NULL,
                    fulfillment_id BIGINT UNSIGNED NOT NULL,
                    order_id BIGINT UNSIGNED NOT NULL,
                    warehouse_id BIGINT UNSIGNED NOT NULL,
                    order_item_id BIGINT UNSIGNED NOT NULL,
                    PRIMARY KEY(merchant_id,fulfillment_id,order_item_id)
                ) ENGINE=InnoDB
                """);
        jdbc.execute("""
                CREATE TABLE logistics_package_item (
                    merchant_id BIGINT UNSIGNED NOT NULL,
                    fulfillment_id BIGINT UNSIGNED NOT NULL,
                    package_id BIGINT UNSIGNED NOT NULL,
                    order_item_id BIGINT UNSIGNED NOT NULL,
                    quantity BIGINT UNSIGNED NOT NULL,
                    PRIMARY KEY(merchant_id,package_id,order_item_id)
                ) ENGINE=InnoDB
                """);
        jdbc.execute("""
                CREATE TABLE sales_order_item_reservation (
                    merchant_id BIGINT UNSIGNED NOT NULL,
                    order_id BIGINT UNSIGNED NOT NULL,
                    warehouse_id BIGINT UNSIGNED NOT NULL,
                    order_item_id BIGINT UNSIGNED NOT NULL,
                    quantity BIGINT UNSIGNED NOT NULL,
                    status VARCHAR(16) NOT NULL,
                    PRIMARY KEY(merchant_id,order_id,warehouse_id,order_item_id)
                ) ENGINE=InnoDB
                """);

        jdbc.update("""
                INSERT INTO order_fulfillment
                    (id,merchant_id,order_id,warehouse_id,status,packed_by,packed_at,created_at,updated_at)
                VALUES(10,1,20,30,'PACKED',77,'2026-12-01 10:00:00.000',
                       '2026-12-01 09:00:00.000','2026-12-01 10:00:00.000')
                """);
        jdbc.update("""
                INSERT INTO order_fulfillment_item
                    (merchant_id,fulfillment_id,order_id,warehouse_id,order_item_id)
                VALUES(1,10,20,30,101),(1,10,20,30,102)
                """);
        jdbc.update("""
                INSERT INTO sales_order_item_reservation
                    (merchant_id,order_id,warehouse_id,order_item_id,quantity,status)
                VALUES(1,20,30,101,2,'DEDUCTED'),(1,20,30,102,3,'DEDUCTED')
                """);

        String migration = new String(
                new ClassPathResource("db/migration/V40__fulfillment_package_split_and_packing.sql")
                        .getInputStream().readAllBytes(),
                StandardCharsets.UTF_8);
        String marker = "-- Preserve already completed V39 warehouse tasks.";
        int markerPosition = migration.indexOf(marker);
        assertTrue(markerPosition >= 0, "V40 historical backfill section must exist");
        List<String> statements = Arrays.stream(migration.substring(markerPosition).split(";"))
                .map(String::trim)
                .filter(statement -> !statement.isEmpty())
                .toList();
        assertEquals(2, statements.size(), "Expected package-row and package-item backfill statements");

        // Simulate interruption after the package row commits but before its items are backfilled.
        jdbc.execute(statements.get(0));
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM logistics_package WHERE merchant_id=1 AND fulfillment_id=10",
                Integer.class));
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM logistics_package_item", Integer.class));

        // Restart/replay the package statement, then complete the item statement.
        jdbc.execute(statements.get(0));
        jdbc.execute(statements.get(1));

        // A further replay must not duplicate rows and must preserve source quantities.
        jdbc.execute(statements.get(0));
        jdbc.execute(statements.get(1));

        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM logistics_package WHERE merchant_id=1 AND fulfillment_id=10",
                Integer.class));
        assertEquals(2, jdbc.queryForObject(
                "SELECT COUNT(*) FROM logistics_package_item WHERE merchant_id=1 AND fulfillment_id=10",
                Integer.class));
        assertEquals(5L, jdbc.queryForObject(
                "SELECT SUM(quantity) FROM logistics_package_item WHERE merchant_id=1 AND fulfillment_id=10",
                Long.class));
        assertEquals(2L, jdbc.queryForObject("""
                SELECT quantity FROM logistics_package_item
                WHERE merchant_id=1 AND fulfillment_id=10 AND order_item_id=101
                """, Long.class));
        assertEquals(3L, jdbc.queryForObject("""
                SELECT quantity FROM logistics_package_item
                WHERE merchant_id=1 AND fulfillment_id=10 AND order_item_id=102
                """, Long.class));
    }
}
