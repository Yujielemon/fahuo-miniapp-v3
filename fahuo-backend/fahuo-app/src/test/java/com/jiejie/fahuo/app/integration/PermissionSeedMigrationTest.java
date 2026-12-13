package com.jiejie.fahuo.app.integration;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.junit.jupiter.api.Assertions.*;

/**
 * V47 permission seeds: ORDER_WAREHOUSE_ASSIGN / ORDER_FULFILLMENT_REPAIR
 * existed only as @PreAuthorize codes (no sys_permission row, so no role
 * could hold them), and the four LOGISTICS_PACKAGE_* codes were granted
 * only to SUPER_ADMIN. Docker is mandatory (no disabledWithoutDocker) so
 * the CI gate can assert these tests actually ran.
 */
@Testcontainers
class PermissionSeedMigrationTest {
    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.4")
            .withDatabaseName("fahuo_test").withUsername("test").withPassword("test")
            .withEnv("MYSQL_ROOT_HOST", "%");

    private JdbcTemplate freshDatabase() {
        JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(
                MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword()));
        Flyway.configure().dataSource(jdbc.getDataSource())
                .locations("classpath:db/migration")
                .cleanDisabled(false)
                .load()
                .clean();
        return jdbc;
    }

    private void migrate(JdbcTemplate jdbc, String target) {
        var config = Flyway.configure().dataSource(jdbc.getDataSource())
                .locations("classpath:db/migration");
        if (target != null) config.target(MigrationVersion.fromVersion(target));
        config.load().migrate();
    }

    private long role(JdbcTemplate jdbc, long merchantId, String code) {
        jdbc.update("INSERT INTO sys_role(merchant_id,role_code,role_name,status) VALUES(?,?,?,1)",
                merchantId, code, code);
        return jdbc.queryForObject(
                "SELECT id FROM sys_role WHERE merchant_id=? AND role_code=?",
                Long.class, merchantId, code);
    }

    private void grant(JdbcTemplate jdbc, long roleId, String permissionCode) {
        jdbc.update("""
                INSERT IGNORE INTO sys_role_permission(role_id,permission_id)
                SELECT ?,id FROM sys_permission WHERE permission_code=?
                """, roleId, permissionCode);
    }

    private int held(JdbcTemplate jdbc, String roleCode, String permissionCode) {
        return jdbc.queryForObject("""
                SELECT COUNT(*) FROM sys_role r
                JOIN sys_role_permission rp ON rp.role_id=r.id
                JOIN sys_permission p ON p.id=rp.permission_id
                WHERE r.role_code=? AND p.permission_code=? AND p.status=1
                """, Integer.class, roleCode, permissionCode);
    }

    /** Existing-database shape: roles (and a custom shipping role) predate V47. */
    private JdbcTemplate existingDatabaseAtV46() {
        JdbcTemplate jdbc = freshDatabase();
        migrate(jdbc, "46");
        jdbc.update("INSERT INTO sys_merchant(merchant_code,merchant_name) VALUES('perm-test','权限种子测试商家')");
        Long merchantId = jdbc.queryForObject(
                "SELECT id FROM sys_merchant WHERE merchant_code='perm-test'", Long.class);
        role(jdbc, merchantId, "SUPER_ADMIN");
        role(jdbc, merchantId, "ORDER_MANAGER");
        role(jdbc, merchantId, "WAREHOUSE_MANAGER");
        role(jdbc, merchantId, "FINANCE_MANAGER");
        long shipper = role(jdbc, merchantId, "CUSTOM_SHIPPER");
        grant(jdbc, shipper, "LOGISTICS_LABEL_CREATE");
        grant(jdbc, shipper, "SHIPPING_CONFIRM");
        return jdbc;
    }

    @Test
    void seedsOrderPermissionsAndGrantsSuperAdminAndReasonableRoles() {
        JdbcTemplate jdbc = existingDatabaseAtV46();
        assertEquals(0, jdbc.queryForObject("""
                SELECT COUNT(*) FROM sys_permission
                WHERE permission_code IN ('ORDER_WAREHOUSE_ASSIGN','ORDER_FULFILLMENT_REPAIR')
                """, Integer.class));

        migrate(jdbc, null);

        assertEquals(2, jdbc.queryForObject("""
                SELECT COUNT(*) FROM sys_permission
                WHERE permission_code IN ('ORDER_WAREHOUSE_ASSIGN','ORDER_FULFILLMENT_REPAIR')
                  AND status=1
                """, Integer.class));
        // Super admin can finally hold both codes.
        assertEquals(1, held(jdbc, "SUPER_ADMIN", "ORDER_WAREHOUSE_ASSIGN"));
        assertEquals(1, held(jdbc, "SUPER_ADMIN", "ORDER_FULFILLMENT_REPAIR"));
        assertEquals(1, held(jdbc, "ORDER_MANAGER", "ORDER_WAREHOUSE_ASSIGN"));
        assertEquals(1, held(jdbc, "ORDER_MANAGER", "ORDER_FULFILLMENT_REPAIR"));
        assertEquals(1, held(jdbc, "WAREHOUSE_MANAGER", "ORDER_WAREHOUSE_ASSIGN"));
        // Repair stays an order-operations action, not warehouse/finance work.
        assertEquals(0, held(jdbc, "WAREHOUSE_MANAGER", "ORDER_FULFILLMENT_REPAIR"));
        assertEquals(0, held(jdbc, "FINANCE_MANAGER", "ORDER_WAREHOUSE_ASSIGN"));
        assertEquals(0, held(jdbc, "FINANCE_MANAGER", "ORDER_FULFILLMENT_REPAIR"));
    }

    @Test
    void packagePermissionsReachWarehouseAndEquivalentCustomRoles() {
        JdbcTemplate jdbc = existingDatabaseAtV46();
        migrate(jdbc, null);

        for (String code : new String[]{
                "LOGISTICS_PACKAGE_LABEL_CREATE", "LOGISTICS_PACKAGE_LABEL_CANCEL",
                "LOGISTICS_PACKAGE_LABEL_PRINT", "LOGISTICS_PACKAGE_SHIP"}) {
            assertEquals(1, held(jdbc, "SUPER_ADMIN", code), code);
            assertEquals(1, held(jdbc, "WAREHOUSE_MANAGER", code), code);
            assertEquals(0, held(jdbc, "FINANCE_MANAGER", code), code);
        }
        // Custom role parity follows the equivalent single-shipment grant only.
        assertEquals(1, held(jdbc, "CUSTOM_SHIPPER", "LOGISTICS_PACKAGE_LABEL_CREATE"));
        assertEquals(1, held(jdbc, "CUSTOM_SHIPPER", "LOGISTICS_PACKAGE_SHIP"));
        assertEquals(0, held(jdbc, "CUSTOM_SHIPPER", "LOGISTICS_PACKAGE_LABEL_CANCEL"));
        assertEquals(0, held(jdbc, "CUSTOM_SHIPPER", "LOGISTICS_PACKAGE_LABEL_PRINT"));
    }

    @Test
    void migrationSqlIsIdempotentWhenReRun() throws Exception {
        JdbcTemplate jdbc = existingDatabaseAtV46();
        migrate(jdbc, null);
        int permissions = jdbc.queryForObject(
                "SELECT COUNT(*) FROM sys_permission", Integer.class);
        int grants = jdbc.queryForObject(
                "SELECT COUNT(*) FROM sys_role_permission", Integer.class);

        Path sql = Path.of("src/main/resources/db/migration/V47__seed_order_package_permissions.sql");
        if (!Files.exists(sql)) {
            sql = Path.of("fahuo-app/src/main/resources/db/migration/V47__seed_order_package_permissions.sql");
        }
        String script = Files.readString(sql, StandardCharsets.UTF_8)
                .replaceAll("(?m)^--.*$", "");
        for (String statement : script.split(";")) {
            if (!statement.isBlank()) jdbc.execute(statement);
        }

        assertEquals(permissions, jdbc.queryForObject(
                "SELECT COUNT(*) FROM sys_permission", Integer.class));
        assertEquals(grants, jdbc.queryForObject(
                "SELECT COUNT(*) FROM sys_role_permission", Integer.class));
    }
}
