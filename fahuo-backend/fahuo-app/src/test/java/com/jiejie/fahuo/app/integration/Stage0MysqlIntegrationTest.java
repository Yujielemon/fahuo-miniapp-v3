package com.jiejie.fahuo.app.integration;

import com.jiejie.fahuo.app.bootstrap.AuthBootstrapRunner;
import com.jiejie.fahuo.product.ProductManagementService;
import com.jiejie.fahuo.product.ProductBasePriceService;
import java.math.BigDecimal;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.junit.jupiter.api.Assertions.*;

@Testcontainers(disabledWithoutDocker = true)
class Stage0MysqlIntegrationTest {
    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.4")
            .withDatabaseName("fahuo_test").withUsername("test").withPassword("test");

    private JdbcTemplate freshDatabase() {
        JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(
                MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword()));
        // Testcontainers 的应用用户只需要操作容器预建的测试库，不需要 CREATE DATABASE 权限。
        Flyway.configure().dataSource(jdbc.getDataSource())
                .locations("classpath:db/migration")
                .cleanDisabled(false)
                .load()
                .clean();
        return jdbc;
    }

    @Test
    void freshDatabaseMigratesAndBootstrapAssignsExpectedRoles() {
        JdbcTemplate jdbc = freshDatabase();
        Flyway.configure().dataSource(jdbc.getDataSource())
                .locations("classpath:db/migration").load().migrate();

        assertEquals(6, jdbc.queryForObject(
                "SELECT COUNT(*) FROM flyway_schema_history WHERE success=1", Integer.class));

        AuthBootstrapRunner runner = new AuthBootstrapRunner(jdbc, new BCryptPasswordEncoder(),
                "stage0", "阶段0测试商家", "root-admin", "Test-Only-Password-123", "测试管理员");
        assertDoesNotThrow(() -> runner.run(new DefaultApplicationArguments(new String[0])));

        Integer enabledPermissions = jdbc.queryForObject(
                "SELECT COUNT(*) FROM sys_permission WHERE status=1", Integer.class);
        Integer superAdminPermissions = jdbc.queryForObject("""
                SELECT COUNT(*) FROM sys_role_permission rp
                JOIN sys_role r ON r.id=rp.role_id
                JOIN sys_permission p ON p.id=rp.permission_id
                WHERE r.role_code='SUPER_ADMIN' AND p.status=1
                """, Integer.class);
        assertEquals(enabledPermissions, superAdminPermissions);

        assertEquals(6, jdbc.queryForObject("""
                SELECT COUNT(*) FROM sys_role_permission rp
                JOIN sys_role r ON r.id=rp.role_id
                JOIN sys_permission p ON p.id=rp.permission_id
                WHERE r.role_code='PRODUCT_MANAGER'
                  AND p.permission_code IN ('PRODUCT_READ','PRODUCT_CREATE','PRODUCT_UPDATE',
                    'PRODUCT_PUBLISH','PRODUCT_SKU_MANAGE','PRODUCT_CATEGORY_MANAGE')
                """, Integer.class));

        assertEquals(4, jdbc.queryForObject("""
                SELECT COUNT(*) FROM sys_role_permission rp
                JOIN sys_role r ON r.id=rp.role_id
                JOIN sys_permission p ON p.id=rp.permission_id
                WHERE r.role_code='PRODUCT_MANAGER'
                  AND p.permission_code IN ('PRICE_READ','PRICE_RULE_MANAGE','PRICE_ADJUST','PRICE_QUOTE')
                """, Integer.class));
    }

    @Test
    void priceCenterMigrationAddsNullableBasePricesAndRuleHistory() {
        JdbcTemplate jdbc = freshDatabase();
        Flyway.configure().dataSource(jdbc.getDataSource()).locations("classpath:db/migration")
                .load().migrate();

        assertEquals(1, jdbc.queryForObject("""
                SELECT COUNT(*) FROM information_schema.columns
                WHERE table_schema=DATABASE() AND table_name='product' AND column_name='base_price'
                """, Integer.class));
        assertEquals(1, jdbc.queryForObject("""
                SELECT COUNT(*) FROM information_schema.columns
                WHERE table_schema=DATABASE() AND table_name='product_sku' AND column_name='base_price'
                """, Integer.class));
        assertEquals(1, jdbc.queryForObject("""
                SELECT COUNT(*) FROM information_schema.tables
                WHERE table_schema=DATABASE() AND table_name='price_rule'
                """, Integer.class));
        assertEquals(1, jdbc.queryForObject("""
                SELECT COUNT(*) FROM information_schema.tables
                WHERE table_schema=DATABASE() AND table_name='price_rule_history'
                """, Integer.class));
    }

    @Test
    void v5RepairsPermissionsForRolesCreatedAfterV4() {
        JdbcTemplate jdbc = freshDatabase();
        Flyway.configure().dataSource(jdbc.getDataSource()).locations("classpath:db/migration")
                .target(org.flywaydb.core.api.MigrationVersion.fromVersion("4")).load().migrate();
        jdbc.update("INSERT INTO sys_merchant(merchant_code,merchant_name) VALUES('existing','已有商家')");
        Long merchantId = jdbc.queryForObject(
                "SELECT id FROM sys_merchant WHERE merchant_code='existing'", Long.class);
        jdbc.update("INSERT INTO sys_role(merchant_id,role_code,role_name) VALUES(?, 'SUPER_ADMIN','超级管理员'),(?, 'PRODUCT_MANAGER','商品管理员')",
                merchantId, merchantId);
        Flyway.configure().dataSource(jdbc.getDataSource()).locations("classpath:db/migration")
                .load().migrate();
        assertEquals(6, jdbc.queryForObject("""
                SELECT COUNT(*) FROM sys_role_permission rp
                JOIN sys_role r ON r.id=rp.role_id
                JOIN sys_permission p ON p.id=rp.permission_id
                WHERE r.role_code='PRODUCT_MANAGER'
                  AND p.permission_code IN ('PRODUCT_READ','PRODUCT_CREATE','PRODUCT_UPDATE',
                    'PRODUCT_PUBLISH','PRODUCT_SKU_MANAGE','PRODUCT_CATEGORY_MANAGE')
                """, Integer.class));
    }

    @Test
    void productAndSkuBasePricesAreMerchantScopedAndUseTwoDecimalPrecision() {
        JdbcTemplate jdbc = freshDatabase();
        Flyway.configure().dataSource(jdbc.getDataSource()).locations("classpath:db/migration")
                .load().migrate();

        jdbc.update("INSERT INTO sys_merchant(merchant_code,merchant_name) VALUES('price-test','价格测试商家')");
        Long merchantId = jdbc.queryForObject(
                "SELECT id FROM sys_merchant WHERE merchant_code='price-test'", Long.class);
        jdbc.update("INSERT INTO product(merchant_id,style_code,product_name,status,deleted) VALUES(?, 'PRICE-STYLE','价格测试商品',0,0)", merchantId);
        Long productId = jdbc.queryForObject(
                "SELECT id FROM product WHERE merchant_id=? AND style_code='PRICE-STYLE'", Long.class, merchantId);
        jdbc.update("INSERT INTO product_sku(merchant_id,product_id,sku_code,status) VALUES(?, ?, 'PRICE-SKU',1)",
                merchantId, productId);
        Long skuId = jdbc.queryForObject(
                "SELECT id FROM product_sku WHERE merchant_id=? AND product_id=?", Long.class, merchantId, productId);

        ProductBasePriceService prices = new ProductBasePriceService(jdbc);
        prices.setProductBasePrice(merchantId, productId, new BigDecimal("128.50"));
        prices.setSkuBasePrice(merchantId, skuId, new BigDecimal("129.00"));

        assertEquals(new BigDecimal("128.50"), jdbc.queryForObject(
                "SELECT base_price FROM product WHERE merchant_id=? AND id=?",
                BigDecimal.class, merchantId, productId));
        assertEquals(new BigDecimal("129.00"), jdbc.queryForObject(
                "SELECT base_price FROM product_sku WHERE merchant_id=? AND id=?",
                BigDecimal.class, merchantId, skuId));

        assertThrows(RuntimeException.class,
                () -> prices.setProductBasePrice(merchantId, productId, new BigDecimal("-0.01")));
        assertThrows(RuntimeException.class,
                () -> prices.setSkuBasePrice(merchantId, skuId, new BigDecimal("1.234")));
        assertThrows(RuntimeException.class,
                () -> prices.setProductBasePrice(merchantId + 999, productId, new BigDecimal("99.00")));

        prices.setProductBasePrice(merchantId, productId, null);
        assertNull(jdbc.queryForObject(
                "SELECT base_price FROM product WHERE merchant_id=? AND id=?",
                BigDecimal.class, merchantId, productId));
    }

    @Test
    void publishedProductCannotLoseItsLastEnabledSku() {
        JdbcTemplate jdbc = freshDatabase();
        Flyway.configure().dataSource(jdbc.getDataSource()).locations("classpath:db/migration")
                .load().migrate();
        jdbc.update("INSERT INTO sys_merchant(merchant_code,merchant_name) VALUES('sku-test','SKU测试商家')");
        Long merchantId = jdbc.queryForObject(
                "SELECT id FROM sys_merchant WHERE merchant_code='sku-test'", Long.class);
        jdbc.update("INSERT INTO product(merchant_id,style_code,product_name,status,deleted) VALUES(?, 'STYLE-001','测试商品',1,0)", merchantId);
        Long productId = jdbc.queryForObject(
                "SELECT id FROM product WHERE merchant_id=? AND style_code='STYLE-001'", Long.class, merchantId);
        jdbc.update("INSERT INTO product_sku(merchant_id,product_id,sku_code,color_name,size_name,status) VALUES(?, ?, 'SKU-001','黑色','M',1)",
                merchantId, productId);
        Long skuId = jdbc.queryForObject(
                "SELECT id FROM product_sku WHERE merchant_id=? AND product_id=?", Long.class, merchantId, productId);
        ProductManagementService service = new ProductManagementService(jdbc);
        var disable = new ProductManagementService.SkuSaveCommand(
                "SKU-001", "黑色", "M", null, null, 0, 0);
        RuntimeException error = assertThrows(RuntimeException.class,
                () -> service.updateSku(merchantId, skuId, disable));
        assertTrue(error.getMessage().contains("最后一个启用规格"));
        assertEquals(1, jdbc.queryForObject("SELECT status FROM product_sku WHERE id=?", Integer.class, skuId));
    }
}
