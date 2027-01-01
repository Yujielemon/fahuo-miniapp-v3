package com.jiejie.fahuo.app.integration;

import com.jiejie.fahuo.app.bootstrap.AuthBootstrapRunner;
import com.jiejie.fahuo.app.service.WechatConsumerAuthService;
import com.jiejie.fahuo.app.service.CustomerNumberService;
import com.jiejie.fahuo.app.service.ConsumerCartService;
import com.jiejie.fahuo.app.service.ConsumerAddressService;
import com.jiejie.fahuo.app.service.ConsumerOrderService;
import com.jiejie.fahuo.app.service.ConsumerPaymentService;
import com.jiejie.fahuo.app.wechat.WechatPayGateway;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wechat.pay.java.service.payments.model.Transaction;
import com.wechat.pay.java.service.payments.model.TransactionAmount;
import com.wechat.pay.java.service.payments.model.TransactionPayer;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import com.jiejie.fahuo.app.wechat.WechatCodeSessionClient;
import com.jiejie.fahuo.auth.model.ConsumerPrincipal;
import com.jiejie.fahuo.auth.service.JwtTokenService;
import com.jiejie.fahuo.common.exception.BusinessException;
import com.jiejie.fahuo.product.ProductManagementService;
import com.jiejie.fahuo.product.ProductBasePriceService;
import com.jiejie.fahuo.product.PriceRuleService;
import com.jiejie.fahuo.product.PriceRuleService.PriceRuleCommand;
import com.jiejie.fahuo.product.SchemeEPricingService;
import com.jiejie.fahuo.product.ConsumerPriceQuoteService;
import com.jiejie.fahuo.product.SchemeEPriceManagementService;
import java.math.BigDecimal;
import java.util.Base64;
import java.util.Map;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.junit.jupiter.api.Assertions.*;

@Testcontainers(disabledWithoutDocker = true)
class Stage0MysqlIntegrationTest {
    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.4")
            .withDatabaseName("fahuo_test").withUsername("test").withPassword("test")
            .withEnv("MYSQL_ROOT_HOST","%")
            .withTmpFs(Map.of("/var/lib/mysql", "rw,noexec,nosuid,size=4g"));

    @org.junit.jupiter.api.extension.RegisterExtension
    static final MysqlLockDiagnostics DIAGNOSTICS = new MysqlLockDiagnostics(MYSQL);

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
    void kuaidi100CarrierDictionaryContainsProductsCapabilitiesAndCredentialRules() {
        JdbcTemplate jdbc=freshDatabase();
        Flyway.configure().dataSource(jdbc.getDataSource()).locations("classpath:db/migration").load().migrate();
        assertTrue(jdbc.queryForObject("SELECT COUNT(*) FROM logistics_carrier",Integer.class)>=75);
        assertTrue(jdbc.queryForObject("SELECT COUNT(*) FROM logistics_carrier_product",Integer.class)>200);
        assertEquals(1,jdbc.queryForObject("SELECT supports_cod FROM logistics_carrier WHERE carrier_code='shunfeng'",Integer.class));
        assertEquals(1,jdbc.queryForObject("SELECT supports_cancel FROM logistics_carrier WHERE carrier_code='shunfeng'",Integer.class));
        assertEquals(0,jdbc.queryForObject("SELECT supports_cancel FROM logistics_carrier WHERE carrier_code='zhongtong'",Integer.class));
        assertEquals("sf_secret",jdbc.queryForObject("""
                SELECT default_value FROM logistics_carrier_credential_field
                WHERE carrier_code='shunfeng' AND field_code='code'
                """,String.class));
        assertEquals(0,jdbc.queryForObject("""
                SELECT COUNT(*) FROM logistics_carrier_credential_field
                WHERE carrier_code='yundadiantongda' AND field_code='partnerId' AND is_required=1
                """,Integer.class));
        assertEquals(1,jdbc.queryForObject("""
                SELECT COUNT(*) FROM logistics_carrier_credential_field
                WHERE carrier_code='yundadiantongda' AND field_code='code' AND is_required=1
                """,Integer.class));
        assertEquals(0,jdbc.queryForObject("""
                SELECT supports_label_template FROM logistics_carrier WHERE carrier_code='sunjex'
                """,Integer.class));
        assertEquals(0,jdbc.queryForObject("""
                SELECT supports_label_template FROM logistics_carrier WHERE carrier_code='dushisc'
                """,Integer.class));
        assertEquals(1,jdbc.queryForObject("""
                SELECT supports_label_template FROM logistics_carrier WHERE carrier_code='shunfeng'
                """,Integer.class));
    }

    @Test
    void labelOrderListReadsPrintStatusFromWaybillSchema() {
        JdbcTemplate jdbc=freshDatabase();
        Flyway.configure().dataSource(jdbc.getDataSource()).locations("classpath:db/migration").load().migrate();
        var labels=new com.jiejie.fahuo.app.service.Kuaidi100LabelService(
                jdbc,new DataSourceTransactionManager(jdbc.getDataSource()),null,null,null,null,null,
                new ObjectMapper(),"test","","");
        // MySQL resolves selected columns even when no rows match. Regression for
        // querying logistics_label_order.print_status, which does not exist in V34.
        assertTrue(labels.labelOrders(1L,"NOT-FOUND").isEmpty());
    }

    @Test
    void freshDatabaseMigratesAndBootstrapAssignsExpectedRoles() {
        JdbcTemplate jdbc = freshDatabase();
        Flyway.configure().dataSource(jdbc.getDataSource())
                .locations("classpath:db/migration").load().migrate();

        assertEquals(58, jdbc.queryForObject(
                "SELECT COUNT(*) FROM flyway_schema_history WHERE success=1", Integer.class));
        assertEquals(4,jdbc.queryForObject("""
                SELECT COUNT(*) FROM information_schema.tables
                WHERE table_schema=DATABASE() AND table_name IN
                    ('order_fulfillment','order_fulfillment_item','logistics_package','logistics_package_item')
                """,Integer.class));

        assertEquals(1, jdbc.queryForObject("""
                SELECT COUNT(*) FROM information_schema.tables
                WHERE table_schema=DATABASE() AND table_name='payment_transaction'
                """, Integer.class));
        assertEquals(1, jdbc.queryForObject("""
                SELECT COUNT(*) FROM information_schema.columns
                WHERE table_schema=DATABASE() AND table_name='sales_order'
                  AND column_name='payment_review_reason'
                """, Integer.class));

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
    void v33BackfillsCustomerNumbersAndAllocatesTheNextNumber() {
        JdbcTemplate jdbc = freshDatabase();
        Flyway.configure().dataSource(jdbc.getDataSource())
                .locations("classpath:db/migration")
                .target(org.flywaydb.core.api.MigrationVersion.fromVersion("32"))
                .load().migrate();

        jdbc.update("INSERT INTO sys_merchant(merchant_code,merchant_name) VALUES('customer-no-test','客户编号迁移测试')");
        Long merchantId = jdbc.queryForObject(
                "SELECT id FROM sys_merchant WHERE merchant_code='customer-no-test'", Long.class);
        jdbc.update("""
                INSERT INTO customer(merchant_id,wx_openid,display_name,status)
                VALUES(?, 'legacy-openid-001', '旧客户一', 1),
                      (?, 'legacy-openid-002', '旧客户二', 1)
                """, merchantId, merchantId);
        Long firstId = jdbc.queryForObject(
                "SELECT id FROM customer WHERE merchant_id=? AND wx_openid='legacy-openid-001'",
                Long.class, merchantId);
        Long maxId = jdbc.queryForObject(
                "SELECT MAX(id) FROM customer WHERE merchant_id=?", Long.class, merchantId);

        Flyway.configure().dataSource(jdbc.getDataSource())
                .locations("classpath:db/migration").load().migrate();

        assertEquals("KH" + String.format("%06d", firstId), jdbc.queryForObject(
                "SELECT customer_no FROM customer WHERE merchant_id=? AND id=?",
                String.class, merchantId, firstId));

        CustomerNumberService numbers = new CustomerNumberService(jdbc);
        TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(jdbc.getDataSource()));
        String next = tx.execute(status -> numbers.nextCustomerNo(merchantId));
        assertEquals("KH" + String.format("%06d", maxId + 1), next);
    }

    @Test
    void v14UpgradesV13AndGrantsRefundPermissionsToExistingSuperAdmin() {
        JdbcTemplate jdbc = freshDatabase();
        Flyway.configure().dataSource(jdbc.getDataSource()).locations("classpath:db/migration")
                .target(org.flywaydb.core.api.MigrationVersion.fromVersion("13")).load().migrate();
        jdbc.update("INSERT INTO sys_merchant(merchant_code,merchant_name) VALUES('refund-upgrade','退款升级测试')");
        Long id=jdbc.queryForObject("SELECT id FROM sys_merchant WHERE merchant_code='refund-upgrade'",Long.class);
        jdbc.update("INSERT INTO sys_role(merchant_id,role_code,role_name) VALUES(?,'SUPER_ADMIN','超级管理员'),(?,'PRODUCT_MANAGER','商品管理员')",id,id);
        Flyway.configure().dataSource(jdbc.getDataSource()).locations("classpath:db/migration").load().migrate();
        assertEquals(2,jdbc.queryForObject("""
                SELECT COUNT(*) FROM sys_role_permission rp JOIN sys_role r ON r.id=rp.role_id
                JOIN sys_permission p ON p.id=rp.permission_id
                WHERE r.merchant_id=? AND r.role_code='SUPER_ADMIN' AND p.permission_code IN ('REFUND_READ','REFUND_MANAGE')
                """,Integer.class,id));
        assertEquals(0,jdbc.queryForObject("""
                SELECT COUNT(*) FROM sys_role_permission rp JOIN sys_role r ON r.id=rp.role_id
                JOIN sys_permission p ON p.id=rp.permission_id
                WHERE r.merchant_id=? AND r.role_code='PRODUCT_MANAGER' AND p.permission_code IN ('REFUND_READ','REFUND_MANAGE')
                """,Integer.class,id));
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

        assertEquals("UNSPECIFIED", jdbc.queryForObject("""
                SELECT column_default FROM information_schema.columns
                WHERE table_schema=DATABASE() AND table_name='price_rule'
                  AND column_name='stacking_policy'
                """, String.class));
    }

    @Test
    void v6UpgradePreservesExistingProductAndSkuRows() {
        JdbcTemplate jdbc = freshDatabase();
        Flyway.configure().dataSource(jdbc.getDataSource())
                .locations("classpath:db/migration")
                .target(org.flywaydb.core.api.MigrationVersion.fromVersion("5"))
                .load().migrate();

        jdbc.update("INSERT INTO sys_merchant(merchant_code,merchant_name) VALUES('v6-upgrade','V6升级测试')");
        Long merchantId = jdbc.queryForObject(
                "SELECT id FROM sys_merchant WHERE merchant_code='v6-upgrade'", Long.class);
        jdbc.update("INSERT INTO product(merchant_id,style_code,product_name,status,deleted) VALUES(?, 'OLD-STYLE','旧商品',0,0)",
                merchantId);
        Long productId = jdbc.queryForObject(
                "SELECT id FROM product WHERE merchant_id=? AND style_code='OLD-STYLE'",
                Long.class, merchantId);
        jdbc.update("INSERT INTO product_sku(merchant_id,product_id,sku_code,status) VALUES(?, ?, 'OLD-SKU',1)",
                merchantId, productId);

        Flyway.configure().dataSource(jdbc.getDataSource())
                .locations("classpath:db/migration").load().migrate();

        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM product WHERE merchant_id=? AND id=? AND style_code='OLD-STYLE'",
                Integer.class, merchantId, productId));
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM product_sku WHERE merchant_id=? AND product_id=? AND sku_code='OLD-SKU'",
                Integer.class, merchantId, productId));
        assertNull(jdbc.queryForObject(
                "SELECT base_price FROM product WHERE merchant_id=? AND id=?",
                BigDecimal.class, merchantId, productId));
        assertNull(jdbc.queryForObject(
                "SELECT base_price FROM product_sku WHERE merchant_id=? AND product_id=?",
                BigDecimal.class, merchantId, productId));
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
    void priceRuleCrudKeepsVersionedHistoryAndValidatesRuleJson() {
        JdbcTemplate jdbc = freshDatabase();
        Flyway.configure().dataSource(jdbc.getDataSource()).locations("classpath:db/migration")
                .load().migrate();
        jdbc.update("INSERT INTO sys_merchant(merchant_code,merchant_name) VALUES('rule-test','规则测试商家')");
        Long merchantId = jdbc.queryForObject(
                "SELECT id FROM sys_merchant WHERE merchant_code='rule-test'", Long.class);
        PriceRuleService service = new PriceRuleService(jdbc);

        PriceRuleCommand first = new PriceRuleCommand(
                "RULE-001", "测试规则", "TEST_RULE", "TEST_SCOPE",
                "{\"productIds\":[1]}", "{\"minQuantity\":2}", "{\"price\":12.50}",
                10, "EXCLUSIVE", null, null);
        long ruleId = service.create(merchantId, 1L, first);
        assertEquals(1, service.get(merchantId, ruleId).version());
        assertEquals(0, service.get(merchantId, ruleId).status());

        PriceRuleCommand changed = new PriceRuleCommand(
                "RULE-001", "测试规则已修改", "TEST_RULE", "TEST_SCOPE",
                "{\"productIds\":[1,2]}", "{\"minQuantity\":3}", "{\"price\":11.50}",
                20, "STACKABLE", null, null);
        service.update(merchantId, 1L, ruleId, changed);
        service.setStatus(merchantId, 1L, ruleId, 1);

        var current = service.get(merchantId, ruleId);
        assertEquals(3, current.version());
        assertEquals(1, current.status());
        var history = service.history(merchantId, ruleId);
        assertEquals(3, history.size());
        assertEquals("ENABLE", history.get(0).changeType());
        assertEquals("UPDATE", history.get(1).changeType());
        assertEquals("CREATE", history.get(2).changeType());
        assertNotNull(history.get(1).beforeSnapshot());
        assertNotNull(history.get(1).afterSnapshot());

        PriceRuleCommand invalidJson = new PriceRuleCommand(
                "RULE-002", "错误 JSON", "TEST_RULE", "TEST_SCOPE",
                "{bad-json}", "{}", "{}", 0, "EXCLUSIVE", null, null);
        assertThrows(RuntimeException.class, () -> service.create(merchantId, 1L, invalidJson));

        PriceRuleCommand invalidPeriod = new PriceRuleCommand(
                "RULE-003", "错误时间", "TEST_RULE", "TEST_SCOPE",
                "{}", "{}", "{}", 0, "EXCLUSIVE",
                java.time.LocalDateTime.parse("2026-12-10T00:00:00"),
                java.time.LocalDateTime.parse("2026-12-09T00:00:00"));
        assertThrows(RuntimeException.class, () -> service.create(merchantId, 1L, invalidPeriod));
    }

    @Test
    void schemeEStoresCustomerSpecificAndLivestreamPricesForProductAndSkuScopes() {
        JdbcTemplate jdbc = freshDatabase();
        Flyway.configure().dataSource(jdbc.getDataSource())
                .locations("classpath:db/migration").load().migrate();

        jdbc.update("INSERT INTO sys_merchant(merchant_code,merchant_name) VALUES('scheme-e','方案E测试商家')");
        Long merchantId = jdbc.queryForObject(
                "SELECT id FROM sys_merchant WHERE merchant_code='scheme-e'", Long.class);
        jdbc.update("""
                INSERT INTO product(merchant_id,style_code,product_name,status,deleted)
                VALUES(?, 'E-STYLE', '方案E商品', 1, 0)
                """, merchantId);
        Long productId = jdbc.queryForObject(
                "SELECT id FROM product WHERE merchant_id=? AND style_code='E-STYLE'",
                Long.class, merchantId);
        jdbc.update("""
                INSERT INTO product_sku(merchant_id,product_id,sku_code,color_name,size_name,status)
                VALUES(?, ?, 'E-SKU-XL', '黑色', 'XL', 1)
                """, merchantId, productId);
        Long skuId = jdbc.queryForObject(
                "SELECT id FROM product_sku WHERE merchant_id=? AND sku_code='E-SKU-XL'",
                Long.class, merchantId);
        jdbc.update("""
                INSERT INTO customer(merchant_id,customer_no,wx_openid,display_name,status)
                VALUES(?, 'KHSCHEME001', 'scheme-e-openid', '方案E专属客户', 1)
                """, merchantId);
        Long customerId = jdbc.queryForObject(
                "SELECT id FROM customer WHERE merchant_id=? AND wx_openid='scheme-e-openid'",
                Long.class, merchantId);

        jdbc.update("""
                INSERT INTO customer_product_price
                  (merchant_id,customer_id,product_id,sku_id,price,status)
                VALUES (?, ?, ?, NULL, 99.00, 1), (?, ?, ?, ?, 109.00, 1)
                """, merchantId, customerId, productId,
                merchantId, customerId, productId, skuId);
        assertEquals(2, jdbc.queryForObject("""
                SELECT COUNT(*) FROM customer_product_price
                WHERE merchant_id=? AND customer_id=? AND product_id=? AND status=1
                """, Integer.class, merchantId, customerId, productId));

        jdbc.update("""
                INSERT INTO livestream_price_activity
                  (merchant_id,activity_code,activity_name,starts_at,ends_at,status)
                VALUES (?, 'LIVE-001', '方案E直播活动',
                        '2026-12-06 10:00:00.000', '2026-12-06 11:00:00.000', 1)
                """, merchantId);
        Long activityId = jdbc.queryForObject(
                "SELECT id FROM livestream_price_activity WHERE merchant_id=? AND activity_code='LIVE-001'",
                Long.class, merchantId);
        jdbc.update("""
                INSERT INTO livestream_price_activity_item
                  (merchant_id,activity_id,product_id,sku_id,activity_price)
                VALUES (?, ?, ?, NULL, 89.00), (?, ?, ?, ?, 95.00)
                """, merchantId, activityId, productId,
                merchantId, activityId, productId, skuId);
        assertEquals(2, jdbc.queryForObject("""
                SELECT COUNT(*) FROM livestream_price_activity_item
                WHERE merchant_id=? AND activity_id=?
                """, Integer.class, merchantId, activityId));

        assertThrows(RuntimeException.class, () -> jdbc.update("""
                INSERT INTO livestream_price_activity_item
                  (merchant_id,activity_id,product_id,sku_id,activity_price)
                VALUES (?, ?, ?, NULL, 88.00)
                """, merchantId, activityId, productId));
        assertThrows(RuntimeException.class, () -> jdbc.update("""
                INSERT INTO livestream_price_activity
                  (merchant_id,activity_code,activity_name,starts_at,ends_at,status)
                VALUES (?, 'LIVE-BAD', '无效时间活动',
                        '2026-12-06 12:00:00.000', '2026-12-06 11:00:00.000', 1)
                """, merchantId));
    }

    @Test
    void schemeEQuoteChoosesTheLowerCustomerOrLivestreamPriceAndHandlesEqualPrices() {
        JdbcTemplate jdbc = freshDatabase();
        Flyway.configure().dataSource(jdbc.getDataSource())
                .locations("classpath:db/migration").load().migrate();

        jdbc.update("INSERT INTO sys_merchant(merchant_code,merchant_name) VALUES('quote-test','价格试算测试')");
        Long merchantId = jdbc.queryForObject(
                "SELECT id FROM sys_merchant WHERE merchant_code='quote-test'", Long.class);
        jdbc.update("""
                INSERT INTO product(merchant_id,style_code,product_name,status,deleted,base_price)
                VALUES(?, 'QUOTE-STYLE', '价格试算商品', 1, 0, 100.00)
                """, merchantId);
        Long productId = jdbc.queryForObject(
                "SELECT id FROM product WHERE merchant_id=? AND style_code='QUOTE-STYLE'",
                Long.class, merchantId);
        jdbc.update("""
                INSERT INTO product_sku(merchant_id,product_id,sku_code,status,base_price)
                VALUES(?, ?, 'QUOTE-SKU', 1, 110.00)
                """, merchantId, productId);
        Long skuId = jdbc.queryForObject(
                "SELECT id FROM product_sku WHERE merchant_id=? AND sku_code='QUOTE-SKU'",
                Long.class, merchantId);
        jdbc.update("""
                INSERT INTO customer(merchant_id,customer_no,wx_openid,display_name,status)
                VALUES(?, 'KHQUOTE001', 'quote-openid', '专属客户', 1)
                """, merchantId);
        Long customerId = jdbc.queryForObject(
                "SELECT id FROM customer WHERE merchant_id=? AND wx_openid='quote-openid'",
                Long.class, merchantId);
        jdbc.update("""
                INSERT INTO customer_product_price
                  (merchant_id,customer_id,product_id,sku_id,price,status)
                VALUES (?, ?, ?, NULL, 90.00, 1), (?, ?, ?, ?, 95.00, 1)
                """, merchantId, customerId, productId,
                merchantId, customerId, productId, skuId);
        jdbc.update("""
                INSERT INTO livestream_price_activity
                  (merchant_id,activity_code,activity_name,starts_at,ends_at,status)
                VALUES (?, 'QUOTE-LIVE', '试算直播',
                        '2026-12-06 10:00:00.000', '2026-12-06 11:00:00.000', 1)
                """, merchantId);
        Long activityId = jdbc.queryForObject(
                "SELECT id FROM livestream_price_activity WHERE merchant_id=? AND activity_code='QUOTE-LIVE'",
                Long.class, merchantId);
        jdbc.update("""
                INSERT INTO livestream_price_activity_item
                  (merchant_id,activity_id,product_id,sku_id,activity_price)
                VALUES (?, ?, ?, NULL, 80.00), (?, ?, ?, ?, 85.00)
                """, merchantId, activityId, productId,
                merchantId, activityId, productId, skuId);

        SchemeEPricingService pricing = new SchemeEPricingService(jdbc);
        java.time.LocalDateTime duringLive = java.time.LocalDateTime.parse("2026-12-06T10:30:00");
        var baseQuote = pricing.quote(merchantId, skuId, null, null, duringLive);
        assertEquals(new BigDecimal("110.00"), baseQuote.finalPrice());
        assertEquals("SKU_BASE", baseQuote.priceSource());

        var customerQuote = pricing.quote(merchantId, skuId, customerId, null, duringLive);
        assertEquals(new BigDecimal("95.00"), customerQuote.finalPrice());
        assertEquals("CUSTOMER_SPECIAL", customerQuote.priceSource());

        var liveQuote = pricing.quote(merchantId, skuId, null, activityId, duringLive);
        assertEquals(new BigDecimal("85.00"), liveQuote.finalPrice());
        assertEquals("LIVESTREAM_ACTIVITY", liveQuote.priceSource());

        var lowerLivestreamQuote = pricing.quote(merchantId, skuId, customerId, activityId, duringLive);
        assertEquals(new BigDecimal("85.00"), lowerLivestreamQuote.finalPrice());
        assertEquals("LIVESTREAM_ACTIVITY", lowerLivestreamQuote.priceSource());
        assertFalse(lowerLivestreamQuote.resolutionRequired());
        assertNull(lowerLivestreamQuote.resolutionReason());

        jdbc.update("""
                UPDATE customer_product_price SET price=75.00
                WHERE merchant_id=? AND customer_id=? AND product_id=? AND sku_id=? AND status=1
                """, merchantId, customerId, productId, skuId);
        var lowerCustomerQuote = pricing.quote(merchantId, skuId, customerId, activityId, duringLive);
        assertEquals(new BigDecimal("75.00"), lowerCustomerQuote.finalPrice());
        assertEquals("CUSTOMER_SPECIAL", lowerCustomerQuote.priceSource());
        assertFalse(lowerCustomerQuote.resolutionRequired());

        jdbc.update("""
                UPDATE customer_product_price SET price=85.00
                WHERE merchant_id=? AND customer_id=? AND product_id=? AND sku_id=? AND status=1
                """, merchantId, customerId, productId, skuId);
        var equalPriceQuote = pricing.quote(merchantId, skuId, customerId, activityId, duringLive);
        assertEquals(new BigDecimal("85.00"), equalPriceQuote.finalPrice());
        assertEquals("CUSTOMER_AND_LIVESTREAM", equalPriceQuote.priceSource());
        assertFalse(equalPriceQuote.resolutionRequired());

        jdbc.update("UPDATE product_sku SET base_price=NULL WHERE merchant_id=? AND id=?",
                merchantId, skuId);
        var inheritedQuote = pricing.quote(merchantId, skuId, null, null, duringLive);
        assertEquals(new BigDecimal("100.00"), inheritedQuote.finalPrice());
        assertEquals("PRODUCT_BASE", inheritedQuote.priceSource());

        var afterLiveQuote = pricing.quote(
                merchantId, skuId, null, activityId,
                java.time.LocalDateTime.parse("2026-12-06T11:00:00"));
        assertEquals(new BigDecimal("100.00"), afterLiveQuote.finalPrice());
        assertEquals("PRODUCT_BASE", afterLiveQuote.priceSource());
        assertNull(afterLiveQuote.livestreamPrice());
    }

    @Test
    void schemeECustomerPricesAndLivestreamActivitiesCanBeManagedSafely() {
        JdbcTemplate jdbc = freshDatabase();
        Flyway.configure().dataSource(jdbc.getDataSource())
                .locations("classpath:db/migration").load().migrate();

        jdbc.update("INSERT INTO sys_merchant(merchant_code,merchant_name) VALUES('manage-e','管理测试商家')");
        Long merchantId = jdbc.queryForObject(
                "SELECT id FROM sys_merchant WHERE merchant_code='manage-e'", Long.class);
        jdbc.update("""
                INSERT INTO product(merchant_id,style_code,product_name,status,deleted)
                VALUES(?, 'MANAGE-STYLE', '管理测试商品', 1, 0)
                """, merchantId);
        Long productId = jdbc.queryForObject(
                "SELECT id FROM product WHERE merchant_id=? AND style_code='MANAGE-STYLE'",
                Long.class, merchantId);
        jdbc.update("""
                INSERT INTO product_sku(merchant_id,product_id,sku_code,status)
                VALUES(?, ?, 'MANAGE-SKU', 1)
                """, merchantId, productId);
        Long skuId = jdbc.queryForObject(
                "SELECT id FROM product_sku WHERE merchant_id=? AND sku_code='MANAGE-SKU'",
                Long.class, merchantId);
        jdbc.update("""
                INSERT INTO customer(merchant_id,customer_no,wx_openid,display_name,status)
                VALUES(?, 'KHMANAGE001', 'manage-openid', '价格管理客户', 1)
                """, merchantId);
        Long customerId = jdbc.queryForObject(
                "SELECT id FROM customer WHERE merchant_id=? AND wx_openid='manage-openid'",
                Long.class, merchantId);

        SchemeEPriceManagementService management = new SchemeEPriceManagementService(jdbc);
        var customerPrice = new SchemeEPriceManagementService.CustomerPriceCommand(
                customerId, productId, skuId, new BigDecimal("88.00"), null, null, 1);
        long customerPriceId = management.createCustomerPrice(merchantId, 1L, customerPrice);
        assertEquals(1, management.listCustomerPrices(merchantId, customerId, productId, 1).size());
        assertThrows(RuntimeException.class,
                () -> management.createCustomerPrice(merchantId, 1L, customerPrice));
        management.setCustomerPriceStatus(merchantId, 1L, customerPriceId, 0);
        assertEquals(0, management.listCustomerPrices(merchantId, customerId, productId, 1).size());

        java.time.LocalDateTime startsAt = java.time.LocalDateTime.now().plusHours(1);
        java.time.LocalDateTime endsAt = startsAt.plusHours(2);
        var item = new SchemeEPriceManagementService.LivestreamActivityItemCommand(
                productId, skuId, new BigDecimal("79.00"));
        var activity = new SchemeEPriceManagementService.LivestreamActivityCommand(
                "MANAGE-LIVE-1", "管理测试直播", startsAt, endsAt, java.util.List.of(item));
        long activityId = management.createLivestreamActivity(merchantId, 1L, activity);
        assertEquals(1, management.getLivestreamActivity(merchantId, activityId).items().size());
        management.setLivestreamActivityStatus(merchantId, 1L, activityId, 1);
        assertEquals(1, management.listLivestreamActivities(merchantId, 1).size());

        var overlapping = new SchemeEPriceManagementService.LivestreamActivityCommand(
                "MANAGE-LIVE-2", "冲突直播", startsAt.plusMinutes(30), endsAt.plusMinutes(30),
                java.util.List.of(item));
        long conflictingActivityId = management.createLivestreamActivity(merchantId, 1L, overlapping);
        assertThrows(RuntimeException.class,
                () -> management.setLivestreamActivityStatus(merchantId, 1L, conflictingActivityId, 1));
    }

    @Test
    void consumerQuoteCalculatesMultipleItemsUsingServerTimeAndReportsMissingPrices() {
        JdbcTemplate jdbc = freshDatabase();
        Flyway.configure().dataSource(jdbc.getDataSource())
                .locations("classpath:db/migration").load().migrate();

        jdbc.update("INSERT INTO sys_merchant(merchant_code,merchant_name) VALUES('consumer-quote','消费者报价测试')");
        Long merchantId = jdbc.queryForObject(
                "SELECT id FROM sys_merchant WHERE merchant_code='consumer-quote'", Long.class);
        jdbc.update("""
                INSERT INTO product(merchant_id,style_code,product_name,status,deleted,base_price)
                VALUES(?, 'CONSUMER-STYLE', '消费者报价商品', 1, 0, 100.00)
                """, merchantId);
        Long productId = jdbc.queryForObject(
                "SELECT id FROM product WHERE merchant_id=? AND style_code='CONSUMER-STYLE'",
                Long.class, merchantId);
        jdbc.update("""
                INSERT INTO product_sku(merchant_id,product_id,sku_code,status,base_price)
                VALUES(?, ?, 'CONSUMER-LIVE-SKU', 1, 110.00),
                       (?, ?, 'CONSUMER-INHERIT-SKU', 1, NULL)
                """, merchantId, productId, merchantId, productId);
        Long liveSkuId = jdbc.queryForObject(
                "SELECT id FROM product_sku WHERE merchant_id=? AND sku_code='CONSUMER-LIVE-SKU'",
                Long.class, merchantId);
        Long inheritedSkuId = jdbc.queryForObject(
                "SELECT id FROM product_sku WHERE merchant_id=? AND sku_code='CONSUMER-INHERIT-SKU'",
                Long.class, merchantId);

        java.time.LocalDateTime now = java.time.LocalDateTime.now();
        jdbc.update("""
                INSERT INTO livestream_price_activity
                  (merchant_id,activity_code,activity_name,starts_at,ends_at,status)
                VALUES (?, 'CONSUMER-LIVE', '消费者报价直播',
                        ?, ?, 1)
                """, merchantId,
                java.sql.Timestamp.valueOf(now.minusMinutes(5)),
                java.sql.Timestamp.valueOf(now.plusHours(1)));
        Long activityId = jdbc.queryForObject(
                "SELECT id FROM livestream_price_activity WHERE merchant_id=? AND activity_code='CONSUMER-LIVE'",
                Long.class, merchantId);
        jdbc.update("""
                INSERT INTO livestream_price_activity_item
                  (merchant_id,activity_id,product_id,sku_id,activity_price)
                VALUES (?, ?, ?, ?, 85.00)
                """, merchantId, activityId, productId, liveSkuId);

        ConsumerPriceQuoteService quotes = new ConsumerPriceQuoteService(
                jdbc, new SchemeEPricingService(jdbc), "consumer-quote");
        var result = quotes.quote(java.util.List.of(
                new ConsumerPriceQuoteService.QuoteItemCommand(liveSkuId, 2, activityId),
                new ConsumerPriceQuoteService.QuoteItemCommand(inheritedSkuId, 1, null)
        ));

        assertEquals("READY", result.status());
        assertEquals(new BigDecimal("270.00"), result.totalAmount());
        assertEquals(2, result.items().size());
        assertEquals(new BigDecimal("85.00"), result.items().get(0).unitPrice());
        assertEquals(new BigDecimal("170.00"), result.items().get(0).lineAmount());
        assertEquals("LIVESTREAM_ACTIVITY", result.items().get(0).priceSource());
        assertEquals(new BigDecimal("100.00"), result.items().get(1).unitPrice());
        assertEquals("PRODUCT_BASE", result.items().get(1).priceSource());

        jdbc.update("""
                INSERT INTO product(merchant_id,style_code,product_name,status,deleted,base_price)
                VALUES(?, 'NO-PRICE-STYLE', '未配置价格商品', 1, 0, NULL)
                """, merchantId);
        Long noPriceProductId = jdbc.queryForObject(
                "SELECT id FROM product WHERE merchant_id=? AND style_code='NO-PRICE-STYLE'",
                Long.class, merchantId);
        jdbc.update("""
                INSERT INTO product_sku(merchant_id,product_id,sku_code,status,base_price)
                VALUES(?, ?, 'NO-PRICE-SKU', 1, NULL)
                """, merchantId, noPriceProductId);
        Long noPriceSkuId = jdbc.queryForObject(
                "SELECT id FROM product_sku WHERE merchant_id=? AND sku_code='NO-PRICE-SKU'",
                Long.class, merchantId);

        var unavailable = quotes.quote(java.util.List.of(
                new ConsumerPriceQuoteService.QuoteItemCommand(noPriceSkuId, 1, null)));
        assertEquals("PRICE_UNAVAILABLE", unavailable.status());
        assertNull(unavailable.totalAmount());
        assertFalse(unavailable.items().get(0).priceAvailable());
        assertEquals("BASE_PRICE_NOT_CONFIGURED", unavailable.items().get(0).unavailableReason());

        assertThrows(RuntimeException.class, () -> quotes.quote(java.util.List.of(
                new ConsumerPriceQuoteService.QuoteItemCommand(liveSkuId, 1000, activityId))));
    }

    @Test
    void wechatLoginBindsOpenIdCreatesCustomerAndRotatesRefreshTokens() {
        JdbcTemplate jdbc = freshDatabase();
        Flyway.configure().dataSource(jdbc.getDataSource())
                .locations("classpath:db/migration").load().migrate();

        jdbc.update("INSERT INTO sys_merchant(merchant_code,merchant_name) VALUES('wechat-auth-test','微信登录测试商家')");
        Long merchantId = jdbc.queryForObject(
                "SELECT id FROM sys_merchant WHERE merchant_code='wechat-auth-test'", Long.class);

        JwtTokenService jwt = new JwtTokenService(
                Base64.getEncoder().encodeToString(new byte[32]), "wechat-auth-test", 15, 7);
        WechatCodeSessionClient wechat = code -> {
            assertTrue(code.startsWith("one-time-code"));
            return new WechatCodeSessionClient.WechatCodeSession(
                    "openid-consumer-001", "session-key-must-not-leave-server", "unionid-consumer-001");
        };
        WechatConsumerAuthService auth = new WechatConsumerAuthService(
                jdbc, jwt, wechat, new CustomerNumberService(jdbc), "wechat-auth-test");

        var firstLogin = auth.login("one-time-code-1", "127.0.0.1", "JUnit");
        assertEquals("Bearer", firstLogin.tokenType());
        assertEquals("微信用户", firstLogin.user().displayName());
        assertEquals("KH" + String.format("%06d", firstLogin.user().customerId()), firstLogin.user().customerNo());
        assertNull(firstLogin.user().avatarUrl());
        assertNull(firstLogin.user().phone());
        assertFalse(firstLogin.toString().contains("session-key-must-not-leave-server"));

        Long customerId = firstLogin.user().customerId();
        assertEquals(1, jdbc.queryForObject("""
                SELECT COUNT(*) FROM customer
                WHERE merchant_id=? AND id=? AND wx_openid='openid-consumer-001'
                  AND unionid='unionid-consumer-001' AND status=1 AND customer_no=?
                """, Integer.class, merchantId, customerId, firstLogin.user().customerNo()));

        Object parsedPrincipal = jwt.parsePrincipal(firstLogin.accessToken());
        assertInstanceOf(ConsumerPrincipal.class, parsedPrincipal);
        assertThrows(IllegalArgumentException.class,
                () -> jwt.parseAccessToken(firstLogin.accessToken()));
        ConsumerPrincipal principal = (ConsumerPrincipal) parsedPrincipal;
        assertEquals(customerId, principal.customerId());
        assertEquals(merchantId, principal.merchantId());
        assertEquals(firstLogin.user(), auth.profile(principal));

        // Repeated login for the same OpenID must reuse the same customer.
        var secondLogin = auth.login("one-time-code-2", "127.0.0.1", "JUnit");
        assertEquals(customerId, secondLogin.user().customerId());
        assertEquals(firstLogin.user().customerNo(), secondLogin.user().customerNo());
        assertEquals(1, jdbc.queryForObject("""
                SELECT COUNT(*) FROM customer
                WHERE merchant_id=? AND wx_openid='openid-consumer-001'
                """, Integer.class, merchantId));

        // Authenticated quotes now pass the server-derived customer ID into Scheme E.
        jdbc.update("""
                INSERT INTO product(merchant_id,style_code,product_name,status,deleted,base_price)
                VALUES(?, 'WECHAT-STYLE', '微信身份专属价测试商品', 1, 0, 100.00)
                """, merchantId);
        Long productId = jdbc.queryForObject(
                "SELECT id FROM product WHERE merchant_id=? AND style_code='WECHAT-STYLE'",
                Long.class, merchantId);
        jdbc.update("""
                INSERT INTO product_sku(merchant_id,product_id,sku_code,status,base_price)
                VALUES(?, ?, 'WECHAT-SKU', 1, 110.00)
                """, merchantId, productId);
        Long skuId = jdbc.queryForObject(
                "SELECT id FROM product_sku WHERE merchant_id=? AND sku_code='WECHAT-SKU'",
                Long.class, merchantId);
        jdbc.update("""
                INSERT INTO customer_product_price
                    (merchant_id,customer_id,product_id,sku_id,price,status)
                VALUES (?, ?, ?, ?, 79.00, 1)
                """, merchantId, customerId, productId, skuId);

        ConsumerPriceQuoteService quotes = new ConsumerPriceQuoteService(
                jdbc, new SchemeEPricingService(jdbc), "wechat-auth-test");
        var anonymousQuote = quotes.quote(java.util.List.of(
                new ConsumerPriceQuoteService.QuoteItemCommand(skuId, 1, null)));
        var authenticatedQuote = quotes.quote(java.util.List.of(
                new ConsumerPriceQuoteService.QuoteItemCommand(skuId, 1, null)
                ), customerId, merchantId);
        assertEquals(new BigDecimal("110.00"), anonymousQuote.items().get(0).unitPrice());
        assertEquals(new BigDecimal("79.00"), authenticatedQuote.items().get(0).unitPrice());
        assertEquals("CUSTOMER_SPECIAL", authenticatedQuote.items().get(0).priceSource());

        assertThrows(BusinessException.class, () -> quotes.quote(
                java.util.List.of(new ConsumerPriceQuoteService.QuoteItemCommand(skuId, 1, null)),
                customerId, merchantId + 1));

        jdbc.update("""
                INSERT INTO sys_staff(merchant_id,username,password_hash,display_name,status,failed_login_count,password_changed_at)
                VALUES(?,'customer-test-admin','test-only-hash','测试管理员',1,0,NOW(3))
                """,merchantId);
        long actor=jdbc.queryForObject("SELECT id FROM sys_staff WHERE merchant_id=? AND username='customer-test-admin'",Long.class,merchantId);
        var customers=new com.jiejie.fahuo.app.service.AdminCustomerService(jdbc,new DataSourceTransactionManager(jdbc.getDataSource()),new com.jiejie.fahuo.system.service.OperationLogService(jdbc));
        var edited=customers.edit(merchantId,customerId,actor,new com.jiejie.fahuo.app.service.AdminCustomerService.ProfileCommand("常客A","VIP","内部备注",java.util.List.of("直播","直播","复购")));
        assertEquals(java.util.List.of("直播","复购"),edited.tags());
        assertTrue(edited.wechatBound());
        assertEquals(1L,edited.activePriceCount());
        assertEquals(1L,customers.list(merchantId,null,"常客",1,"VIP","复购",1,20).total());
        assertEquals(1L,customers.list(merchantId,null,firstLogin.user().customerNo(),null,null,null,null,1,20).total());
        assertEquals(0L,customers.list(merchantId+1,null,null,null,null,null,1,20).total());
        assertThrows(BusinessException.class,()->customers.get(merchantId+1,customerId));
        assertThrows(BusinessException.class,()->customers.edit(merchantId+1,customerId,actor,new com.jiejie.fahuo.app.service.AdminCustomerService.ProfileCommand(null,null,null,java.util.List.of())));
        assertNull(customers.phone(merchantId,customerId,actor).phone());
        assertEquals("微信用户",auth.profile(principal).displayName());
        var updatedProfile = auth.updateProfile(principal, "真机测试用户");
        assertEquals("真机测试用户", updatedProfile.displayName());
        var updatedAvatar = auth.updateAvatar(principal,
                "/uploads/customers/" + merchantId + "/avatar/test-avatar.png");
        assertTrue(updatedAvatar.avatarUrl().contains("/uploads/customers/"));
        assertEquals("真机测试用户", auth.profile(principal).displayName());
        assertEquals(new BigDecimal("79.00"),quotes.quote(java.util.List.of(new ConsumerPriceQuoteService.QuoteItemCommand(skuId,1,null)),customerId,merchantId).items().get(0).unitPrice());
        // Refresh tokens are opaque, stored only as SHA-256 hashes, and rotate once.
        var refreshed = auth.refresh(firstLogin.refreshToken(), "127.0.0.1", "JUnit");
        assertNotEquals(firstLogin.refreshToken(), refreshed.refreshToken());
        assertThrows(BusinessException.class,
                () -> auth.refresh(firstLogin.refreshToken(), "127.0.0.1", "JUnit"));
        auth.logout(refreshed.refreshToken(), principal);
        assertThrows(BusinessException.class,
                () -> auth.refresh(refreshed.refreshToken(), "127.0.0.1", "JUnit"));

        assertEquals(0, jdbc.queryForObject("""
                SELECT COUNT(*) FROM customer_refresh_token
                WHERE customer_id=? AND token_hash=?
                """, Integer.class, customerId, refreshed.refreshToken()));
        var filter=new com.jiejie.fahuo.auth.security.JwtAuthenticationFilter(jwt,jdbc);
        assertTrue(filter.isCurrentConsumer(principal));
        assertEquals(0,customers.status(merchantId,customerId,actor,0).status());
        assertFalse(filter.isCurrentConsumer(principal));
        assertThrows(BusinessException.class,()->auth.login("one-time-code-disabled",null,null));
        assertThrows(BusinessException.class,()->auth.refresh(secondLogin.refreshToken(),null,null));
        assertThrows(BusinessException.class,()->auth.profile(principal));
        assertEquals(1,customers.status(merchantId,customerId,actor,1).status());
        assertFalse(filter.isCurrentConsumer(principal));
        assertThrows(BusinessException.class,()->auth.profile(principal));
        assertThrows(BusinessException.class,()->auth.refresh(secondLogin.refreshToken(),null,null));
        var afterEnable=auth.login("one-time-code-enabled",null,null);
        var newPrincipal=(ConsumerPrincipal)jwt.parsePrincipal(afterEnable.accessToken());
        assertEquals(customerId,newPrincipal.customerId());
        assertEquals(2L,newPrincipal.authVersion());
        assertTrue(filter.isCurrentConsumer(newPrincipal));
        assertEquals(customerId,auth.profile(newPrincipal).customerId());
        assertEquals(4,jdbc.queryForObject("SELECT COUNT(*) FROM sys_operation_log WHERE merchant_id=? AND module='CUSTOMER'",Integer.class,merchantId));
    }

    @Test
    void consumerCartPersistsItemsMergesBySkuAndActivityAndRequotesSchemeEPrices() {
        JdbcTemplate jdbc = freshDatabase();
        Flyway.configure().dataSource(jdbc.getDataSource())
                .locations("classpath:db/migration").load().migrate();

        jdbc.update("INSERT INTO sys_merchant(merchant_code,merchant_name) VALUES('cart-test','购物车测试商家')");
        Long merchantId = jdbc.queryForObject(
                "SELECT id FROM sys_merchant WHERE merchant_code='cart-test'", Long.class);
        jdbc.update("""
                INSERT INTO customer(merchant_id,customer_no,wx_openid,display_name,status)
                VALUES(?, 'KHCART001', 'cart-test-openid', '购物车测试客户', 1)
                """, merchantId);
        Long customerId = jdbc.queryForObject(
                "SELECT id FROM customer WHERE merchant_id=? AND wx_openid='cart-test-openid'",
                Long.class, merchantId);
        ConsumerPrincipal principal = new ConsumerPrincipal(customerId, merchantId, "购物车测试客户");

        jdbc.update("""
                INSERT INTO product(merchant_id,style_code,product_name,status,deleted,base_price)
                VALUES(?, 'CART-STYLE', '购物车测试商品', 1, 0, 100.00)
                """, merchantId);
        Long productId = jdbc.queryForObject(
                "SELECT id FROM product WHERE merchant_id=? AND style_code='CART-STYLE'",
                Long.class, merchantId);
        jdbc.update("""
                INSERT INTO product_sku
                    (merchant_id,product_id,sku_code,color_name,size_name,status,base_price)
                VALUES(?, ?, 'CART-SKU', '黑色', 'XL', 1, 110.00)
                """, merchantId, productId);
        Long skuId = jdbc.queryForObject(
                "SELECT id FROM product_sku WHERE merchant_id=? AND sku_code='CART-SKU'",
                Long.class, merchantId);
        jdbc.update("""
                INSERT INTO customer_product_price
                    (merchant_id,customer_id,product_id,sku_id,price,status)
                VALUES (?, ?, ?, ?, 79.00, 1)
                """, merchantId, customerId, productId, skuId);

        jdbc.update("""
                INSERT INTO livestream_price_activity
                    (merchant_id,activity_code,activity_name,starts_at,ends_at,status)
                VALUES (?, 'CART-LIVE', '购物车直播活动',
                        DATE_SUB(NOW(3), INTERVAL 1 HOUR),
                        DATE_ADD(NOW(3), INTERVAL 1 HOUR), 1)
                """, merchantId);
        Long activityId = jdbc.queryForObject(
                "SELECT id FROM livestream_price_activity WHERE merchant_id=? AND activity_code='CART-LIVE'",
                Long.class, merchantId);
        jdbc.update("""
                INSERT INTO livestream_price_activity_item
                    (merchant_id,activity_id,product_id,sku_id,activity_price)
                VALUES (?, ?, ?, ?, 65.00)
                """, merchantId, activityId, productId, skuId);

        ConsumerPriceQuoteService quotes = new ConsumerPriceQuoteService(
                jdbc, new SchemeEPricingService(jdbc), "cart-test");
        ConsumerCartService carts = new ConsumerCartService(jdbc, quotes, "cart-test");

        var firstAdd = carts.addItem(principal, skuId, 2, null);
        assertEquals(1, firstAdd.itemCount());
        assertEquals(2, firstAdd.totalQuantity());
        assertEquals(new BigDecimal("79.00"), firstAdd.items().get(0).unitPrice());
        assertEquals(new BigDecimal("158.00"), firstAdd.selectedAmount());

        var mergedAdd = carts.addItem(principal, skuId, 1, null);
        assertEquals(1, mergedAdd.itemCount());
        assertEquals(3, mergedAdd.items().get(0).quantity());
        assertEquals(new BigDecimal("237.00"), mergedAdd.selectedAmount());

        // The same SKU under a different live activity context is a separate cart line.
        var liveAdd = carts.addItem(principal, skuId, 1, activityId);
        assertEquals(2, liveAdd.itemCount());
        assertEquals(4, liveAdd.totalQuantity());
        var liveLine = liveAdd.items().stream()
                .filter(item -> activityId.equals(item.livestreamActivityId()))
                .findFirst().orElseThrow();
        assertEquals(new BigDecimal("65.00"), liveLine.unitPrice());
        assertEquals("LIVESTREAM_ACTIVITY", liveLine.priceSource());
        assertEquals(new BigDecimal("302.00"), liveAdd.selectedAmount());

        long normalItemId = liveAdd.items().stream()
                .filter(item -> item.livestreamActivityId() == null)
                .findFirst().orElseThrow().itemId();
        var quantityUpdated = carts.setQuantity(principal, normalItemId, 5);
        assertEquals(6, quantityUpdated.selectedQuantity());
        assertEquals(new BigDecimal("460.00"), quantityUpdated.selectedAmount());

        var oneDeselected = carts.setItemSelected(principal, normalItemId, false);
        assertEquals(1, oneDeselected.selectedItemCount());
        assertEquals(new BigDecimal("65.00"), oneDeselected.selectedAmount());

        var allDeselected = carts.setAllSelected(principal, false);
        assertEquals(0, allDeselected.selectedItemCount());
        assertEquals(new BigDecimal("0.00"), allDeselected.selectedAmount());

        var allSelected = carts.setAllSelected(principal, true);
        assertEquals(2, allSelected.selectedItemCount());
        assertEquals(new BigDecimal("460.00"), allSelected.selectedAmount());

        assertThrows(BusinessException.class,
                () -> carts.addItem(principal, skuId, 1000, null));
        assertThrows(BusinessException.class,
                () -> carts.addItem(principal, skuId, 999, null));
        assertEquals(5, carts.getCart(principal).items().stream()
                .filter(item -> item.itemId() == normalItemId)
                .findFirst().orElseThrow().quantity());

        // Buy-now uses the maximum stock of one active warehouse, and never merges quantities.
        jdbc.update("INSERT INTO warehouse(merchant_id,warehouse_code,warehouse_name,status,is_default) VALUES(?,'CART-WH-A','A',1,1),(?,'CART-WH-B','B',1,0),(?,'CART-WH-C','C',0,0)",merchantId,merchantId,merchantId);
        long wa=jdbc.queryForObject("SELECT id FROM warehouse WHERE merchant_id=? AND warehouse_code='CART-WH-A'",Long.class,merchantId);
        long wb=jdbc.queryForObject("SELECT id FROM warehouse WHERE merchant_id=? AND warehouse_code='CART-WH-B'",Long.class,merchantId);
        long wc=jdbc.queryForObject("SELECT id FROM warehouse WHERE merchant_id=? AND warehouse_code='CART-WH-C'",Long.class,merchantId);
        jdbc.update("INSERT INTO inventory(merchant_id,warehouse_id,sku_id,on_hand_qty,reserved_qty) VALUES(?,?,?,8,2),(?,?,?,4,1),(?,?,?,100,0)",merchantId,wa,skuId,merchantId,wb,skuId,merchantId,wc,skuId);
        var catalog=new com.jiejie.fahuo.product.ProductCatalogService(jdbc,"cart-test");
        assertEquals(6,catalog.getSku(skuId).availableQuantity());
        assertEquals(6,catalog.getProduct(productId).skus().get(0).availableQuantity());
        var buyTx=new TransactionTemplate(new DataSourceTransactionManager(jdbc.getDataSource()));
        assertThrows(BusinessException.class,()->buyTx.execute(s->carts.prepareBuyNow(principal,skuId,2,null)));
        assertEquals(2,carts.getCart(principal).selectedItemCount());
        var exact=buyTx.execute(s->carts.prepareBuyNow(principal,skuId,5,null));
        assertEquals(1,exact.selectedItemCount());
        assertEquals(5,exact.selectedQuantity());
        assertEquals(6,exact.totalQuantity());
        assertEquals(new BigDecimal("395.00"),exact.selectedAmount());
        assertEquals(6,buyTx.execute(s->carts.prepareBuyNow(principal,skuId,5,null)).totalQuantity());
        assertTrue(carts.getCart(principal).selectedStockAvailable());
        jdbc.update("INSERT INTO product_sku(merchant_id,product_id,sku_code,color_name,size_name,status,base_price) VALUES(?,?,'CART-ALT','白色','M',1,120.00)",merchantId,productId);
        long alt=jdbc.queryForObject("SELECT id FROM product_sku WHERE merchant_id=? AND sku_code='CART-ALT'",Long.class,merchantId);
        jdbc.update("INSERT INTO inventory(merchant_id,warehouse_id,sku_id,on_hand_qty,reserved_qty) VALUES(?,?,?,6,0)",merchantId,wb,alt);
        assertThrows(BusinessException.class,()->buyTx.execute(s->carts.replaceSku(principal,normalItemId,skuId,4,null,alt,false)));
        var changed=buyTx.execute(s->carts.replaceSku(principal,normalItemId,skuId,5,null,alt,false));
        assertEquals(alt,changed.items().stream().filter(x->x.itemId()==normalItemId).findFirst().orElseThrow().skuId());
        assertEquals(5,changed.selectedQuantity());
        assertEquals(new BigDecimal("600.00"),changed.selectedAmount());
        assertTrue(changed.selectedStockAvailable());
        var both=buyTx.execute(s->carts.setAllSelected(principal,true));
        assertTrue(both.selectedStockAvailable()); // both lines fit warehouse B
        jdbc.update("UPDATE inventory SET reserved_qty=on_hand_qty WHERE merchant_id=? AND warehouse_id=? AND sku_id=?",merchantId,wb,skuId);
        assertFalse(carts.getCart(principal).selectedStockAvailable()); // each line individually available, no common warehouse
        jdbc.update("UPDATE inventory SET reserved_qty=1 WHERE merchant_id=? AND warehouse_id=? AND sku_id=?",merchantId,wb,skuId);
        assertThrows(BusinessException.class,()->buyTx.execute(s->carts.replaceSku(principal,liveLine.itemId(),skuId,1,activityId,alt,true)));
        assertThrows(BusinessException.class,()->buyTx.execute(s->carts.removeItems(principal,java.util.List.of(normalItemId,99999999L))));
        assertEquals(2,carts.getCart(principal).itemCount());
        buyTx.execute(s->carts.replaceSku(principal,normalItemId,alt,5,null,skuId,false));
        buyTx.execute(s->carts.setItemSelected(principal,liveLine.itemId(),false));
        jdbc.update("UPDATE inventory SET reserved_qty=on_hand_qty WHERE merchant_id=? AND warehouse_id IN (?,?)",merchantId,wa,wb);
        assertEquals(0,catalog.getSku(skuId).availableQuantity());
        assertThrows(BusinessException.class,()->buyTx.execute(s->carts.prepareBuyNow(principal,skuId,1,activityId)));
        assertEquals(5,carts.getCart(principal).selectedQuantity());
        var afterRemove = carts.removeItem(principal, liveLine.itemId());
        assertEquals(1, afterRemove.itemCount());
        assertEquals(new BigDecimal("395.00"), afterRemove.selectedAmount());

        // Replays return current cart without re-adding a previously committed line.
        var keyed=buyTx.execute(s->carts.addItemOnce(principal,skuId,1,null,"cart-test-key-0001"));
        assertEquals(6,keyed.totalQuantity());
        assertEquals(6,buyTx.execute(s->carts.addItemOnce(principal,skuId,1,null,"cart-test-key-0001")).totalQuantity());
        assertThrows(BusinessException.class,()->buyTx.execute(s->carts.addItemOnce(principal,skuId,2,null,"cart-test-key-0001")));
        assertFalse(keyed.selectedStockAvailable());
        assertEquals(0,keyed.items().get(0).availableQuantity());
        var cleared = carts.clear(principal);
        assertEquals(0,buyTx.execute(s->carts.addItemOnce(principal,skuId,1,null,"cart-test-key-0001")).itemCount());
        assertEquals(0, cleared.itemCount());
        assertEquals(0, cleared.totalQuantity());
        assertEquals(new BigDecimal("0.00"), cleared.selectedAmount());
    }

    @Test
    void consumerCheckoutCreatesIdempotentOrderReservesStockAndExpiresAfterFifteenMinutes() throws Exception {
        JdbcTemplate jdbc = freshDatabase();
        Flyway.configure().dataSource(jdbc.getDataSource())
                .locations("classpath:db/migration").load().migrate();

        jdbc.update("INSERT INTO sys_merchant(merchant_code,merchant_name) VALUES('order-test','订单测试商家')");
        Long merchantId = jdbc.queryForObject(
                "SELECT id FROM sys_merchant WHERE merchant_code='order-test'", Long.class);
        jdbc.update("""
                INSERT INTO customer(merchant_id,customer_no,wx_openid,display_name,status)
                VALUES(?, 'KHORDER001', 'order-test-openid', '订单测试客户', 1)
                """, merchantId);
        Long customerId = jdbc.queryForObject(
                "SELECT id FROM customer WHERE merchant_id=? AND wx_openid='order-test-openid'",
                Long.class, merchantId);
        ConsumerPrincipal principal = new ConsumerPrincipal(customerId, merchantId, "订单测试客户");

        jdbc.update("""
                INSERT INTO product(merchant_id,style_code,product_name,status,deleted,base_price)
                VALUES(?, 'ORDER-STYLE', '订单测试商品', 1, 0, 50.00)
                """, merchantId);
        Long productId = jdbc.queryForObject(
                "SELECT id FROM product WHERE merchant_id=? AND style_code='ORDER-STYLE'",
                Long.class, merchantId);
        jdbc.update("""
                INSERT INTO product_sku
                    (merchant_id,product_id,sku_code,color_name,size_name,status)
                VALUES(?, ?, 'ORDER-SKU-XL', '蓝色', 'XL', 1)
                """, merchantId, productId);
        Long skuId = jdbc.queryForObject(
                "SELECT id FROM product_sku WHERE merchant_id=? AND sku_code='ORDER-SKU-XL'",
                Long.class, merchantId);

        jdbc.update("""
                INSERT INTO consumer_cart(merchant_id,customer_id) VALUES(?, ?)
                """, merchantId, customerId);
        Long cartId = jdbc.queryForObject(
                "SELECT id FROM consumer_cart WHERE merchant_id=? AND customer_id=?",
                Long.class, merchantId, customerId);
        jdbc.update("""
                INSERT INTO consumer_cart_item
                    (merchant_id,cart_id,sku_id,quantity,is_selected)
                VALUES(?, ?, ?, 2, 1)
                """, merchantId, cartId, skuId);

        jdbc.update("""
                INSERT INTO warehouse
                    (merchant_id,warehouse_code,warehouse_name,status,is_default,sort_order)
                VALUES(?, 'ORDER-WH-01', '订单测试仓', 1, 1, 0)
                """, merchantId);
        Long warehouseId = jdbc.queryForObject(
                "SELECT id FROM warehouse WHERE merchant_id=? AND warehouse_code='ORDER-WH-01'",
                Long.class, merchantId);
        jdbc.update("""
                INSERT INTO inventory(merchant_id,warehouse_id,sku_id,on_hand_qty,reserved_qty)
                VALUES(?, ?, ?, 10, 0)
                """, merchantId, warehouseId, skuId);

        TransactionTemplate transaction = new TransactionTemplate(
                new DataSourceTransactionManager(jdbc.getDataSource()));
        ConsumerAddressService addressService = new ConsumerAddressService(jdbc, "order-test");
        var address = transaction.execute(status -> addressService.create(principal,
                new ConsumerAddressService.AddressCommand(
                        "张三", "13800138000", "浙江省", "杭州市", "余杭区",
                        "文一西路100号", null, true)));
        assertTrue(address.isDefault());

        ConsumerPriceQuoteService quotes = new ConsumerPriceQuoteService(
                jdbc, new SchemeEPricingService(jdbc), "order-test");
        ConsumerCartService carts = new ConsumerCartService(jdbc, quotes, "order-test");
        ConsumerOrderService orders = new ConsumerOrderService(
                jdbc, quotes, addressService, "order-test");

        var unconfigured = orders.getConfirmation(principal, null);
        assertFalse(unconfigured.canCreateOrder());
        assertTrue(unconfigured.blockingReasons().contains("SHIPPING_FEE_NOT_CONFIGURED"));
        BusinessException shippingError = assertThrows(BusinessException.class,
                () -> transaction.execute(status ->
                        orders.createOrder(principal, address.id(), "order-test-key-001", "")));
        assertEquals("SHIPPING_FEE_NOT_CONFIGURED", shippingError.getCode());
        assertEquals(0L, jdbc.queryForObject(
                "SELECT reserved_qty FROM inventory WHERE merchant_id=? AND warehouse_id=? AND sku_id=?",
                Long.class, merchantId, warehouseId, skuId));

        // An explicit 0.00 is a configured free-shipping value; absent configuration is not.
        jdbc.update("""
                INSERT INTO merchant_shipping_config(merchant_id,flat_shipping_fee,status)
                VALUES(?, 0.00, 1)
                """, merchantId);
        var confirmation = orders.getConfirmation(principal, address.id());
        assertTrue(confirmation.canCreateOrder());
        assertEquals(new BigDecimal("100.00"), confirmation.itemAmount());
        assertEquals(new BigDecimal("0.00"), confirmation.shippingFee());
        assertEquals(new BigDecimal("100.00"), confirmation.payableAmount());
        assertEquals(warehouseId, confirmation.warehouseId());

        String fingerprint=confirmation.confirmationFingerprint();
        assertNotNull(fingerprint);
        assertEquals(fingerprint,orders.getConfirmation(principal,address.id()).confirmationFingerprint());
        jdbc.update("UPDATE consumer_cart_item SET quantity=3 WHERE cart_id=?",cartId);
        var staleCart=assertThrows(BusinessException.class,()->transaction.execute(status->orders.createOrder(principal,address.id(),"order-test-key-001","请尽快发货",fingerprint)));
        assertEquals("ORDER_CONFIRMATION_CHANGED",staleCart.getCode());
        jdbc.update("UPDATE consumer_cart_item SET quantity=2 WHERE cart_id=?",cartId);
        jdbc.update("UPDATE product SET base_price=51.00 WHERE id=?",productId);
        assertEquals("ORDER_CONFIRMATION_CHANGED",assertThrows(BusinessException.class,()->transaction.execute(status->orders.createOrder(principal,address.id(),"order-test-key-001","请尽快发货",fingerprint))).getCode());
        jdbc.update("UPDATE product SET base_price=50.00 WHERE id=?",productId);
        jdbc.update("UPDATE merchant_shipping_config SET flat_shipping_fee=8.00 WHERE merchant_id=?",merchantId);
        assertEquals("ORDER_CONFIRMATION_CHANGED",assertThrows(BusinessException.class,()->transaction.execute(status->orders.createOrder(principal,address.id(),"order-test-key-001","请尽快发货",fingerprint))).getCode());
        jdbc.update("UPDATE merchant_shipping_config SET flat_shipping_fee=0.00 WHERE merchant_id=?",merchantId);
        jdbc.update("UPDATE customer_address SET detail_address='临时地址' WHERE id=?",address.id());
        assertEquals("ORDER_CONFIRMATION_CHANGED",assertThrows(BusinessException.class,()->transaction.execute(status->orders.createOrder(principal,address.id(),"order-test-key-001","请尽快发货",fingerprint))).getCode());
        jdbc.update("UPDATE customer_address SET detail_address='文一西路100号' WHERE id=?",address.id());
        assertEquals(0L,jdbc.queryForObject("SELECT reserved_qty FROM inventory WHERE warehouse_id=? AND sku_id=?",Long.class,warehouseId,skuId));
        assertEquals(0L,jdbc.queryForObject("SELECT COUNT(*) FROM sales_order WHERE merchant_id=?",Long.class,merchantId));
        var order = transaction.execute(status ->
                orders.createOrder(principal, address.id(), "order-test-key-001", "请尽快发货",fingerprint));
        assertEquals("PENDING_PAYMENT", order.orderStatus());
        assertEquals("UNPAID", order.paymentStatus());
        assertEquals(new BigDecimal("100.00"), order.itemAmount());
        assertEquals(new BigDecimal("100.00"), order.payableAmount());
        assertEquals(1, order.items().size());
        assertEquals(new BigDecimal("50.00"), order.items().get(0).unitPrice());
        assertEquals("PRODUCT_BASE", order.items().get(0).priceSource());
        assertEquals("文一西路100号", order.addressSnapshot().get("detailAddress"));
        assertEquals(order.createdAt().plusMinutes(15), order.paymentDeadlineAt());
        var orderPage=orders.listOrders(principal,"UNPAID",null,15);
        assertEquals(1,orderPage.items().size());
        assertEquals(order.orderNo(),orderPage.items().get(0).orderNo());
        assertEquals("订单测试商品",orderPage.items().get(0).productName());
        assertEquals(2L,orderPage.items().get(0).totalQuantity());
        assertFalse(orderPage.items().get(0).deadlineElapsed());
        assertEquals(1L,orders.orderSummary(principal).counts().get("UNPAID"));
        assertTrue(orders.listOrders(principal,"SHIPPED",null,15).items().isEmpty());
        assertTrue(orders.listOrders(principal,"ALL",order.orderId(),15).items().isEmpty());
        assertThrows(BusinessException.class,()->orders.listOrders(principal,"INVALID",null,15));
        assertThrows(BusinessException.class,()->orders.listOrders(principal,"ALL",null,21));
        jdbc.update("INSERT INTO customer(merchant_id,customer_no,wx_openid,display_name,status) VALUES(?,'KHORDER002','order-other-openid','其他客户',1)",merchantId);
        long otherCustomer=jdbc.queryForObject("SELECT id FROM customer WHERE merchant_id=? AND wx_openid='order-other-openid'",Long.class,merchantId);
        var otherPrincipal=new ConsumerPrincipal(otherCustomer,merchantId,"其他客户");
        assertTrue(orders.listOrders(otherPrincipal,"ALL",null,15).items().isEmpty());
        assertEquals(0L,orders.orderSummary(otherPrincipal).counts().get("ALL"));
        assertThrows(BusinessException.class,()->orders.getOrder(otherPrincipal,order.orderNo()));

        assertEquals(2L, jdbc.queryForObject(
                "SELECT reserved_qty FROM inventory WHERE merchant_id=? AND warehouse_id=? AND sku_id=?",
                Long.class, merchantId, warehouseId, skuId));
        assertEquals(10L, jdbc.queryForObject(
                "SELECT on_hand_qty FROM inventory WHERE merchant_id=? AND warehouse_id=? AND sku_id=?",
                Long.class, merchantId, warehouseId, skuId));
        assertEquals(1, jdbc.queryForObject("""
                SELECT COUNT(*) FROM inventory_txn
                WHERE merchant_id=? AND reference_type='SALES_ORDER'
                  AND reference_id=? AND txn_type='RESERVE'
                """, Integer.class, merchantId, order.orderId()));
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM consumer_cart_item WHERE merchant_id=? AND cart_id=?",
                Integer.class, merchantId, cartId));

        // V37 schema-only verification. Roll back the fixtures; fulfillment is
        // not yet activated in the existing order/payment/shipping workflow.
        transaction.executeWithoutResult(status -> {
            long itemId=jdbc.queryForObject(
                    "SELECT id FROM sales_order_item WHERE merchant_id=? AND order_id=?",
                    Long.class,merchantId,order.orderId());
            jdbc.update("""
                    INSERT INTO order_fulfillment(merchant_id,order_id,warehouse_id)
                    VALUES(?,?,?)
                    """,merchantId,order.orderId(),warehouseId);
            long fulfillmentId=jdbc.queryForObject(
                    "SELECT id FROM order_fulfillment WHERE merchant_id=? AND order_id=? AND warehouse_id=?",
                    Long.class,merchantId,order.orderId(),warehouseId);
            jdbc.update("""
                    INSERT INTO order_fulfillment_item(merchant_id,fulfillment_id,order_id,warehouse_id,order_item_id)
                    VALUES(?,?,?,?,?)
                    """,merchantId,fulfillmentId,order.orderId(),warehouseId,itemId);
            jdbc.update("""
                    INSERT INTO logistics_package(merchant_id,fulfillment_id,order_id,warehouse_id,package_no,request_key,selection_mode)
                    VALUES(?,?,?,?,'TEST-PACKAGE-A','test-package-a','AUTO')
                    """,merchantId,fulfillmentId,order.orderId(),warehouseId);
            jdbc.update("""
                    INSERT INTO logistics_package(merchant_id,fulfillment_id,order_id,warehouse_id,package_no,request_key,selection_mode,carrier_code)
                    VALUES(?,?,?,?,'TEST-PACKAGE-B','test-package-b','MANUAL','shunfeng')
                    """,merchantId,fulfillmentId,order.orderId(),warehouseId);
            for(String number:java.util.List.of("TEST-PACKAGE-A","TEST-PACKAGE-B")) {
                long packageId=jdbc.queryForObject(
                        "SELECT id FROM logistics_package WHERE merchant_id=? AND package_no=?",
                        Long.class,merchantId,number);
                jdbc.update("""
                        INSERT INTO logistics_package_item(merchant_id,fulfillment_id,package_id,order_item_id,quantity)
                        VALUES(?,?,?,?,1)
                        """,merchantId,fulfillmentId,packageId,itemId);
            }
            assertEquals(2L,jdbc.queryForObject("""
                    SELECT SUM(quantity) FROM logistics_package_item
                    WHERE merchant_id=? AND fulfillment_id=? AND order_item_id=?
                    """,Long.class,merchantId,fulfillmentId,itemId));
            assertThrows(org.springframework.dao.DataIntegrityViolationException.class,()->jdbc.update("""
                    INSERT INTO order_fulfillment(merchant_id,order_id,warehouse_id) VALUES(?,?,?)
                    """,merchantId,order.orderId(),warehouseId));
            var invalidSelection = assertThrows(org.springframework.dao.DataAccessException.class,()->jdbc.update("""
                    INSERT INTO logistics_package(merchant_id,fulfillment_id,order_id,warehouse_id,package_no,request_key,selection_mode)
                    VALUES(?,?,?,?,'TEST-INVALID-MANUAL','test-invalid-manual','MANUAL')
                    """,merchantId,fulfillmentId,order.orderId(),warehouseId));
            var sqlCause = assertInstanceOf(java.sql.SQLException.class, invalidSelection.getMostSpecificCause());
            assertEquals(3819, sqlCause.getErrorCode());
            assertTrue(sqlCause.getMessage().contains("ck_logistics_package_selection"));
            long packageA=jdbc.queryForObject(
                    "SELECT id FROM logistics_package WHERE merchant_id=? AND package_no='TEST-PACKAGE-A'",
                    Long.class,merchantId);
            assertThrows(org.springframework.dao.DataIntegrityViolationException.class,()->jdbc.update("""
                    INSERT INTO logistics_package_item(merchant_id,fulfillment_id,package_id,order_item_id,quantity)
                    VALUES(?,?,?,?,1)
                    """,merchantId,fulfillmentId+9999,packageA,itemId));
            status.setRollbackOnly();
        });

        // Same customer + same idempotency key returns the original order without a second reservation.
        var retry = transaction.execute(status ->
                orders.createOrder(principal, address.id(), "order-test-key-001", "请尽快发货",fingerprint));
        assertEquals(order.orderNo(),orders.findByRequest(principal,"order-test-key-001").orderNo());
        assertEquals("ORDER_REQUEST_CONFLICT",assertThrows(BusinessException.class,()->transaction.execute(status->orders.createOrder(principal,address.id(),"order-test-key-001","其他备注",fingerprint))).getCode());
        assertEquals(order.orderId(), retry.orderId());
        assertEquals(order.orderNo(), retry.orderNo());
        assertEquals(2L, jdbc.queryForObject(
                "SELECT reserved_qty FROM inventory WHERE merchant_id=? AND warehouse_id=? AND sku_id=?",
                Long.class, merchantId, warehouseId, skuId));

        // Later edits to the address book must not rewrite the historical order snapshot.
        transaction.execute(status -> addressService.update(principal, address.id(),
                new ConsumerAddressService.AddressCommand(
                        "张三", "13800138000", "浙江省", "杭州市", "余杭区",
                        "新地址999号", null, false)));
        var historicalOrder = orders.getOrder(principal, order.orderNo());
        assertEquals("文一西路100号", historicalOrder.addressSnapshot().get("detailAddress"));

        jdbc.update("""
                UPDATE sales_order
                SET created_at=DATE_SUB(NOW(3), INTERVAL 16 MINUTE),
                    payment_deadline_at=DATE_SUB(NOW(3), INTERVAL 1 SECOND)
                WHERE merchant_id=? AND id=?
                """, merchantId, order.orderId());
        assertTrue(orders.listOrders(principal,"UNPAID",null,15).items().get(0).deadlineElapsed());
        // A locally unresolved older payment must prevent any stock release.
        String staleNo="90000000000000000000000000000001";
        jdbc.update("""
                INSERT INTO payment_transaction(merchant_id,order_id,customer_id,payment_channel,attempt_no,out_trade_no,amount,currency,status)
                VALUES(?,?,?,'WECHAT',1,?,100.00,'CNY','UNKNOWN')
                """,merchantId,order.orderId(),customerId,staleNo);
        jdbc.update("""
                INSERT INTO payment_transaction(merchant_id,order_id,customer_id,payment_channel,attempt_no,out_trade_no,amount,currency,status)
                VALUES(?,?,?,'WECHAT',2,'90000000000000000000000000000002',100.00,'CNY','CLOSED')
                """,merchantId,order.orderId(),customerId);
        assertEquals(Boolean.FALSE, transaction.execute(status -> orders.closeExpiredOrder(order.orderId())));
        assertEquals(2L,jdbc.queryForObject("SELECT reserved_qty FROM inventory WHERE merchant_id=? AND warehouse_id=? AND sku_id=?",Long.class,merchantId,warehouseId,skuId));
        jdbc.update("UPDATE payment_transaction SET status='CLOSED' WHERE out_trade_no=?",staleNo);
        Integer firstExpiryBatch = transaction.execute(status -> orders.closeExpiredOrders());
        Integer secondExpiryBatch = transaction.execute(status -> orders.closeExpiredOrders());
        assertEquals(Integer.valueOf(1), firstExpiryBatch);
        assertEquals(Integer.valueOf(0), secondExpiryBatch);
        assertEquals("CLOSED", orders.getOrder(principal, order.orderNo()).orderStatus());
        assertEquals(1L,orders.orderSummary(principal).counts().get("CLOSED"));
        assertEquals(0L,orders.orderSummary(principal).counts().get("UNPAID"));
        assertEquals(order.orderNo(),orders.listOrders(principal,"CLOSED",null,15).items().get(0).orderNo());
        assertEquals(0L, jdbc.queryForObject(
                "SELECT reserved_qty FROM inventory WHERE merchant_id=? AND warehouse_id=? AND sku_id=?",
                Long.class, merchantId, warehouseId, skuId));
        assertEquals(1, jdbc.queryForObject("""
                SELECT COUNT(*) FROM inventory_txn
                WHERE merchant_id=? AND reference_type='SALES_ORDER'
                  AND reference_id=? AND txn_type='RELEASE'
                """, Integer.class, merchantId, order.orderId()));
        assertEquals(1, jdbc.queryForObject("""
                SELECT COUNT(*) FROM sales_order_item_reservation
                WHERE merchant_id=? AND order_id=? AND status='RELEASED'
                """, Integer.class, merchantId, order.orderId()));

        // A failed stock check must not create an order or remove the selected cart row.
        transaction.execute(status -> carts.addItem(principal, skuId, 11, null));
        var insufficient = orders.getConfirmation(principal, address.id());
        assertFalse(insufficient.canCreateOrder());
        assertFalse(insufficient.stockAvailable());
        assertFalse(insufficient.multiWarehouseStockAvailable());
        BusinessException stockError = assertThrows(BusinessException.class,
                () -> transaction.execute(status ->
                        orders.createOrder(principal, address.id(), "order-test-key-002", "")));
        assertEquals("ORDER_STOCK_NOT_ENOUGH", stockError.getCode());
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM consumer_cart_item WHERE merchant_id=? AND cart_id=?",
                Integer.class, merchantId, cartId));
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM sales_order WHERE merchant_id=? AND customer_id=?",
                Integer.class, merchantId, customerId));

        // Total stock can satisfy the selected cart, but neither warehouse alone can.
        jdbc.update("""
                INSERT INTO warehouse(merchant_id,warehouse_code,warehouse_name,status,is_default,sort_order)
                VALUES(?,'ORDER-WH-02','第二测试仓',1,0,1)
                """,merchantId);
        long secondWarehouse=jdbc.queryForObject(
                "SELECT id FROM warehouse WHERE merchant_id=? AND warehouse_code='ORDER-WH-02'",
                Long.class,merchantId);
        jdbc.update("""
                INSERT INTO inventory(merchant_id,warehouse_id,sku_id,on_hand_qty,reserved_qty)
                VALUES(?,?,?,1,0)
                """,merchantId,secondWarehouse,skuId);
        var splitPreview=orders.getConfirmation(principal,address.id());
        assertTrue(splitPreview.multiWarehouseStockAvailable());
        assertFalse(splitPreview.stockAvailable());
        assertFalse(splitPreview.canCreateOrder());
        assertEquals("ORDER_STOCK_NOT_ENOUGH",assertThrows(BusinessException.class,
                ()->transaction.execute(status->orders.createOrder(principal,address.id(),"order-split-disabled-001",""))).getCode());
        assertEquals(0L,jdbc.queryForObject(
                "SELECT SUM(reserved_qty) FROM inventory WHERE merchant_id=? AND sku_id=?",
                Long.class,merchantId,skuId));
        assertEquals(1,jdbc.queryForObject(
                "SELECT COUNT(*) FROM sales_order WHERE merchant_id=? AND customer_id=?",
                Integer.class,merchantId,customerId));
        // Explicitly enable experimental checkout ONLY inside this test fixture.
        org.springframework.test.util.ReflectionTestUtils.setField(orders,"multiWarehouseCheckoutEnabled",true);
        var enabledPreview=orders.getConfirmation(principal,address.id());
        assertTrue(enabledPreview.canCreateOrder());
        assertTrue(enabledPreview.stockAvailable());
        var splitOrder=transaction.execute(status->orders.createOrder(principal,address.id(),
                "order-split-enabled-001","",enabledPreview.confirmationFingerprint()));
        assertEquals("MULTI",jdbc.queryForObject("SELECT fulfillment_mode FROM sales_order WHERE id=?",String.class,splitOrder.orderId()));
        assertEquals(2,jdbc.queryForObject("""
                SELECT COUNT(*) FROM sales_order_item_reservation WHERE merchant_id=? AND order_id=?
                """,Integer.class,merchantId,splitOrder.orderId()));
        assertEquals(10L,jdbc.queryForObject("SELECT reserved_qty FROM inventory WHERE merchant_id=? AND warehouse_id=? AND sku_id=?",
                Long.class,merchantId,warehouseId,skuId));
        assertEquals(1L,jdbc.queryForObject("SELECT reserved_qty FROM inventory WHERE merchant_id=? AND warehouse_id=? AND sku_id=?",
                Long.class,merchantId,secondWarehouse,skuId));
        assertEquals(splitOrder.orderId(),transaction.execute(status->orders.createOrder(principal,address.id(),
                "order-split-enabled-001","",enabledPreview.confirmationFingerprint())).orderId());

        // A damaged reservation cannot be partly released on expiry.
        jdbc.update("""
                UPDATE sales_order SET created_at=DATE_SUB(NOW(3),INTERVAL 16 MINUTE),
                    payment_deadline_at=DATE_SUB(NOW(3),INTERVAL 1 SECOND) WHERE id=?
                """,splitOrder.orderId());
        jdbc.update("UPDATE sales_order_item_reservation SET quantity=9 WHERE order_id=? AND warehouse_id=?",splitOrder.orderId(),warehouseId);
        assertEquals(Boolean.FALSE,transaction.execute(status->orders.closeExpiredOrder(splitOrder.orderId())));
        assertEquals(11L,jdbc.queryForObject("SELECT SUM(reserved_qty) FROM inventory WHERE merchant_id=? AND sku_id=?",Long.class,merchantId,skuId));
        jdbc.update("UPDATE sales_order_item_reservation SET quantity=10 WHERE order_id=? AND warehouse_id=?",splitOrder.orderId(),warehouseId);
        assertEquals(Boolean.TRUE,transaction.execute(status->orders.closeExpiredOrder(splitOrder.orderId())));
        assertEquals(Boolean.FALSE,transaction.execute(status->orders.closeExpiredOrder(splitOrder.orderId())));
        assertEquals(0L,jdbc.queryForObject("SELECT SUM(reserved_qty) FROM inventory WHERE merchant_id=? AND sku_id=?",Long.class,merchantId,skuId));
        assertEquals(2,jdbc.queryForObject("""
                SELECT COUNT(*) FROM inventory_txn WHERE merchant_id=? AND reference_type='SALES_ORDER'
                  AND reference_id=? AND txn_type='RELEASE'
                """,Integer.class,merchantId,splitOrder.orderId()));

        // Recreate the same split from inventory and settle through a fake gateway.
        transaction.execute(status->carts.addItem(principal,skuId,11,null));
        var toPay=transaction.execute(status->orders.createOrder(principal,address.id(),"order-split-paid-001",""));
        String tradeNo="98765432101234567890123456789012";
        jdbc.update("""
                INSERT INTO payment_transaction(merchant_id,order_id,customer_id,payment_channel,attempt_no,
                    out_trade_no,amount,currency,status)
                VALUES(?,?,?,'WECHAT',1,?,?,'CNY','PREPAY')
                """,merchantId,toPay.orderId(),customerId,tradeNo,toPay.payableAmount());
        WechatPayGateway fakeGateway=new WechatPayGateway(){
            public boolean isEnabled(){return true;}
            public String appId(){return "wx-split-test";}
            public String merchantId(){return "1900000001";}
            public PaymentInvocation createPrepay(String no,int fen,String openid,String description,String timeExpire){throw new UnsupportedOperationException();}
            public Transaction query(String no){throw new UnsupportedOperationException();}
            public void close(String no){throw new UnsupportedOperationException();}
            public Transaction parseNotification(String serial,String nonce,String signature,String timestamp,String signatureType,String rawBody){throw new UnsupportedOperationException();}
        };
        var paymentService=new ConsumerPaymentService(jdbc,fakeGateway,orders,new ObjectMapper(),
                new DataSourceTransactionManager(jdbc.getDataSource()),"order-test");
        Transaction settled=new Transaction();
        settled.setAppid("wx-split-test");settled.setMchid("1900000001");settled.setOutTradeNo(tradeNo);
        settled.setTransactionId("4200000000000000000000000000000099");
        settled.setTradeState(Transaction.TradeStateEnum.SUCCESS);settled.setTradeType(Transaction.TradeTypeEnum.JSAPI);
        TransactionAmount settledAmount=new TransactionAmount();settledAmount.setCurrency("CNY");
        settledAmount.setTotal(toPay.payableAmount().movePointRight(2).intValueExact());settled.setAmount(settledAmount);
        TransactionPayer settledPayer=new TransactionPayer();settledPayer.setOpenid(
                jdbc.queryForObject("SELECT wx_openid FROM customer WHERE id=?",String.class,customerId));
        settled.setPayer(settledPayer);settled.setSuccessTime(OffsetDateTime.now(ZoneOffset.ofHours(8)).toString());
        paymentService.handleVerifiedNotification(settled);
        paymentService.handleVerifiedNotification(settled);
        assertEquals("PAID",orders.getOrder(principal,toPay.orderNo()).orderStatus());
        assertEquals(2,jdbc.queryForObject("""
                SELECT COUNT(*) FROM order_fulfillment WHERE merchant_id=? AND order_id=?
                """,Integer.class,merchantId,toPay.orderId()));
        assertEquals(2,jdbc.queryForObject("""
                SELECT COUNT(*) FROM order_fulfillment_item WHERE merchant_id=? AND order_id=?
                """,Integer.class,merchantId,toPay.orderId()));
        assertEquals(2,jdbc.queryForObject("""
                SELECT COUNT(*) FROM order_fulfillment_event WHERE merchant_id=? AND order_id=? AND action='AUTO_CREATE'
                """,Integer.class,merchantId,toPay.orderId()));
        long fulfillmentA=jdbc.queryForObject("""
                SELECT id FROM order_fulfillment WHERE merchant_id=? AND order_id=? AND warehouse_id=?
                """,Long.class,merchantId,toPay.orderId(),warehouseId);
        long fulfillmentB=jdbc.queryForObject("""
                SELECT id FROM order_fulfillment WHERE merchant_id=? AND order_id=? AND warehouse_id=?
                """,Long.class,merchantId,toPay.orderId(),secondWarehouse);
        var tm=new DataSourceTransactionManager(jdbc.getDataSource());
        var operationLogs=new com.jiejie.fahuo.system.service.OperationLogService(jdbc);
        var adminOrders=new com.jiejie.fahuo.app.service.AdminOrderService(jdbc,tm,orders,operationLogs);
        jdbc.update("""
                INSERT INTO sys_staff(merchant_id,username,password_hash,display_name,status,failed_login_count,password_changed_at)
                VALUES(?,'split-fulfillment-operator','test-only-hash','多仓拣货员',1,0,NOW(3))
                """,merchantId);
        long fulfillmentActor=jdbc.queryForObject("SELECT id FROM sys_staff WHERE merchant_id=? AND username='split-fulfillment-operator'",Long.class,merchantId);
        var fulfillmentService=new com.jiejie.fahuo.app.service.AdminFulfillmentService(jdbc,tm,adminOrders,operationLogs);
        assertEquals(2L,fulfillmentService.list(merchantId,"ALL",toPay.orderNo(),null,1,20).total());
        assertEquals(10,fulfillmentService.detail(merchantId,fulfillmentA).items().get(0).quantity());
        assertEquals(1,fulfillmentService.detail(merchantId,fulfillmentB).items().get(0).quantity());
        var firstTaskItem=fulfillmentService.detail(merchantId,fulfillmentA).items().get(0);
        jdbc.update("DELETE FROM order_fulfillment_item WHERE merchant_id=? AND fulfillment_id=? AND order_item_id=?",
                merchantId,fulfillmentA,firstTaskItem.orderItemId());
        assertThrows(BusinessException.class,()->fulfillmentService.startPicking(merchantId,fulfillmentA,fulfillmentActor));
        assertEquals("WAITING",fulfillmentService.detail(merchantId,fulfillmentA).task().status());
        jdbc.update("""
                INSERT INTO order_fulfillment_item(merchant_id,fulfillment_id,order_id,warehouse_id,order_item_id)
                VALUES(?,?,?,?,?)
                """,merchantId,fulfillmentA,toPay.orderId(),warehouseId,firstTaskItem.orderItemId());
        jdbc.update("UPDATE warehouse SET status=0 WHERE merchant_id=? AND id=?",merchantId,warehouseId);
        assertEquals("PICKING",fulfillmentService.startPicking(merchantId,fulfillmentA,fulfillmentActor).status());
        jdbc.update("UPDATE warehouse SET status=1 WHERE merchant_id=? AND id=?",merchantId,warehouseId);
        assertThrows(BusinessException.class,()->fulfillmentService.pack(merchantId,fulfillmentA,fulfillmentActor,
                java.util.List.of(new com.jiejie.fahuo.app.service.AdminFulfillmentService.CheckItem(
                        firstTaskItem.orderItemId(),firstTaskItem.quantity()-1))));
        assertEquals("PICKING",fulfillmentService.detail(merchantId,fulfillmentA).task().status());

        var firstParcel=fulfillmentService.createPackage(merchantId,fulfillmentA,fulfillmentActor,
                new com.jiejie.fahuo.app.service.AdminFulfillmentService.CreatePackageCommand("fulfillment-parcel-001",
                        java.util.List.of(new com.jiejie.fahuo.app.service.AdminFulfillmentService.PackageItemCommand(
                                firstTaskItem.orderItemId(),4L)),null)).packages().get(0);
        assertEquals("DRAFT",firstParcel.status());
        var duplicateCreate=fulfillmentService.createPackage(merchantId,fulfillmentA,fulfillmentActor,
                new com.jiejie.fahuo.app.service.AdminFulfillmentService.CreatePackageCommand("fulfillment-parcel-001",
                        java.util.List.of(new com.jiejie.fahuo.app.service.AdminFulfillmentService.PackageItemCommand(
                                firstTaskItem.orderItemId(),4L)),null));

        // Exercise the real service with simultaneous retries of an existing idempotency key.
        var retryPool=java.util.concurrent.Executors.newFixedThreadPool(2);
        var retryReady=new java.util.concurrent.CountDownLatch(2);
        var retryStart=new java.util.concurrent.CountDownLatch(1);
        try {
            java.util.concurrent.Callable<Long> retryCall=()->{
                retryReady.countDown();
                if(!retryStart.await(5,java.util.concurrent.TimeUnit.SECONDS))
                    throw new IllegalStateException("concurrent retry start timed out");
                var result=fulfillmentService.createPackage(merchantId,fulfillmentA,fulfillmentActor,
                        new com.jiejie.fahuo.app.service.AdminFulfillmentService.CreatePackageCommand(
                                "fulfillment-parcel-001",
                                java.util.List.of(new com.jiejie.fahuo.app.service.AdminFulfillmentService.PackageItemCommand(
                                        firstTaskItem.orderItemId(),4L)),null));
                return result.packages().stream().filter(p->p.packageNo().equals(firstParcel.packageNo()))
                        .findFirst().orElseThrow().packageId();
            };
            var retryA=retryPool.submit(retryCall);
            var retryB=retryPool.submit(retryCall);
            assertTrue(retryReady.await(5,java.util.concurrent.TimeUnit.SECONDS));
            retryStart.countDown();
            assertEquals(firstParcel.packageId(),retryA.get(15,java.util.concurrent.TimeUnit.SECONDS));
            assertEquals(firstParcel.packageId(),retryB.get(15,java.util.concurrent.TimeUnit.SECONDS));
        } finally {
            retryPool.shutdownNow();
            assertTrue(retryPool.awaitTermination(5,java.util.concurrent.TimeUnit.SECONDS));
        }
        assertEquals(1,jdbc.queryForObject("""
                SELECT COUNT(*) FROM logistics_package
                WHERE merchant_id=? AND fulfillment_id=? AND request_key='fulfillment-parcel-001'
                """,Integer.class,merchantId,fulfillmentA));

        // Competing requests with different keys must not over-allocate the remaining six units.
        var racePool=java.util.concurrent.Executors.newFixedThreadPool(2);
        var raceReady=new java.util.concurrent.CountDownLatch(2);
        var raceStart=new java.util.concurrent.CountDownLatch(1);
        try {
            java.util.concurrent.Callable<Boolean> raceCallA=()->{
                raceReady.countDown();
                if(!raceStart.await(5,java.util.concurrent.TimeUnit.SECONDS))
                    throw new IllegalStateException("package race start timed out");
                try {
                    fulfillmentService.createPackage(merchantId,fulfillmentA,fulfillmentActor,
                            new com.jiejie.fahuo.app.service.AdminFulfillmentService.CreatePackageCommand(
                                    "fulfillment-race-a",
                                    java.util.List.of(new com.jiejie.fahuo.app.service.AdminFulfillmentService.PackageItemCommand(
                                            firstTaskItem.orderItemId(),4L)),null));
                    return true;
                } catch(BusinessException expectedConflict) {
                    return false;
                }
            };
            java.util.concurrent.Callable<Boolean> raceCallB=()->{
                raceReady.countDown();
                if(!raceStart.await(5,java.util.concurrent.TimeUnit.SECONDS))
                    throw new IllegalStateException("package race start timed out");
                try {
                    fulfillmentService.createPackage(merchantId,fulfillmentA,fulfillmentActor,
                            new com.jiejie.fahuo.app.service.AdminFulfillmentService.CreatePackageCommand(
                                    "fulfillment-race-b",
                                    java.util.List.of(new com.jiejie.fahuo.app.service.AdminFulfillmentService.PackageItemCommand(
                                            firstTaskItem.orderItemId(),4L)),null));
                    return true;
                } catch(BusinessException expectedConflict) {
                    return false;
                }
            };
            var raceA=racePool.submit(raceCallA);
            var raceB=racePool.submit(raceCallB);
            assertTrue(raceReady.await(5,java.util.concurrent.TimeUnit.SECONDS));
            raceStart.countDown();
            int accepted=(raceA.get(15,java.util.concurrent.TimeUnit.SECONDS)?1:0)
                    +(raceB.get(15,java.util.concurrent.TimeUnit.SECONDS)?1:0);
            assertEquals(1,accepted);
        } finally {
            racePool.shutdownNow();
            assertTrue(racePool.awaitTermination(5,java.util.concurrent.TimeUnit.SECONDS));
        }
        Long racePackageId=jdbc.queryForObject("""
                SELECT id FROM logistics_package
                WHERE merchant_id=? AND fulfillment_id=?
                  AND request_key IN ('fulfillment-race-a','fulfillment-race-b')
                """,Long.class,merchantId,fulfillmentA);
        fulfillmentService.cancelPackage(merchantId,fulfillmentA,racePackageId,fulfillmentActor);
        assertEquals(firstParcel.packageId(),duplicateCreate.packages().stream()
                .filter(p->p.packageId()==firstParcel.packageId()).findFirst().orElseThrow().packageId());
        assertThrows(BusinessException.class,()->fulfillmentService.createPackage(merchantId,fulfillmentA,fulfillmentActor,
                new com.jiejie.fahuo.app.service.AdminFulfillmentService.CreatePackageCommand("fulfillment-parcel-001",
                        java.util.List.of(new com.jiejie.fahuo.app.service.AdminFulfillmentService.PackageItemCommand(
                                firstTaskItem.orderItemId(),3L)),null)));
        assertThrows(BusinessException.class,()->fulfillmentService.createPackage(merchantId,fulfillmentA,fulfillmentActor,
                new com.jiejie.fahuo.app.service.AdminFulfillmentService.CreatePackageCommand("fulfillment-overalloc-001",
                        java.util.List.of(new com.jiejie.fahuo.app.service.AdminFulfillmentService.PackageItemCommand(
                                firstTaskItem.orderItemId(),7L)),null)));
        var cancelledDraft=fulfillmentService.createPackage(merchantId,fulfillmentA,fulfillmentActor,
                new com.jiejie.fahuo.app.service.AdminFulfillmentService.CreatePackageCommand("fulfillment-cancel-001",
                        java.util.List.of(new com.jiejie.fahuo.app.service.AdminFulfillmentService.PackageItemCommand(
                                firstTaskItem.orderItemId(),6L)),null)).packages().stream()
                            .filter(p->"DRAFT".equals(p.status())).reduce((a,b)->b).orElseThrow();
        assertEquals(0L,fulfillmentService.packageWorkspace(merchantId,fulfillmentA).allocations().get(0).remainingQuantity());
        fulfillmentService.cancelPackage(merchantId,fulfillmentA,cancelledDraft.packageId(),fulfillmentActor);
        assertEquals(6L,fulfillmentService.packageWorkspace(merchantId,fulfillmentA).allocations().get(0).remainingQuantity());
        var secondDraft=fulfillmentService.createPackage(merchantId,fulfillmentA,fulfillmentActor,
                new com.jiejie.fahuo.app.service.AdminFulfillmentService.CreatePackageCommand("fulfillment-parcel-002",
                        java.util.List.of(new com.jiejie.fahuo.app.service.AdminFulfillmentService.PackageItemCommand(
                                firstTaskItem.orderItemId(),5L)),null)).packages().stream()
                .filter(p->"DRAFT".equals(p.status())).reduce((a,b)->b).orElseThrow();
        assertThrows(BusinessException.class,()->fulfillmentService.updatePackage(
                merchantId,fulfillmentA,secondDraft.packageId(),fulfillmentActor,null));
        var unchangedDraft=fulfillmentService.packageWorkspace(merchantId,fulfillmentA).packages().stream()
                .filter(p->p.packageId()==secondDraft.packageId()).findFirst().orElseThrow();
        assertEquals(5L,unchangedDraft.items().get(0).quantity(),
                "空请求体不得隐式清空草稿包裹商品");
        assertThrows(BusinessException.class,()->fulfillmentService.updatePackage(
                merchantId,fulfillmentA,secondDraft.packageId(),fulfillmentActor,
                new com.jiejie.fahuo.app.service.AdminFulfillmentService.PackageCommand(
                        java.util.List.of(),null)));
        var stillUnchangedDraft=fulfillmentService.packageWorkspace(merchantId,fulfillmentA).packages().stream()
                .filter(p->p.packageId()==secondDraft.packageId()).findFirst().orElseThrow();
        assertEquals(5L,stillUnchangedDraft.items().get(0).quantity(),
                "空商品明细不得隐式清空草稿包裹商品");
        var updatedPackages=fulfillmentService.updatePackage(merchantId,fulfillmentA,secondDraft.packageId(),fulfillmentActor,
                new com.jiejie.fahuo.app.service.AdminFulfillmentService.PackageCommand(
                        java.util.List.of(new com.jiejie.fahuo.app.service.AdminFulfillmentService.PackageItemCommand(
                                firstTaskItem.orderItemId(),6L)),new java.math.BigDecimal("0.500")));
        var secondParcel=updatedPackages.packages().stream()
                .filter(p->p.packageId()==secondDraft.packageId()).findFirst().orElseThrow();
        assertEquals(new java.math.BigDecimal("0.500"),secondParcel.weightKg());
        jdbc.update("""
                INSERT INTO logistics_package
                    (merchant_id,fulfillment_id,order_id,warehouse_id,package_no,request_key,status,selection_mode,weight_kg)
                VALUES(?,?,?,?,?,'fulfillment-empty-direct','DRAFT','AUTO',NULL)
                """,merchantId,fulfillmentA,toPay.orderId(),warehouseId,"fulfillment-empty-direct");
        long emptyPackageId=jdbc.queryForObject("""
                SELECT id FROM logistics_package
                WHERE merchant_id=? AND fulfillment_id=? AND package_no='fulfillment-empty-direct'
                """,Long.class,merchantId,fulfillmentA);
        assertThrows(BusinessException.class,()->fulfillmentService.packPackage(
                merchantId,fulfillmentA,emptyPackageId,fulfillmentActor));
        fulfillmentService.cancelPackage(merchantId,fulfillmentA,emptyPackageId,fulfillmentActor);
        assertThrows(BusinessException.class,()->fulfillmentService.createPackage(merchantId,fulfillmentA,fulfillmentActor,
                new com.jiejie.fahuo.app.service.AdminFulfillmentService.CreatePackageCommand(
                        "fulfillment-empty-001",java.util.List.of(),null)));
        assertEquals(0,jdbc.queryForObject("""
                SELECT COUNT(*) FROM logistics_package
                WHERE merchant_id=? AND fulfillment_id=? AND request_key='fulfillment-empty-001'
                """,Integer.class,merchantId,fulfillmentA));
        assertEquals("PACKED",fulfillmentService.packPackage(merchantId,fulfillmentA,firstParcel.packageId(),fulfillmentActor)
                .packages().stream().filter(p->p.packageId()==firstParcel.packageId()).findFirst().orElseThrow().status());
        assertEquals("PICKING",fulfillmentService.detail(merchantId,fulfillmentA).task().status());
        assertEquals("PACKED",fulfillmentService.packPackage(merchantId,fulfillmentA,firstParcel.packageId(),fulfillmentActor)
                .packages().stream().filter(p->p.packageId()==firstParcel.packageId()).findFirst().orElseThrow().status());
        assertEquals("PACKED",fulfillmentService.packPackage(merchantId,fulfillmentA,secondParcel.packageId(),fulfillmentActor)
                .packages().stream().filter(p->p.packageId()==secondParcel.packageId()).findFirst().orElseThrow().status());
        assertEquals("PACKED",fulfillmentService.detail(merchantId,fulfillmentA).task().status());
        assertEquals(10L,fulfillmentService.packageWorkspace(merchantId,fulfillmentA).allocations().get(0).packedQuantity());
        assertThrows(BusinessException.class,()->fulfillmentService.cancelPackage(merchantId,fulfillmentA,
                firstParcel.packageId(),fulfillmentActor));
        assertEquals(2,jdbc.queryForObject("""
                SELECT COUNT(*) FROM order_fulfillment_event
                WHERE merchant_id=? AND fulfillment_id=? AND action='PACKAGE_PACK'
                """,Integer.class,merchantId,fulfillmentA));
        assertEquals(1,jdbc.queryForObject("""
                SELECT COUNT(*) FROM order_fulfillment_event
                WHERE merchant_id=? AND fulfillment_id=? AND action='PACK'
                """,Integer.class,merchantId,fulfillmentA));
        assertEquals("WAITING",fulfillmentService.detail(merchantId,fulfillmentB).task().status());

        // The V39 compatibility endpoint still creates and packs one complete parcel.
        fulfillmentService.startPicking(merchantId,fulfillmentB,fulfillmentActor);
        var secondTaskItem=fulfillmentService.detail(merchantId,fulfillmentB).items().get(0);
        assertEquals("PACKED",fulfillmentService.pack(merchantId,fulfillmentB,fulfillmentActor,
                java.util.List.of(new com.jiejie.fahuo.app.service.AdminFulfillmentService.CheckItem(
                        secondTaskItem.orderItemId(),secondTaskItem.quantity()))).status());
        assertEquals(1,jdbc.queryForObject("""
                SELECT COUNT(*) FROM logistics_package
                WHERE merchant_id=? AND fulfillment_id=? AND status='PACKED'
                """,Integer.class,merchantId,fulfillmentB));

        // V45-1 regression: one MULTI order has two active packages in different warehouses.
        // Shipping package A must not ship package B or prematurely complete the whole order.
        transaction.executeWithoutResult(testTx -> {
            Long packageBId=jdbc.queryForObject("""
                    SELECT id FROM logistics_package
                    WHERE merchant_id=? AND fulfillment_id=? AND status='PACKED'
                    """,Long.class,merchantId,fulfillmentB);
            assertNotNull(packageBId);
            // Isolate exactly two active parcels for this regression. The other parcel in
            // fulfillment A is cancelled only inside this rollback-only test transaction.
            assertEquals(1,jdbc.update("""
                    UPDATE logistics_package SET status='CANCELLED',cancelled_by=?,cancelled_at=NOW(3)
                    WHERE merchant_id=? AND fulfillment_id=? AND id=? AND status='PACKED'
                    """,fulfillmentActor,merchantId,fulfillmentA,secondParcel.packageId()));
            // Package A now carries the full 10-unit allocation for warehouse A;
            // package B carries the full one-unit allocation for warehouse B.
            assertEquals(1,jdbc.update("""
                    UPDATE logistics_package_item SET quantity=?
                    WHERE merchant_id=? AND fulfillment_id=? AND package_id=? AND order_item_id=?
                    """,firstTaskItem.quantity(),merchantId,fulfillmentA,firstParcel.packageId(),firstTaskItem.orderItemId()));
            assertEquals(10L,jdbc.queryForObject("""
                    SELECT SUM(quantity) FROM logistics_package_item
                    WHERE merchant_id=? AND fulfillment_id=? AND package_id=?
                    """,Long.class,merchantId,fulfillmentA,firstParcel.packageId()));
            assertEquals(1L,jdbc.queryForObject("""
                    SELECT SUM(quantity) FROM logistics_package_item
                    WHERE merchant_id=? AND fulfillment_id=? AND package_id=?
                    """,Long.class,merchantId,fulfillmentB,packageBId));
            assertEquals(2,jdbc.queryForObject("""
                    SELECT COUNT(*) FROM logistics_package
                    WHERE merchant_id=? AND order_id=? AND status<>'CANCELLED'
                    """,Integer.class,merchantId,toPay.orderId()));
            assertEquals(warehouseId,jdbc.queryForObject("""
                    SELECT warehouse_id FROM logistics_package WHERE merchant_id=? AND id=?
                    """,Long.class,merchantId,firstParcel.packageId()));
            assertEquals(secondWarehouse,jdbc.queryForObject("""
                    SELECT warehouse_id FROM logistics_package WHERE merchant_id=? AND id=?
                    """,Long.class,merchantId,packageBId));

            jdbc.update("""
                    INSERT INTO logistics_carrier_account
                    (merchant_id,warehouse_id,carrier_code,account_name,credentials_ciphertext,enabled,created_by,updated_by)
                    VALUES(?,?,'shunfeng','V45-IT-PACKAGE-A','test-only-ciphertext',1,?,?),
                          (?,?,'shunfeng','V45-IT-PACKAGE-B','test-only-ciphertext',1,?,?)
                    """,merchantId,warehouseId,fulfillmentActor,fulfillmentActor,
                    merchantId,secondWarehouse,fulfillmentActor,fulfillmentActor);
            Long accountA=jdbc.queryForObject("""
                    SELECT id FROM logistics_carrier_account
                    WHERE merchant_id=? AND warehouse_id=? AND account_name='V45-IT-PACKAGE-A'
                    """,Long.class,merchantId,warehouseId);
            Long accountB=jdbc.queryForObject("""
                    SELECT id FROM logistics_carrier_account
                    WHERE merchant_id=? AND warehouse_id=? AND account_name='V45-IT-PACKAGE-B'
                    """,Long.class,merchantId,secondWarehouse);
            jdbc.update("""
                    UPDATE logistics_package SET carrier_code='shunfeng',account_id=?
                    WHERE merchant_id=? AND fulfillment_id=? AND id=?
                    """,accountA,merchantId,fulfillmentA,firstParcel.packageId());
            jdbc.update("""
                    UPDATE logistics_package SET carrier_code='shunfeng',account_id=?
                    WHERE merchant_id=? AND fulfillment_id=? AND id=?
                    """,accountB,merchantId,fulfillmentB,packageBId);

            jdbc.update("""
                    INSERT INTO logistics_package_label_order
                    (merchant_id,fulfillment_id,package_id,request_key,provider_order_no,carrier_code,
                     account_id,status,tracking_no,created_by)
                    VALUES(?,?,?,'v45-it-package-a','V45IT-PROVIDER-A','shunfeng',?,'SUCCESS','SFV45IT000001',?),
                          (?,?,?,'v45-it-package-b','V45IT-PROVIDER-B','shunfeng',?,'SUCCESS','SFV45IT000002',?)
                    """,merchantId,fulfillmentA,firstParcel.packageId(),accountA,fulfillmentActor,
                    merchantId,fulfillmentB,packageBId,accountB,fulfillmentActor);
            Long labelA=jdbc.queryForObject("""
                    SELECT id FROM logistics_package_label_order
                    WHERE merchant_id=? AND package_id=?
                    """,Long.class,merchantId,firstParcel.packageId());
            Long labelB=jdbc.queryForObject("""
                    SELECT id FROM logistics_package_label_order
                    WHERE merchant_id=? AND package_id=?
                    """,Long.class,merchantId,packageBId);
            jdbc.update("""
                    INSERT INTO logistics_package_waybill
                    (merchant_id,fulfillment_id,package_id,label_order_id,provider,provider_order_no,
                     account_id,carrier_code,tracking_no,status,label_order_status,print_status,created_by)
                    VALUES(?,?,?,?,'KUAIDI100','V45IT-PROVIDER-A',?,'shunfeng','SFV45IT000001',
                           'ACTIVE','SUCCESS','SUCCESS',?),
                          (?,?,?,?,'KUAIDI100','V45IT-PROVIDER-B',?,'shunfeng','SFV45IT000002',
                           'ACTIVE','SUCCESS','SUCCESS',?)
                    """,merchantId,fulfillmentA,firstParcel.packageId(),labelA,accountA,fulfillmentActor,
                    merchantId,fulfillmentB,packageBId,labelB,accountB,fulfillmentActor);
            Long waybillA=jdbc.queryForObject("""
                    SELECT id FROM logistics_package_waybill
                    WHERE merchant_id=? AND package_id=?
                    """,Long.class,merchantId,firstParcel.packageId());
            Long waybillB=jdbc.queryForObject("""
                    SELECT id FROM logistics_package_waybill
                    WHERE merchant_id=? AND package_id=?
                    """,Long.class,merchantId,packageBId);

            var packageWaybills=new com.jiejie.fahuo.app.service.PackageWaybillService(
                    jdbc,tm,adminOrders,null,null,null,null,operationLogs,new ObjectMapper(),"","","order-test");
            packageWaybills.confirmShipped(merchantId,fulfillmentActor,fulfillmentA,firstParcel.packageId());

            assertEquals("SHIPPED",jdbc.queryForObject("""
                    SELECT status FROM logistics_package WHERE merchant_id=? AND id=?
                    """,String.class,merchantId,firstParcel.packageId()));
            assertEquals("PACKED",jdbc.queryForObject("""
                    SELECT status FROM logistics_package WHERE merchant_id=? AND id=?
                    """,String.class,merchantId,packageBId),
                    "包裹 A 发货不得改变另一仓库包裹 B 的状态");
            assertEquals("SHIPPED",jdbc.queryForObject("""
                    SELECT status FROM order_fulfillment WHERE merchant_id=? AND id=?
                    """,String.class,merchantId,fulfillmentA));
            assertEquals("PACKED",jdbc.queryForObject("""
                    SELECT status FROM order_fulfillment WHERE merchant_id=? AND id=?
                    """,String.class,merchantId,fulfillmentB));
            assertEquals("PAID",jdbc.queryForObject("""
                    SELECT order_status FROM sales_order WHERE merchant_id=? AND id=?
                    """,String.class,merchantId,toPay.orderId()));
            assertNotEquals("SHIPPED",jdbc.queryForObject("""
                    SELECT fulfillment_status FROM sales_order WHERE merchant_id=? AND id=?
                    """,String.class,merchantId,toPay.orderId()),
                    "仍有未发货仓库时，订单不能被标记为全部发货");
            assertNotNull(jdbc.queryForObject("""
                    SELECT shipped_at FROM logistics_package_waybill WHERE merchant_id=? AND id=?
                    """,java.time.LocalDateTime.class,merchantId,waybillA));
            assertNull(jdbc.queryForObject("""
                    SELECT shipped_at FROM logistics_package_waybill WHERE merchant_id=? AND id=?
                    """,java.time.LocalDateTime.class,merchantId,waybillB));
            assertEquals(1,jdbc.queryForObject("""
                    SELECT COUNT(*) FROM logistics_package_provider_job
                    WHERE merchant_id=? AND package_waybill_id=? AND job_type='TRACK_SUBSCRIBE'
                    """,Integer.class,merchantId,waybillA));
            assertEquals(0,jdbc.queryForObject("""
                    SELECT COUNT(*) FROM logistics_package_provider_job
                    WHERE merchant_id=? AND package_waybill_id=? AND job_type='TRACK_SUBSCRIBE'
                    """,Integer.class,merchantId,waybillB));

            // The second warehouse can ship independently afterwards; only then is the
            // aggregate order allowed to enter the fully-shipped state.
            packageWaybills.confirmShipped(merchantId,fulfillmentActor,fulfillmentB,packageBId);
            assertEquals("SHIPPED",jdbc.queryForObject("""
                    SELECT status FROM logistics_package WHERE merchant_id=? AND id=?
                    """,String.class,merchantId,packageBId));
            assertEquals("SHIPPED",jdbc.queryForObject("""
                    SELECT order_status FROM sales_order WHERE merchant_id=? AND id=?
                    """,String.class,merchantId,toPay.orderId()));
            assertEquals("SHIPPED",jdbc.queryForObject("""
                    SELECT fulfillment_status FROM sales_order WHERE merchant_id=? AND id=?
                    """,String.class,merchantId,toPay.orderId()));
            testTx.setRollbackOnly();
        });
        var legacyShipping=new com.jiejie.fahuo.app.service.AdminShippingService(jdbc,tm,adminOrders);
        assertEquals(0L,legacyShipping.list(merchantId,"WAITING",null,null,1,20).total());
        assertThrows(BusinessException.class,()->transaction.executeWithoutResult(
                status->adminOrders.requireFulfillable(merchantId,toPay.orderNo())));
        transaction.executeWithoutResult(status->adminOrders.requireMultiWarehouseFulfillable(merchantId,toPay.orderNo()));
        assertEquals(0L,jdbc.queryForObject("SELECT SUM(on_hand_qty) FROM inventory WHERE merchant_id=? AND sku_id=?",Long.class,merchantId,skuId));
        assertEquals(0L,jdbc.queryForObject("SELECT SUM(reserved_qty) FROM inventory WHERE merchant_id=? AND sku_id=?",Long.class,merchantId,skuId));
        assertEquals(2,jdbc.queryForObject("""
                SELECT COUNT(*) FROM inventory_txn WHERE merchant_id=? AND reference_type='SALES_ORDER'
                  AND reference_id=? AND txn_type='DEDUCT'
                """,Integer.class,merchantId,toPay.orderId()));

        // Old shipping path must not be able to ship an entire MULTI order.

        // Fixture records a verified full refund; no actual refund or logistics API is invoked.
        for(String username:java.util.List.of("split-restock-submit","split-restock-review"))
            jdbc.update("""
                    INSERT INTO sys_staff(merchant_id,username,password_hash,display_name,status,failed_login_count,password_changed_at)
                    VALUES(?,?,'test-only-hash',?,1,0,NOW(3))
                    """,merchantId,username,username);
        long submitter=jdbc.queryForObject("SELECT id FROM sys_staff WHERE merchant_id=? AND username='split-restock-submit'",Long.class,merchantId);
        long reviewer=jdbc.queryForObject("SELECT id FROM sys_staff WHERE merchant_id=? AND username='split-restock-review'",Long.class,merchantId);
        long paymentId=jdbc.queryForObject("SELECT id FROM payment_transaction WHERE out_trade_no=?",Long.class,tradeNo);
        jdbc.update("""
                INSERT INTO payment_refund(merchant_id,payment_id,operator_id,idempotency_key,out_refund_no,amount,reason,status)
                VALUES(?,?,?,'split-refund-fixture-001','98765432101234567890123456789013',?,'测试全额退款','SUCCESS')
                """,merchantId,paymentId,submitter,toPay.payableAmount());
        var restockService=new com.jiejie.fahuo.app.service.AdminRefundRestockService(jdbc,tm,
                new com.jiejie.fahuo.app.service.AdminWarehouseService(jdbc,tm,operationLogs),operationLogs);
        var restock=restockService.submit(merchantId,submitter,
                new com.jiejie.fahuo.app.service.AdminRefundRestockService.Command(toPay.orderNo(),"split-restock-key-001","两仓实物均已核实",true));
        // Race real package-service transactions from different warehouse tasks against
        // refund approval. The first call idempotently cancels an already-cancelled draft;
        // the second is rejected by the existing refund record. Both must acquire the
        // order lock before their task/package locks, avoiding the task-first deadlock.
        long legacyPackageId=jdbc.queryForObject("""
                SELECT id FROM logistics_package
                WHERE merchant_id=? AND fulfillment_id=? AND status='PACKED'
                """,Long.class,merchantId,fulfillmentB);
        var lockPool=java.util.concurrent.Executors.newFixedThreadPool(3);
        var lockReady=new java.util.concurrent.CountDownLatch(3);
        var lockStart=new java.util.concurrent.CountDownLatch(1);
        try {
            java.util.concurrent.Callable<com.jiejie.fahuo.app.service.AdminRefundRestockService.Restock> approveCall=()->{
                lockReady.countDown();
                if(!lockStart.await(5,java.util.concurrent.TimeUnit.SECONDS))
                    throw new IllegalStateException("refund/package lock race start timed out");
                return restockService.review(merchantId,restock.id(),reviewer,true,true,"原仓复核");
            };
            java.util.concurrent.Callable<String> cancelFirstWarehouse=()->{
                lockReady.countDown();
                if(!lockStart.await(5,java.util.concurrent.TimeUnit.SECONDS))
                    throw new IllegalStateException("first package lock race start timed out");
                return fulfillmentService.cancelPackage(merchantId,fulfillmentA,cancelledDraft.packageId(),fulfillmentActor)
                        .packages().stream().filter(p->p.packageId()==cancelledDraft.packageId())
                        .findFirst().orElseThrow().status();
            };
            java.util.concurrent.Callable<String> packSecondWarehouse=()->{
                lockReady.countDown();
                if(!lockStart.await(5,java.util.concurrent.TimeUnit.SECONDS))
                    throw new IllegalStateException("second package lock race start timed out");
                try {
                    return fulfillmentService.packPackage(merchantId,fulfillmentB,legacyPackageId,fulfillmentActor)
                            .packages().stream().filter(p->p.packageId()==legacyPackageId)
                            .findFirst().orElseThrow().status();
                } catch(BusinessException expectedActiveRefundConflict) {
                    assertEquals("ORDER_FULFILLMENT_BLOCKED",expectedActiveRefundConflict.getCode());
                    return "BLOCKED_BY_ACTIVE_REFUND";
                }
            };
            var approvalFuture=lockPool.submit(approveCall);
            var firstPackageFuture=lockPool.submit(cancelFirstWarehouse);
            var secondPackageFuture=lockPool.submit(packSecondWarehouse);
            assertTrue(lockReady.await(5,java.util.concurrent.TimeUnit.SECONDS));
            lockStart.countDown();
            assertEquals("APPROVED",approvalFuture.get(20,java.util.concurrent.TimeUnit.SECONDS).status());
            assertEquals("CANCELLED",firstPackageFuture.get(20,java.util.concurrent.TimeUnit.SECONDS));
            assertEquals("BLOCKED_BY_ACTIVE_REFUND",secondPackageFuture.get(20,java.util.concurrent.TimeUnit.SECONDS));
        } finally {
            lockStart.countDown();
            lockPool.shutdownNow();
            assertTrue(lockPool.awaitTermination(5,java.util.concurrent.TimeUnit.SECONDS));
        }
        // Repeating the same approval remains idempotent after the concurrent race.
        assertEquals("APPROVED",restockService.review(merchantId,restock.id(),reviewer,true,true,"原仓复核").status());
        assertEquals(10L,jdbc.queryForObject("SELECT on_hand_qty FROM inventory WHERE merchant_id=? AND warehouse_id=? AND sku_id=?",
                Long.class,merchantId,warehouseId,skuId));
        assertEquals(1L,jdbc.queryForObject("SELECT on_hand_qty FROM inventory WHERE merchant_id=? AND warehouse_id=? AND sku_id=?",
                Long.class,merchantId,secondWarehouse,skuId));
        assertEquals("REFUNDED",orders.getOrder(principal,toPay.orderNo()).orderStatus());
        assertEquals(2,jdbc.queryForObject("""
                SELECT COUNT(*) FROM order_fulfillment WHERE merchant_id=? AND order_id=? AND status='CANCELLED'
                """,Integer.class,merchantId,toPay.orderId()));
        assertEquals(2,jdbc.queryForObject("""
                SELECT COUNT(*) FROM order_fulfillment_event
                WHERE merchant_id=? AND order_id=? AND action='CANCEL_REFUND'
                """,Integer.class,merchantId,toPay.orderId()));
        assertEquals(6,jdbc.queryForObject("""
                SELECT COUNT(*) FROM logistics_package
                WHERE merchant_id=? AND order_id=? AND status='CANCELLED'
                """,Integer.class,merchantId,toPay.orderId()));
        assertEquals(6,jdbc.queryForObject("""
                SELECT COUNT(*) FROM order_fulfillment_event
                WHERE merchant_id=? AND order_id=? AND action='PACKAGE_CANCEL'
                """,Integer.class,merchantId,toPay.orderId()));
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

    @Test
    void verifiedWechatPaymentDeductsReservedInventoryExactlyOnce() throws Exception {
        JdbcTemplate jdbc = freshDatabase();
        Flyway.configure().dataSource(jdbc.getDataSource())
                .locations("classpath:db/migration").load().migrate();

        jdbc.update("INSERT INTO sys_merchant(merchant_code,merchant_name) VALUES('payment-test','支付测试商家')");
        Long merchantId = jdbc.queryForObject(
                "SELECT id FROM sys_merchant WHERE merchant_code='payment-test'", Long.class);
        jdbc.update("""
                INSERT INTO customer(merchant_id,customer_no,wx_openid,display_name,status)
                VALUES(?, 'KHPAYMENT001', 'payment-test-openid', '支付测试客户', 1)
                """, merchantId);
        Long customerId = jdbc.queryForObject(
                "SELECT id FROM customer WHERE merchant_id=? AND wx_openid='payment-test-openid'",
                Long.class, merchantId);
        ConsumerPrincipal principal = new ConsumerPrincipal(customerId, merchantId, "支付测试客户");

        jdbc.update("""
                INSERT INTO product(merchant_id,style_code,product_name,status,deleted,base_price)
                VALUES(?, 'PAY-STYLE', '支付测试商品', 1, 0, 50.00)
                """, merchantId);
        Long productId = jdbc.queryForObject(
                "SELECT id FROM product WHERE merchant_id=? AND style_code='PAY-STYLE'",
                Long.class, merchantId);
        jdbc.update("""
                INSERT INTO product_sku
                    (merchant_id,product_id,sku_code,color_name,size_name,status)
                VALUES(?, ?, 'PAY-SKU', '黑色', 'M', 1)
                """, merchantId, productId);
        Long skuId = jdbc.queryForObject(
                "SELECT id FROM product_sku WHERE merchant_id=? AND sku_code='PAY-SKU'",
                Long.class, merchantId);

        jdbc.update("INSERT INTO consumer_cart(merchant_id,customer_id) VALUES(?, ?)",
                merchantId, customerId);
        Long cartId = jdbc.queryForObject(
                "SELECT id FROM consumer_cart WHERE merchant_id=? AND customer_id=?",
                Long.class, merchantId, customerId);
        jdbc.update("""
                INSERT INTO consumer_cart_item(merchant_id,cart_id,sku_id,quantity,is_selected)
                VALUES(?, ?, ?, 2, 1)
                """, merchantId, cartId, skuId);

        jdbc.update("""
                INSERT INTO warehouse
                    (merchant_id,warehouse_code,warehouse_name,status,is_default,sort_order)
                VALUES(?, 'PAY-WH', '支付测试仓', 1, 1, 0)
                """, merchantId);
        Long warehouseId = jdbc.queryForObject(
                "SELECT id FROM warehouse WHERE merchant_id=? AND warehouse_code='PAY-WH'",
                Long.class, merchantId);
        jdbc.update("""
                INSERT INTO inventory(merchant_id,warehouse_id,sku_id,on_hand_qty,reserved_qty)
                VALUES(?, ?, ?, 10, 0)
                """, merchantId, warehouseId, skuId);
        jdbc.update("""
                INSERT INTO merchant_shipping_config(merchant_id,flat_shipping_fee,status)
                VALUES(?, 0.00, 1)
                """, merchantId);

        TransactionTemplate transaction = new TransactionTemplate(
                new DataSourceTransactionManager(jdbc.getDataSource()));
        ConsumerAddressService addressService = new ConsumerAddressService(jdbc, "payment-test");
        var address = transaction.execute(status -> addressService.create(principal,
                new ConsumerAddressService.AddressCommand(
                        "李四", "13800138001", "浙江省", "杭州市", "西湖区",
                        "支付测试路1号", null, true)));
        ConsumerPriceQuoteService quotes = new ConsumerPriceQuoteService(
                jdbc, new SchemeEPricingService(jdbc), "payment-test");
        ConsumerOrderService orders = new ConsumerOrderService(
                jdbc, quotes, addressService, "payment-test");
        var order = transaction.execute(status ->
                orders.createOrder(principal, address.id(), "payment-order-key-001", ""));

        String outTradeNo = "12345678901234567890123456789012";
        jdbc.update("""
                INSERT INTO payment_transaction
                    (merchant_id,order_id,customer_id,payment_channel,attempt_no,
                     out_trade_no,amount,currency,status)
                VALUES(?, ?, ?, 'WECHAT', 1, ?, 100.00, 'CNY', 'PREPAY')
                """, merchantId, order.orderId(), customerId, outTradeNo);

        var paymentRemote = new java.util.concurrent.atomic.AtomicReference<Transaction>();
        WechatPayGateway gateway = new WechatPayGateway() {
            @Override public boolean isEnabled() { return true; }
            @Override public String appId() { return "wx-payment-test"; }
            @Override public String merchantId() { return "1900000001"; }
            @Override public WechatPayGateway.PaymentInvocation createPrepay(
                    String no, int fen, String openid, String description, String timeExpire) {
                throw new UnsupportedOperationException();
            }
            @Override public Transaction query(String no) { return paymentRemote.get(); }
            @Override public void close(String no) { throw new UnsupportedOperationException(); }
            @Override public Transaction parseNotification(
                    String serial, String nonce, String signature, String timestamp,
                    String signatureType, String rawBody) {
                throw new UnsupportedOperationException();
            }
        };
        ConsumerPaymentService payments = new ConsumerPaymentService(
                jdbc, gateway, orders, new ObjectMapper(),
                new DataSourceTransactionManager(jdbc.getDataSource()), "payment-test");

        TransactionAmount amount = new TransactionAmount();
        amount.setCurrency("CNY");
        amount.setTotal(10000);
        TransactionPayer payer = new TransactionPayer();
        payer.setOpenid("payment-test-openid");
        Transaction paid = new Transaction();
        paid.setAppid("wx-payment-test");
        paid.setMchid("1900000001");
        paid.setOutTradeNo(outTradeNo);
        paid.setTransactionId("4200000000000000000000000000000001");
        paid.setTradeState(Transaction.TradeStateEnum.SUCCESS);
        paid.setTradeType(Transaction.TradeTypeEnum.JSAPI);
        paid.setAmount(amount);
        paid.setPayer(payer);
        paid.setSuccessTime(OffsetDateTime.now(ZoneOffset.ofHours(8)).toString());

        // A missing or mismatched remote result must never enable a second payment.
        var unverified=payments.getPaymentStatus(principal,order.orderNo());
        assertFalse(unverified.canStartPayment());
        assertTrue(unverified.remainingSeconds()>0&&unverified.remainingSeconds()<=900);
        Transaction unpaid=new Transaction();
        unpaid.setAppid("wx-payment-test");unpaid.setMchid("1900000001");
        unpaid.setOutTradeNo("WRONG-TRADE");unpaid.setTradeState(Transaction.TradeStateEnum.CLOSED);
        paymentRemote.set(unpaid);
        assertFalse(payments.getPaymentStatus(principal,order.orderNo()).canStartPayment());
        assertEquals("PREPAY",jdbc.queryForObject("SELECT status FROM payment_transaction WHERE out_trade_no=?",String.class,outTradeNo));
        unpaid.setOutTradeNo(outTradeNo);unpaid.setTradeState(Transaction.TradeStateEnum.USERPAYING);
        assertFalse(payments.getPaymentStatus(principal,order.orderNo()).canStartPayment());
        unpaid.setTradeState(Transaction.TradeStateEnum.NOTPAY);
        assertTrue(payments.getPaymentStatus(principal,order.orderNo()).canStartPayment());
        jdbc.update("UPDATE payment_transaction SET status='CREATING' WHERE out_trade_no=?",outTradeNo);
        assertFalse(payments.getPaymentStatus(principal,order.orderNo()).canStartPayment());
        jdbc.update("UPDATE payment_transaction SET status='PREPAY' WHERE out_trade_no=?",outTradeNo);
        paymentRemote.set(paid);
        // A signed-query result with a mismatched amount cannot settle.
        amount.setTotal(9999);
        assertThrows(org.springframework.web.server.ResponseStatusException.class,
                ()->payments.verifyExceptionPayment(merchantId,outTradeNo));
        assertEquals("UNPAID",jdbc.queryForObject("SELECT payment_status FROM sales_order WHERE id=?",String.class,order.orderId()));
        amount.setTotal(10000);
        // Lost notification: a merchant-scoped query recovers the normal transaction.
        assertEquals("SUCCESS:PAID",payments.verifyExceptionPayment(merchantId,outTradeNo));
        payments.handleVerifiedNotification(paid);
        payments.handleVerifiedNotification(paid);
        assertFalse(payments.getPaymentStatus(principal,order.orderNo()).canStartPayment());

        assertEquals("PAID", jdbc.queryForObject(
                "SELECT order_status FROM sales_order WHERE id=?", String.class, order.orderId()));
        assertEquals("PAID", jdbc.queryForObject(
                "SELECT payment_status FROM sales_order WHERE id=?", String.class, order.orderId()));
        assertEquals(new BigDecimal("100.00"), jdbc.queryForObject(
                "SELECT paid_amount FROM sales_order WHERE id=?", BigDecimal.class, order.orderId()));
        assertEquals(8L, jdbc.queryForObject(
                "SELECT on_hand_qty FROM inventory WHERE merchant_id=? AND warehouse_id=? AND sku_id=?",
                Long.class, merchantId, warehouseId, skuId));
        assertEquals(0L, jdbc.queryForObject(
                "SELECT reserved_qty FROM inventory WHERE merchant_id=? AND warehouse_id=? AND sku_id=?",
                Long.class, merchantId, warehouseId, skuId));
        assertEquals("DEDUCTED", jdbc.queryForObject("""
                SELECT status FROM sales_order_item_reservation
                WHERE merchant_id=? AND order_id=?
                """, String.class, merchantId, order.orderId()));
        assertEquals(1, jdbc.queryForObject("""
                SELECT COUNT(*) FROM inventory_txn
                WHERE merchant_id=? AND reference_type='SALES_ORDER'
                  AND reference_id=? AND txn_type='DEDUCT'
                """, Integer.class, merchantId, order.orderId()));
        assertEquals("SUCCESS", jdbc.queryForObject("""
                SELECT status FROM payment_transaction
                WHERE merchant_id=? AND out_trade_no=?
                """, String.class, merchantId, outTradeNo));

        var adminOrders=new com.jiejie.fahuo.app.service.AdminOrderService(jdbc,new DataSourceTransactionManager(jdbc.getDataSource()),orders,
                new com.jiejie.fahuo.system.service.OperationLogService(jdbc));
        assertEquals(1L,adminOrders.list(merchantId,order.orderNo(),"PAID","PAID","UNFULFILLED",warehouseId,customerId,null,null,1,20).total());
        jdbc.update("""
                INSERT INTO sys_staff(merchant_id,username,password_hash,display_name,status,failed_login_count,password_changed_at)
                VALUES(?,'order-test-admin','test-only-hash','测试订单管理员',1,0,NOW(3))
                """,merchantId);
        long actor=jdbc.queryForObject("SELECT id FROM sys_staff WHERE merchant_id=? AND username='order-test-admin'",Long.class,merchantId);
        assertEquals("内部核实备注",adminOrders.remark(merchantId,order.orderNo(),actor,"内部核实备注").merchantRemark());
        assertEquals("",orders.getOrder(principal,order.orderNo()).remark()==null?"":orders.getOrder(principal,order.orderNo()).remark());
        assertEquals("支付测试路1号",adminOrders.address(merchantId,order.orderNo(),actor).get("detailAddress").asText());
        assertEquals(2,jdbc.queryForObject("SELECT COUNT(*) FROM sys_operation_log WHERE merchant_id=? AND operator_id=? AND module='ORDER'",Integer.class,merchantId,actor));
        var orderDetail=adminOrders.detail(merchantId,order.orderNo());
        assertEquals(1,orderDetail.items().size());
        assertEquals(1,orderDetail.payments().size());
        assertNull(orderDetail.fulfillmentBlockReason());
        transaction.executeWithoutResult(s->adminOrders.requireFulfillable(merchantId,order.orderNo()));
        assertThrows(BusinessException.class,()->adminOrders.close(merchantId,order.orderNo(),actor));
        var shipping=new com.jiejie.fahuo.app.service.AdminShippingService(jdbc,new DataSourceTransactionManager(jdbc.getDataSource()),adminOrders);
        assertEquals(1L,shipping.list(merchantId,"WAITING",order.orderNo(),warehouseId,1,20).total());
        var task=shipping.create(merchantId,order.orderNo(),actor);
        assertEquals("PICKING",task.taskStatus());
        assertEquals(task.taskId(),shipping.create(merchantId,order.orderNo(),actor).taskId());
        var checkItem=shipping.detail(merchantId,order.orderNo()).items().get(0);
        assertThrows(BusinessException.class,()->shipping.ship(merchantId,order.orderNo(),actor,new com.jiejie.fahuo.app.service.AdminShippingService.ShipCommand("SF","SF123456789")));
        assertThrows(BusinessException.class,()->shipping.pack(merchantId,order.orderNo(),actor,java.util.List.of(new com.jiejie.fahuo.app.service.AdminShippingService.CheckItem(checkItem.itemId(),1))));
        assertEquals("PACKED",shipping.pack(merchantId,order.orderNo(),actor,java.util.List.of(new com.jiejie.fahuo.app.service.AdminShippingService.CheckItem(checkItem.itemId(),2))).taskStatus());
        assertNull(orders.getOrder(principal,order.orderNo()).shipment());
        var adminPayments = new com.jiejie.fahuo.app.service.AdminPaymentQueryService(jdbc);
        var page = adminPayments.list(merchantId, null, "SUCCESS", false, 1, 20);
        assertEquals(1L, page.total());
        assertEquals(outTradeNo, page.items().get(0).outTradeNo());
        assertEquals(new BigDecimal("100.00"), page.items().get(0).paidAmount());
        assertEquals(0L, adminPayments.list(merchantId, null, null, true, 1, 20).total());
        assertEquals(0L, adminPayments.list(merchantId, "missing-order", null, false, 1, 20).total());
        jdbc.update("INSERT INTO sys_merchant(merchant_code,merchant_name) VALUES('payment-other','其他商家')");
        Long otherMerchant = jdbc.queryForObject("SELECT id FROM sys_merchant WHERE merchant_code='payment-other'", Long.class);
        assertEquals(0L, adminPayments.list(otherMerchant, null, null, false, 1, 20).total());
        assertEquals(0L,adminOrders.list(otherMerchant,null,null,null,null,null,null,null,null,1,20).total());
        assertThrows(BusinessException.class,()->adminOrders.detail(otherMerchant,order.orderNo()));
        assertThrows(BusinessException.class,()->adminOrders.address(otherMerchant,order.orderNo(),1L));
        assertThrows(com.jiejie.fahuo.common.exception.BusinessException.class,
                () -> adminPayments.list(merchantId, null, "INVALID", false, 1, 20));
        // Simulate the WeChat gateway: no real refund or network call.
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        var remote = new java.util.concurrent.atomic.AtomicReference<com.jiejie.fahuo.app.wechat.WechatRefundGateway.RefundResult>();
        var fail = new java.util.concurrent.atomic.AtomicBoolean(true);
        var refundGateway = new com.jiejie.fahuo.app.wechat.WechatRefundGateway() {
            public boolean isEnabled(){return true;}
            public boolean refundCreationEnabled(){return true;}
            public RefundResult createRefund(String transactionId,String no,long fen,long total,String reason){
                calls.incrementAndGet();
                remote.set(new RefundResult(no,outTradeNo,transactionId,"refund-"+no,"SUCCESS",fen,total,"CNY"));
                if(fail.getAndSet(false))throw new IllegalStateException("simulated timeout");
                return remote.get();
            }
            public RefundResult queryRefund(String no){return remote.get();}
            public String parseRefundNotification(String serial,String nonce,String signature,String timestamp,String signType,String body){
                throw new UnsupportedOperationException();
            }
        };
        var refunds = new com.jiejie.fahuo.app.service.AdminRefundService(jdbc,refundGateway,
                new DataSourceTransactionManager(jdbc.getDataSource()));
        var pending = refunds.create(merchantId,1L,outTradeNo,new BigDecimal("40.00"),"测试退款","refund-key-test-001");
        assertEquals("UNKNOWN",pending.status());
        assertTrue(shipping.detail(merchantId,order.orderNo()).order().hasRefund());
        assertNotNull(shipping.detail(merchantId,order.orderNo()).fulfillmentBlockReason());
        assertThrows(BusinessException.class,()->shipping.ship(merchantId,order.orderNo(),actor,new com.jiejie.fahuo.app.service.AdminShippingService.ShipCommand("SF","SF123456789")));
        assertEquals("CANCELLED",shipping.cancel(merchantId,order.orderNo(),actor,"退款核实").taskStatus());
        assertThrows(BusinessException.class,()->shipping.create(merchantId,order.orderNo(),actor));
        var confirmed = refunds.create(merchantId,1L,outTradeNo,new BigDecimal("40.00"),"测试退款","refund-key-test-001");
        assertEquals(pending.outRefundNo(),confirmed.outRefundNo());
        assertEquals("SUCCESS",confirmed.status());
        assertEquals(new BigDecimal("40.00"),adminOrders.detail(merchantId,order.orderNo()).order().refundedAmount());
        var customerStats=new com.jiejie.fahuo.app.service.AdminCustomerService(jdbc,new DataSourceTransactionManager(jdbc.getDataSource()),new com.jiejie.fahuo.system.service.OperationLogService(jdbc));
        var stats=customerStats.get(merchantId,customerId);
        assertEquals(1L,stats.orderCount());
        assertEquals(1L,stats.paidOrderCount());
        assertEquals(new BigDecimal("100.00"),stats.grossPaid());
        assertEquals(new BigDecimal("40.00"),stats.refunded());
        assertEquals(new BigDecimal("60.00"),stats.netPaid());
        assertEquals(1,customerStats.orders(merchantId,customerId,1,20).size());
        assertNotNull(adminOrders.detail(merchantId,order.orderNo()).fulfillmentBlockReason());
        assertThrows(BusinessException.class,()->transaction.executeWithoutResult(s->adminOrders.requireFulfillable(merchantId,order.orderNo())));
        refunds.verifiedNotification(confirmed.outRefundNo());
        assertEquals("SUCCESS",refunds.get(merchantId,confirmed.outRefundNo()).status());
        assertEquals(2,calls.get());
        assertThrows(BusinessException.class,()->refunds.create(merchantId,1L,outTradeNo,new BigDecimal("61.00"),"超额","refund-key-test-002"));
        assertThrows(BusinessException.class,()->refunds.create(merchantId,1L,outTradeNo,new BigDecimal("41.00"),"测试退款","refund-key-test-001"));
        assertThrows(BusinessException.class,()->refunds.get(otherMerchant,confirmed.outRefundNo()));
        assertEquals(0,refunds.list(otherMerchant,null,50).size());
        assertEquals(1,refunds.list(merchantId,outTradeNo,50).size());
        assertEquals(8L,jdbc.queryForObject("SELECT on_hand_qty FROM inventory WHERE merchant_id=? AND warehouse_id=? AND sku_id=?",Long.class,merchantId,warehouseId,skuId));
        assertEquals(new BigDecimal("100.00"),jdbc.queryForObject("SELECT paid_amount FROM sales_order WHERE id=?",BigDecimal.class,order.orderId()));
        // Two concurrent requests compete for the remaining 60.00.
        try (var executor = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var start = new java.util.concurrent.CountDownLatch(1);
            java.util.concurrent.Callable<String> first = () -> {
                start.await();
                try { return refunds.create(merchantId,1L,outTradeNo,new BigDecimal("60.00"),"剩余退款","refund-key-race-001").status(); }
                catch (BusinessException e) { return e.getCode(); }
            };
            java.util.concurrent.Callable<String> second = () -> {
                start.await();
                try { return refunds.create(merchantId,1L,outTradeNo,new BigDecimal("60.00"),"剩余退款","refund-key-race-002").status(); }
                catch (BusinessException e) { return e.getCode(); }
            };
            var a = executor.submit(first);
            var b = executor.submit(second);
            start.countDown();
            var results = java.util.List.of(a.get(20,java.util.concurrent.TimeUnit.SECONDS),b.get(20,java.util.concurrent.TimeUnit.SECONDS));
            assertTrue(results.contains("SUCCESS"));
            assertTrue(results.contains("REFUND_AMOUNT_EXCEEDED"));
        }
        assertEquals(new BigDecimal("100.00"),jdbc.queryForObject("SELECT SUM(amount) FROM payment_refund WHERE merchant_id=?",BigDecimal.class,merchantId));
        assertEquals(2,refunds.list(merchantId,outTradeNo,50).size());
        // Reconciliation uses yesterday's synthetic provider bill; no real network.
        var date=java.time.LocalDate.now(java.time.ZoneId.of("Asia/Shanghai")).minusDays(1);
        jdbc.update("UPDATE payment_transaction SET success_time=? WHERE merchant_id=? AND out_trade_no=?",date.atTime(10,0),merchantId,outTradeNo);
        jdbc.update("UPDATE payment_refund SET created_at=? WHERE merchant_id=?",date.atTime(10,0),merchantId);
        var refundRows=jdbc.query("SELECT out_refund_no,refund_id,amount FROM payment_refund WHERE merchant_id=? ORDER BY id",
                (rs,n)->com.jiejie.fahuo.app.service.TradeBillFixtures.row(date,outTradeNo,paid.getTransactionId(),rs.getString(1),rs.getString(2),"SUCCESS",rs.getBigDecimal(3).toPlainString()),merchantId);
        String h=com.jiejie.fahuo.app.service.TradeBillFixtures.header();
        String paymentLine=com.jiejie.fahuo.app.service.TradeBillFixtures.row(date,outTradeNo,paid.getTransactionId(),null,null,"SUCCESS","100.00");
        String raw=h+"\n"+paymentLine+"\n"+String.join("\n",refundRows)+"\n"+com.jiejie.fahuo.app.service.TradeBillFixtures.summary(3,"100.00","100.00");
        var bill=new java.util.concurrent.atomic.AtomicReference<>(com.jiejie.fahuo.app.service.TradeBillFixtures.verified(raw));
        var reconGateway=new com.jiejie.fahuo.app.wechat.WechatBillGateway(){
            public boolean billEnabled(){return true;}
            public String appId(){return "wx-payment-test";}
            public String merchantId(){return "1900000001";}
            public VerifiedBill downloadTradeBill(java.time.LocalDate ignored){return bill.get();}
        };
        var recon=new com.jiejie.fahuo.app.service.PaymentReconciliationService(jdbc,reconGateway,new DataSourceTransactionManager(jdbc.getDataSource()),"payment-test");
        var matched=recon.run(merchantId,date);
        assertEquals("MATCHED",matched.status());
        assertEquals(0,matched.differenceCount());
        assertEquals(2,matched.refundCount());
        String wrong=com.jiejie.fahuo.app.service.TradeBillFixtures.row(date,outTradeNo,paid.getTransactionId(),null,null,"SUCCESS","101.00");
        String missing=com.jiejie.fahuo.app.service.TradeBillFixtures.row(date,"missing-trade","missing-txn",null,null,"SUCCESS","20.00");
        bill.set(com.jiejie.fahuo.app.service.TradeBillFixtures.verified(h+"\n"+wrong+"\n"+missing+"\n"+missing+"\n"+String.join("\n",refundRows)+"\n"+com.jiejie.fahuo.app.service.TradeBillFixtures.summary(5,"141.00","100.00")));
        var different=recon.run(merchantId,date);
        assertEquals("DIFFERENCES",different.status());
        var codes=recon.differences(merchantId,different.id(),1,50).stream().map(x->x.code()).toList();
        assertTrue(codes.contains("AMOUNT_OR_CURRENCY_MISMATCH"));
        assertTrue(codes.contains("MISSING_LOCAL"));
        assertTrue(codes.contains("DUPLICATE_BILL_ROW"));
        bill.set(com.jiejie.fahuo.app.service.TradeBillFixtures.verified(h+"\n"+String.join("\n",refundRows)+"\n"+com.jiejie.fahuo.app.service.TradeBillFixtures.summary(2,"0.00","100.00")));
        var localMissing=recon.run(merchantId,date);
        assertTrue(recon.differences(merchantId,localMissing.id(),1,50).stream().anyMatch(x->"MISSING_BILL".equals(x.code())));
        bill.set(com.jiejie.fahuo.app.service.TradeBillFixtures.verified("invalid"));
        assertEquals("FAILED",recon.run(merchantId,date).status());
        assertEquals(4,recon.list(merchantId,30).size());
        assertEquals(0,recon.list(otherMerchant,30).size());
        assertThrows(BusinessException.class,()->recon.differences(otherMerchant,matched.id(),1,50));
        assertThrows(BusinessException.class,()->recon.run(otherMerchant,date));
        // Simulate an exception queue entry, not a real payment state transition.
        jdbc.update("UPDATE sales_order SET order_status='PAYMENT_REVIEW',payment_review_reason='test review' WHERE id=?", order.orderId());
        var review = adminPayments.list(merchantId, null, null, true, 1, 20);
        assertEquals(1L, review.total());
        assertEquals("test review", review.items().get(0).reviewReason());
        assertEquals(0L, adminPayments.list(otherMerchant, null, null, true, 1, 20).total());

        var exceptions=new com.jiejie.fahuo.app.service.PaymentExceptionService(jdbc,
                new DataSourceTransactionManager(jdbc.getDataSource()),payments,refunds,"payment-test");
        exceptions.scan(merchantId);
        var cases=exceptions.list(merchantId,"OPEN",1,100);
        assertTrue(cases.total()>0);
        var reviewCase=cases.items().stream().filter(x->"ORDER_PAYMENT_REVIEW".equals(x.code())).findFirst().orElseThrow();
        exceptions.scan(merchantId);
        assertEquals(cases.total(),exceptions.list(merchantId,"OPEN",1,100).total());
        assertThrows(BusinessException.class,()->exceptions.get(otherMerchant,reviewCase.id()));
        assertEquals(0L,exceptions.list(otherMerchant,null,1,100).total());
        assertEquals("SUCCESS:PAYMENT_REVIEW",exceptions.sync(merchantId,reviewCase.id(),1L).lastSyncResult());
        assertThrows(BusinessException.class,()->exceptions.sync(merchantId,reviewCase.id(),1L));
        assertEquals("REVIEW_PENDING",exceptions.submit(merchantId,reviewCase.id(),1L,"已核实，待独立复核").status());
        assertThrows(BusinessException.class,()->exceptions.review(merchantId,reviewCase.id(),1L,true,"自审禁止"));
        assertEquals("OPEN",exceptions.review(merchantId,reviewCase.id(),2L,false,"需要补充说明").status());
        exceptions.submit(merchantId,reviewCase.id(),1L,"补充核实");
        assertEquals("REVIEWED",exceptions.review(merchantId,reviewCase.id(),2L,true,"仅确认核实记录").status());
        assertEquals("PAYMENT_REVIEW",jdbc.queryForObject("SELECT order_status FROM sales_order WHERE id=?",String.class,order.orderId()));
        assertEquals(8L,jdbc.queryForObject("SELECT on_hand_qty FROM inventory WHERE merchant_id=? AND warehouse_id=? AND sku_id=?",Long.class,merchantId,warehouseId,skuId));
        assertEquals("OPEN",exceptions.reopen(merchantId,reviewCase.id(),2L,"重新核实").status());
        assertEquals(7,exceptions.events(merchantId,reviewCase.id()).size());

        // Simulate a distinct second payment attempt confirmed by WeChat.
        String secondTradeNo="22345678901234567890123456789012";
        jdbc.update("""
                INSERT INTO payment_transaction(merchant_id,order_id,customer_id,payment_channel,attempt_no,out_trade_no,amount,currency,status)
                VALUES(?,?,?,'WECHAT',2,?,100.00,'CNY','PREPAY')
                """,merchantId,order.orderId(),customerId,secondTradeNo);
        paid.setOutTradeNo(secondTradeNo);
        paid.setTransactionId("4200000000000000000000000000000002");
        assertEquals("SUCCESS:PAYMENT_REVIEW",payments.verifyExceptionPayment(merchantId,secondTradeNo));
        assertEquals("SUCCESS:PAYMENT_REVIEW",payments.verifyExceptionPayment(merchantId,secondTradeNo));
        assertEquals(new BigDecimal("200.00"),jdbc.queryForObject("SELECT paid_amount FROM sales_order WHERE id=?",BigDecimal.class,order.orderId()));
        assertEquals(8L,jdbc.queryForObject("SELECT on_hand_qty FROM inventory WHERE merchant_id=? AND warehouse_id=? AND sku_id=?",Long.class,merchantId,warehouseId,skuId));
        paid.setTransactionId("4200000000000000000000000000000003");
        assertThrows(org.springframework.web.server.ResponseStatusException.class,()->payments.verifyExceptionPayment(merchantId,secondTradeNo));
        assertEquals(new BigDecimal("200.00"),jdbc.queryForObject("SELECT paid_amount FROM sales_order WHERE id=?",BigDecimal.class,order.orderId()));
        exceptions.scan(merchantId);
        assertTrue(exceptions.list(merchantId,"OPEN",1,100).items().stream().anyMatch(x->secondTradeNo.equals(x.referenceNo())&&"ORDER_PAYMENT_REVIEW".equals(x.code())));
        // Independent normal order: exercise verified payment through shipment.
        jdbc.update("INSERT INTO consumer_cart_item(merchant_id,cart_id,sku_id,quantity,is_selected) VALUES(?,?,?,1,1)",merchantId,cartId,skuId);
        var normal=transaction.execute(s->orders.createOrder(principal,address.id(),"payment-order-key-002",""));
        String normalTrade="32345678901234567890123456789012";
        jdbc.update("INSERT INTO payment_transaction(merchant_id,order_id,customer_id,payment_channel,attempt_no,out_trade_no,amount,currency,status) VALUES(?,?,?,'WECHAT',1,?,50.00,'CNY','PREPAY')",merchantId,normal.orderId(),customerId,normalTrade);
        amount.setTotal(5000);paid.setOutTradeNo(normalTrade);paid.setTransactionId("4200000000000000000000000000000004");paid.setSuccessTime(OffsetDateTime.now(ZoneOffset.ofHours(8)).toString());
        payments.handleVerifiedNotification(paid);
        shipping.create(merchantId,normal.orderNo(),actor);
        var normalItem=shipping.detail(merchantId,normal.orderNo()).items().get(0);
        shipping.pack(merchantId,normal.orderNo(),actor,java.util.List.of(new com.jiejie.fahuo.app.service.AdminShippingService.CheckItem(normalItem.itemId(),1)));
        var logistics=new com.jiejie.fahuo.app.service.AdminLogisticsService(jdbc,new DataSourceTransactionManager(jdbc.getDataSource()),adminOrders,new com.jiejie.fahuo.system.service.OperationLogService(jdbc));
        var waybill=logistics.register(merchantId,actor,new com.jiejie.fahuo.app.service.AdminLogisticsService.Register(normal.orderNo(),"EXTERNAL","external-test-1","SF","SF123456789"));
        assertThrows(BusinessException.class,()->logistics.get(otherMerchant,waybill.id()));
        assertThrows(BusinessException.class,()->shipping.cancel(merchantId,normal.orderNo(),actor,"已有运单"));
        assertThrows(BusinessException.class,()->shipping.ship(merchantId,normal.orderNo(),actor,new com.jiejie.fahuo.app.service.AdminShippingService.ShipCommand("SF","SF999999999")));
        byte[] fixture="%PDF-1.4\nfixture-not-a-real-label\n%%EOF".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        assertNotNull(logistics.upload(merchantId,waybill.id(),actor,fixture).labelSha256());
        var print=new com.jiejie.fahuo.app.service.AdminLogisticsService.PrintCommand(waybill.id(),"LOCAL","print-test-key-0001","测试");
        var job=logistics.enqueue(merchantId,actor,print);
        assertEquals(job.id(),logistics.enqueue(merchantId,actor,print).id());
        assertThrows(BusinessException.class,()->logistics.claim(merchantId,job.id(),actor,"CLOUD"));
        assertThrows(BusinessException.class,()->logistics.pdf(merchantId,job.id(),actor,"LOCAL"));
        assertThrows(BusinessException.class,()->shipping.ship(merchantId,normal.orderNo(),actor,new com.jiejie.fahuo.app.service.AdminShippingService.ShipCommand("SF","SF123456789")));
        logistics.claim(merchantId,job.id(),actor,"LOCAL");
        assertThrows(BusinessException.class,()->logistics.pdf(merchantId,job.id(),actor+1,"LOCAL"));
        assertArrayEquals(fixture,logistics.pdf(merchantId,job.id(),actor,"LOCAL"));
        assertThrows(BusinessException.class,()->logistics.claim(merchantId,job.id(),actor,"LOCAL"));
        assertThrows(BusinessException.class,()->logistics.voidExternal(merchantId,waybill.id(),actor,"作废"));
        assertEquals("SUBMITTED",logistics.finish(merchantId,job.id(),actor,"LOCAL",new com.jiejie.fahuo.app.service.AdminLogisticsService.Finish("SUBMITTED","已提交打印")).status());
        var cloud=logistics.enqueue(merchantId,actor,new com.jiejie.fahuo.app.service.AdminLogisticsService.PrintCommand(waybill.id(),"CLOUD","print-test-key-0002","云打印测试"));
        logistics.claim(merchantId,cloud.id(),actor,"CLOUD");
        assertArrayEquals(fixture,logistics.pdf(merchantId,cloud.id(),actor,"CLOUD"));
        assertEquals("UNKNOWN",logistics.finish(merchantId,cloud.id(),actor,"CLOUD",new com.jiejie.fahuo.app.service.AdminLogisticsService.Finish("UNKNOWN","需核实纸质输出")).status());
        var queued=logistics.enqueue(merchantId,actor,new com.jiejie.fahuo.app.service.AdminLogisticsService.PrintCommand(waybill.id(),"CLOUD","print-test-key-0003","人工核实后重打测试"));
        assertEquals("CANCELLED",logistics.cancelQueued(merchantId,queued.id(),actor,"不再重打").status());
        var result=shipping.batch(merchantId,actor,java.util.List.of(new com.jiejie.fahuo.app.service.AdminShippingService.BatchItem(normal.orderNo(),"SF","SF123456789"),new com.jiejie.fahuo.app.service.AdminShippingService.BatchItem("missing","SF","SF987654321")));
        assertTrue(result.get(0).success());assertFalse(result.get(1).success());
        var shipped=shipping.ship(merchantId,normal.orderNo(),actor,new com.jiejie.fahuo.app.service.AdminShippingService.ShipCommand("SF","SF123456789"));
        assertEquals("SHIPPED",shipped.fulfillmentStatus());
        assertEquals("SF123456789",orders.getOrder(principal,normal.orderNo()).shipment().trackingNo());
        assertEquals(3,shipping.detail(merchantId,normal.orderNo()).events().size());
        assertThrows(BusinessException.class,()->shipping.ship(merchantId,normal.orderNo(),actor,new com.jiejie.fahuo.app.service.AdminShippingService.ShipCommand("SF","SF987654321")));
        assertThrows(BusinessException.class,()->shipping.cancel(merchantId,normal.orderNo(),actor,"取消"));
        assertThrows(BusinessException.class,()->shipping.detail(otherMerchant,normal.orderNo()));
        assertThrows(BusinessException.class,()->refunds.create(merchantId,actor,normalTrade,new BigDecimal("1.00"),"已发货","refund-key-shipped-01"));
        assertEquals(7L,jdbc.queryForObject("SELECT on_hand_qty FROM inventory WHERE merchant_id=? AND warehouse_id=? AND sku_id=?",Long.class,merchantId,warehouseId,skuId));
        // A second packed order cannot reuse a tracking number; the entire failed transaction rolls back.
        jdbc.update("INSERT INTO consumer_cart_item(merchant_id,cart_id,sku_id,quantity,is_selected) VALUES(?,?,?,1,1)",merchantId,cartId,skuId);
        var next=transaction.execute(s->orders.createOrder(principal,address.id(),"payment-order-key-003",""));
        String nextTrade="42345678901234567890123456789012";
        jdbc.update("INSERT INTO payment_transaction(merchant_id,order_id,customer_id,payment_channel,attempt_no,out_trade_no,amount,currency,status) VALUES(?,?,?,'WECHAT',1,?,50.00,'CNY','PREPAY')",merchantId,next.orderId(),customerId,nextTrade);
        paid.setOutTradeNo(nextTrade);paid.setTransactionId("4200000000000000000000000000000005");paid.setSuccessTime(OffsetDateTime.now(ZoneOffset.ofHours(8)).toString());
        payments.handleVerifiedNotification(paid);
        shipping.create(merchantId,next.orderNo(),actor);
        var nextItem=shipping.detail(merchantId,next.orderNo()).items().get(0);
        shipping.pack(merchantId,next.orderNo(),actor,java.util.List.of(new com.jiejie.fahuo.app.service.AdminShippingService.CheckItem(nextItem.itemId(),1)));
        assertThrows(BusinessException.class,()->shipping.ship(merchantId,next.orderNo(),actor,new com.jiejie.fahuo.app.service.AdminShippingService.ShipCommand("SF","sf123456789")));
        assertEquals("PACKED",shipping.detail(merchantId,next.orderNo()).order().taskStatus());
        assertEquals("UNFULFILLED",orders.getOrder(principal,next.orderNo()).fulfillmentStatus());
        assertNull(orders.getOrder(principal,next.orderNo()).shipment());
        var wxBill=logistics.register(merchantId,actor,new com.jiejie.fahuo.app.service.AdminLogisticsService.Register(next.orderNo(),"WECHAT","wx-order-test","SF","SF987654321"));
        assertEquals("SHIPPED",shipping.ship(merchantId,next.orderNo(),actor,new com.jiejie.fahuo.app.service.AdminShippingService.ShipCommand("SF","SF987654321")).taskStatus());
        var trackGateway=new com.jiejie.fahuo.app.wechat.WechatLogisticsGateway(){
            public boolean enabled(){return true;}
            public java.util.List<Track> path(String no,String openid,String carrier,String tracking){
                assertEquals("wx-order-test",no);assertEquals("payment-test-openid",openid);assertEquals("SF",carrier);assertEquals("SF987654321",tracking);
                return java.util.List.of(new Track(1700000000L,100001,"已揽收"));
            }
        };
        assertEquals("SUCCESS",logistics.sync(merchantId,wxBill.id(),actor,trackGateway,"payment-test").syncStatus());
        assertEquals("已揽收",orders.getOrder(principal,next.orderNo()).shipment().tracks().get(0).description());
        assertThrows(BusinessException.class,()->logistics.sync(merchantId,wxBill.id(),actor,trackGateway,"payment-test"));
        jdbc.update("UPDATE logistics_waybill SET sync_at=DATE_SUB(NOW(3),INTERVAL 2 MINUTE) WHERE id=?",wxBill.id());
        var failedGateway=new com.jiejie.fahuo.app.wechat.WechatLogisticsGateway(){
            public boolean enabled(){return true;}
            public java.util.List<Track> path(String no,String openid,String carrier,String tracking){throw new IllegalStateException("test failure");}
        };
        assertEquals("FAILED",logistics.sync(merchantId,wxBill.id(),actor,failedGateway,"payment-test").syncStatus());
        assertEquals(1,orders.getOrder(principal,next.orderNo()).shipment().tracks().size());
        // Consumers can refresh only their own shipped WECHAT waybill; the same
        // 60-second server-side cooldown is shared with merchant-side queries.
        jdbc.update("INSERT INTO customer(merchant_id,customer_no,wx_openid,display_name,status) VALUES(?,'KHPAYMENT002','payment-other-openid','其他客户',1)",merchantId);
        long otherCustomerId=jdbc.queryForObject("SELECT id FROM customer WHERE merchant_id=? AND wx_openid='payment-other-openid'",Long.class,merchantId);
        var otherCustomerPrincipal=new ConsumerPrincipal(otherCustomerId,merchantId,"其他客户");
        var consumerLogistics=new com.jiejie.fahuo.app.service.ConsumerLogisticsService(jdbc,new DataSourceTransactionManager(jdbc.getDataSource()));
        jdbc.update("UPDATE logistics_waybill SET sync_at=DATE_SUB(NOW(3),INTERVAL 2 MINUTE) WHERE id=?",wxBill.id());
        assertEquals("SUCCESS",consumerLogistics.refresh(principal,next.orderNo(),trackGateway,"payment-test").syncStatus());
        assertEquals(1,orders.getOrder(principal,next.orderNo()).shipment().tracks().size());
        assertThrows(BusinessException.class,()->consumerLogistics.refresh(otherCustomerPrincipal,next.orderNo(),trackGateway,"payment-test"));
        assertThrows(BusinessException.class,()->consumerLogistics.refresh(principal,next.orderNo(),trackGateway,"payment-test"));
        assertEquals(6L,jdbc.queryForObject("SELECT on_hand_qty FROM inventory WHERE merchant_id=? AND warehouse_id=? AND sku_id=?",Long.class,merchantId,warehouseId,skuId));
        var restockLogs=new com.jiejie.fahuo.system.service.OperationLogService(jdbc);
        var restockTm=new DataSourceTransactionManager(jdbc.getDataSource());
        var restocks=new com.jiejie.fahuo.app.service.AdminRefundRestockService(jdbc,restockTm,new com.jiejie.fahuo.app.service.AdminWarehouseService(jdbc,restockTm,restockLogs),restockLogs);
        assertThrows(BusinessException.class,()->restocks.submit(merchantId,actor,new com.jiejie.fahuo.app.service.AdminRefundRestockService.Command(normal.orderNo(),"restock-key-shipped","已发货",true)));
        jdbc.update("INSERT INTO consumer_cart_item(merchant_id,cart_id,sku_id,quantity,is_selected) VALUES(?,?,?,1,1)",merchantId,cartId,skuId);
        var refundable=transaction.execute(s->orders.createOrder(principal,address.id(),"payment-order-key-004",""));
        String refundableTrade="52345678901234567890123456789012";
        jdbc.update("INSERT INTO payment_transaction(merchant_id,order_id,customer_id,payment_channel,attempt_no,out_trade_no,amount,currency,status) VALUES(?,?,?,'WECHAT',1,?,50.00,'CNY','PREPAY')",merchantId,refundable.orderId(),customerId,refundableTrade);
        paid.setOutTradeNo(refundableTrade);paid.setTransactionId("4200000000000000000000000000000006");paid.setSuccessTime(OffsetDateTime.now(ZoneOffset.ofHours(8)).toString());
        payments.handleVerifiedNotification(paid);
        var command=new com.jiejie.fahuo.app.service.AdminRefundRestockService.Command(refundable.orderNo(),"restock-key-00001","原仓商品已核实",true);
        assertThrows(BusinessException.class,()->restocks.submit(merchantId,actor,command));
        var refundGateway2=new com.jiejie.fahuo.app.wechat.WechatRefundGateway(){
            public boolean isEnabled(){return true;}
            public boolean refundCreationEnabled(){return true;}
            public RefundResult createRefund(String txn,String no,long fen,long total,String reason){return new RefundResult(no,refundableTrade,txn,"refund-"+no,"SUCCESS",fen,total,"CNY");}
            public RefundResult queryRefund(String no){throw new UnsupportedOperationException();}
            public String parseRefundNotification(String serial,String nonce,String signature,String timestamp,String signType,String body){throw new UnsupportedOperationException();}
        };
        var refundableService=new com.jiejie.fahuo.app.service.AdminRefundService(jdbc,refundGateway2,restockTm);
        var aftersale=new com.jiejie.fahuo.app.service.AdminAftersaleService(jdbc,restockTm);
        assertThrows(BusinessException.class,()->refundableService.retryLegacy(merchantId,refundableTrade,new BigDecimal("50.00"),"新退款","new-legacy-key-001"));
        var cancelled=aftersale.submit(principal,refundable.orderNo(),"撤销测试");
        assertThrows(BusinessException.class,()->shipping.create(merchantId,refundable.orderNo(),actor));
        assertEquals("CANCELLED",aftersale.cancel(principal,refundable.orderNo(),cancelled.id()).status());
        var requested=aftersale.submit(principal,refundable.orderNo(),"整单退款");
        assertEquals(requested.id(),aftersale.submit(principal,refundable.orderNo(),"整单退款").id());
        assertThrows(BusinessException.class,()->aftersale.detail(otherMerchant,requested.id()));
        assertNull(aftersale.consumerGet(new com.jiejie.fahuo.auth.model.ConsumerPrincipal(customerId+1,merchantId,"其他客户"),refundable.orderNo()));
        assertThrows(BusinessException.class,()->refundableService.executeApproved(merchantId,requested.id()));
        aftersale.review(merchantId,requested.id(),actor,true,"确认未发货",null);
        assertThrows(BusinessException.class,()->aftersale.approve(merchantId,requested.id(),actor,"自审"));
        assertThrows(BusinessException.class,()->refundableService.create(merchantId,actor,refundableTrade,new BigDecimal("50.00"),"绕过审批","refund-key-bypass-01"));
        jdbc.update("""
            INSERT INTO sys_staff(merchant_id,username,password_hash,display_name,status,failed_login_count,password_changed_at)
            VALUES(?,'restock-reviewer','test-only-hash','库存复核员',1,0,NOW(3))
            """,merchantId);
        long reviewer=jdbc.queryForObject("SELECT id FROM sys_staff WHERE merchant_id=? AND username='restock-reviewer'",Long.class,merchantId);
        var approved=aftersale.approve(merchantId,requested.id(),reviewer,"资金核实");
        assertEquals("CREATING",approved.refundStatus());
        assertEquals(approved.refundNo(),aftersale.approve(merchantId,requested.id(),reviewer,"资金核实").refundNo());
        assertEquals("SUCCESS",refundableService.executeApproved(merchantId,requested.id()).status());
        assertEquals("SUCCESS",refundableService.executeApproved(merchantId,requested.id()).status());
        assertEquals("SUCCESS",aftersale.consumerGet(principal,refundable.orderNo()).refundStatus());
        var restock=restocks.submit(merchantId,actor,command);
        assertEquals(restock.id(),restocks.submit(merchantId,actor,command).id());
        assertEquals(5L,jdbc.queryForObject("SELECT on_hand_qty FROM inventory WHERE merchant_id=? AND warehouse_id=? AND sku_id=?",Long.class,merchantId,warehouseId,skuId));
        assertThrows(BusinessException.class,()->restocks.review(merchantId,restock.id(),actor,true,true,"自审"));
        assertThrows(BusinessException.class,()->restocks.review(merchantId,restock.id(),reviewer,true,false,"未核实实物"));
        assertThrows(BusinessException.class,()->restocks.review(otherMerchant,restock.id(),reviewer,true,true,"越权"));
        assertEquals("APPROVED",restocks.review(merchantId,restock.id(),reviewer,true,true,"实物及凭证确认").status());
        restocks.review(merchantId,restock.id(),reviewer,true,true,"实物及凭证确认");
        assertEquals(6L,jdbc.queryForObject("SELECT on_hand_qty FROM inventory WHERE merchant_id=? AND warehouse_id=? AND sku_id=?",Long.class,merchantId,warehouseId,skuId));
        assertEquals("REFUNDED",orders.getOrder(principal,refundable.orderNo()).orderStatus());
        assertEquals("PAID",orders.getOrder(principal,refundable.orderNo()).paymentStatus());
        assertThrows(BusinessException.class,()->shipping.create(merchantId,refundable.orderNo(),actor));
        assertThrows(BusinessException.class,()->restocks.submit(merchantId,actor,new com.jiejie.fahuo.app.service.AdminRefundRestockService.Command(refundable.orderNo(),"restock-key-00002","重复恢复",true)));
        var returned=aftersale.submit(principal,normal.orderNo(),"已发货整单退货");
        assertEquals("RETURN_REFUND",returned.type());
        aftersale.review(merchantId,returned.id(),actor,true,"同意退货","测试仓库退货指引");
        assertThrows(BusinessException.class,()->aftersale.approve(merchantId,returned.id(),reviewer,"未验收"));
        aftersale.sendReturn(principal,normal.orderNo(),returned.id(),"SF","RETURN12345");
        assertThrows(BusinessException.class,()->aftersale.inspect(merchantId,returned.id(),actor,"SELLABLE",false,"未收到"));
        aftersale.inspect(merchantId,returned.id(),actor,"SELLABLE",true,"全部收到可售");
        aftersale.approve(merchantId,returned.id(),reviewer,"资金核实");
        var shippedRefundGateway=new com.jiejie.fahuo.app.wechat.WechatRefundGateway(){
            public boolean isEnabled(){return true;}
            public boolean refundCreationEnabled(){return true;}
            public RefundResult createRefund(String txn,String no,long fen,long total,String reason){return new RefundResult(no,normalTrade,txn,"refund-"+no,"SUCCESS",fen,total,"CNY");}
            public RefundResult queryRefund(String no){throw new UnsupportedOperationException();}
            public String parseRefundNotification(String serial,String nonce,String signature,String timestamp,String signType,String body){throw new UnsupportedOperationException();}
        };
        var shippedRefunds=new com.jiejie.fahuo.app.service.AdminRefundService(jdbc,shippedRefundGateway,restockTm);
        assertEquals("SUCCESS",shippedRefunds.executeApproved(merchantId,returned.id()).status());
        var returnedStock=restocks.submit(merchantId,actor,new com.jiejie.fahuo.app.service.AdminRefundRestockService.Command(normal.orderNo(),"restock-key-return-001","整单退回原仓",true));
        restocks.review(merchantId,returnedStock.id(),reviewer,true,true,"独立实物核实");
        assertEquals("REFUNDED",orders.getOrder(principal,normal.orderNo()).orderStatus());
        assertEquals(7L,jdbc.queryForObject("SELECT on_hand_qty FROM inventory WHERE merchant_id=? AND warehouse_id=? AND sku_id=?",Long.class,merchantId,warehouseId,skuId));
        assertThrows(BusinessException.class,()->aftersale.closeQuarantine(merchantId,returned.id(),reviewer));
        assertEquals(5,aftersale.events(merchantId,returned.id()).size());
        var publicTimeline=aftersale.consumerEvents(principal,normal.orderNo(),returned.id());
        assertEquals(java.util.List.of("SUBMIT","ACCEPT","RETURN_SENT","INSPECT","FINANCE_APPROVE"),
                publicTimeline.stream().map(com.jiejie.fahuo.app.service.AdminAftersaleService.ConsumerEvent::action).toList());
        assertThrows(BusinessException.class,()->aftersale.consumerEvents(otherCustomerPrincipal,normal.orderNo(),returned.id()));
        assertThrows(BusinessException.class,()->aftersale.events(otherMerchant,returned.id()));
        var isolated=aftersale.submit(principal,next.orderNo(),"整单隔离退货");
        aftersale.review(merchantId,isolated.id(),actor,true,"同意退货","测试退货指引");
        aftersale.sendReturn(principal,next.orderNo(),isolated.id(),"ZTO","ISOLATED12345");
        aftersale.inspect(merchantId,isolated.id(),actor,"QUARANTINE",true,"整单隔离");
        var isolationApproval=aftersale.approve(merchantId,isolated.id(),reviewer,"全额退款");
        assertEquals(isolationApproval.refundNo(),aftersale.approvedRefundNo(merchantId,isolated.id()));
        var isolatedRemote=new java.util.concurrent.atomic.AtomicReference<com.jiejie.fahuo.app.wechat.WechatRefundGateway.RefundResult>();
        var isolatedCalls=new java.util.concurrent.atomic.AtomicInteger();
        var isolationGateway=new com.jiejie.fahuo.app.wechat.WechatRefundGateway(){
            public boolean isEnabled(){return true;}
            public boolean refundCreationEnabled(){return true;}
            public RefundResult createRefund(String txn,String no,long fen,long total,String reason){
                isolatedCalls.incrementAndGet();
                isolatedRemote.set(new RefundResult(no,nextTrade,txn,"refund-"+no,"SUCCESS",fen,total,"CNY"));
                throw new IllegalStateException("simulated timeout");
            }
            public RefundResult queryRefund(String no){return isolatedRemote.get();}
            public String parseRefundNotification(String serial,String nonce,String signature,String timestamp,String signType,String body){throw new UnsupportedOperationException();}
        };
        var isolationRefund=new com.jiejie.fahuo.app.service.AdminRefundService(jdbc,isolationGateway,restockTm);
        assertEquals("UNKNOWN",isolationRefund.executeApproved(merchantId,isolated.id()).status());
        assertThrows(BusinessException.class,()->aftersale.closeQuarantine(merchantId,isolated.id(),reviewer));
        assertEquals("SUCCESS",isolationRefund.sync(merchantId,aftersale.approvedRefundNo(merchantId,isolated.id())).status());
        assertEquals("SUCCESS",isolationRefund.executeApproved(merchantId,isolated.id()).status());
        assertEquals(1,isolatedCalls.get());
        assertThrows(BusinessException.class,()->restocks.submit(merchantId,actor,new com.jiejie.fahuo.app.service.AdminRefundRestockService.Command(next.orderNo(),"restock-isolated-001","隔离不可售",true)));
        assertThrows(BusinessException.class,()->aftersale.closeQuarantine(merchantId,isolated.id(),actor));
        assertEquals("REFUNDED",aftersale.closeQuarantine(merchantId,isolated.id(),reviewer).orderStatus());
        assertEquals(7L,jdbc.queryForObject("SELECT on_hand_qty FROM inventory WHERE merchant_id=? AND warehouse_id=? AND sku_id=?",Long.class,merchantId,warehouseId,skuId));
        var cost=new com.jiejie.fahuo.app.service.AdminCostService(jdbc,restockTm,restockLogs);
        var reportDate=java.time.LocalDate.now(java.time.ZoneId.of("Asia/Shanghai"));
        assertTrue(cost.report(merchantId,reportDate.minusDays(1),reportDate).excludedOrders()>0);
        var inv=cost.stocks(merchantId,warehouseId,skuId,true,1,20).items().get(0);
        var valuation=new com.jiejie.fahuo.app.service.AdminCostService.Command(inv.id(),"cost-opening-00001",new BigDecimal("140.00"),"期初凭证");
        var adjustment=cost.submit(merchantId,actor,valuation);
        assertEquals(adjustment.id(),cost.submit(merchantId,actor,valuation).id());
        assertThrows(BusinessException.class,()->cost.review(merchantId,adjustment.id(),actor,true,"自审"));
        cost.review(merchantId,adjustment.id(),reviewer,true,"凭证核实");
        assertEquals(new BigDecimal("20.00000000"),cost.stocks(merchantId,warehouseId,skuId,false,1,20).items().get(0).averageCost());
        assertEquals(0L,cost.stocks(merchantId,warehouseId,skuId,true,1,20).total());
        assertThrows(BusinessException.class,()->cost.review(otherMerchant,adjustment.id(),reviewer,true,"越权"));
        jdbc.update("INSERT INTO consumer_cart_item(merchant_id,cart_id,sku_id,quantity,is_selected) VALUES(?,?,?,1,1)",merchantId,cartId,skuId);
        var costOrder=transaction.execute(s->orders.createOrder(principal,address.id(),"payment-order-cost-001",""));
        String costTrade="62345678901234567890123456789012";
        jdbc.update("INSERT INTO payment_transaction(merchant_id,order_id,customer_id,payment_channel,attempt_no,out_trade_no,amount,currency,status) VALUES(?,?,?,'WECHAT',1,?,50.00,'CNY','PREPAY')",merchantId,costOrder.orderId(),customerId,costTrade);
        paid.setOutTradeNo(costTrade);paid.setTransactionId("4200000000000000000000000000000007");paid.setSuccessTime(OffsetDateTime.now(ZoneOffset.ofHours(8)).toString());
        payments.handleVerifiedNotification(paid);
        var costRow=cost.orders(merchantId,reportDate.minusDays(1),reportDate,1,100).items().stream().filter(o->o.id()==costOrder.orderId()).findFirst().orElseThrow();
        assertEquals(0,new BigDecimal("20.00").compareTo(costRow.saleCost()));
        assertEquals(0,new BigDecimal("30.00").compareTo(costRow.contribution()));
        var stale=cost.submit(merchantId,actor,new com.jiejie.fahuo.app.service.AdminCostService.Command(inv.id(),"cost-stale-000001",new BigDecimal("110.00"),"待复核"));
        var second=cost.submit(merchantId,actor,new com.jiejie.fahuo.app.service.AdminCostService.Command(inv.id(),"cost-second-00001",new BigDecimal("120.00"),"调整"));
        cost.review(merchantId,second.id(),reviewer,true,"核实");
        assertThrows(BusinessException.class,()->cost.review(merchantId,stale.id(),reviewer,true,"旧版本"));
        assertEquals(1L,cost.report(merchantId,reportDate.minusDays(1),reportDate).knownOrders());
        assertTrue(cost.flows(merchantId,inv.id(),1,20).total()>0);
        var analytics=new com.jiejie.fahuo.app.service.AdminAnalyticsService(jdbc,restockTm,restockLogs);
        var dash=analytics.dashboard(merchantId,reportDate.minusDays(1),reportDate);
        assertEquals(2,dash.daily().size());
        assertEquals(dash.normalPaid(),dash.daily().stream().mapToLong(d->d.normalPaid()).sum());
        assertTrue(dash.normalPaid()>0);
        assertTrue(dash.receipts().compareTo(dash.orderPaid())>=0);
        assertTrue(dash.cohortRefunds().signum()>0);
        assertTrue(dash.refundedOrders()>0);
        assertTrue(dash.refundedOrders()<=dash.normalPaid());
        assertEquals(dash.refundedOrders(),dash.daily().stream().mapToLong(d->d.refundedOrders()).sum());
        assertEquals(dash.created(),dash.daily().stream().mapToLong(d->d.created()).sum());
        assertEquals(0,dash.orderPaid().compareTo(dash.daily().stream().map(d->d.orderPaid()).reduce(BigDecimal.ZERO,BigDecimal::add)));
        var rankings=analytics.rankings(merchantId,reportDate.minusDays(1),reportDate);
        assertFalse(rankings.products().isEmpty());
        assertFalse(rankings.skus().isEmpty());
        assertEquals(dash.normalPaid(),rankings.customers().get(0).orders());
        assertEquals(0L,analytics.dashboard(otherMerchant,reportDate.minusDays(1),reportDate).normalPaid());
        assertTrue(analytics.rankings(otherMerchant,reportDate.minusDays(1),reportDate).customers().isEmpty());
        assertThrows(BusinessException.class,()->analytics.dashboard(merchantId,reportDate.minusDays(400),reportDate));
        byte[] xlsx=analytics.export(merchantId,actor,reportDate.minusDays(1),reportDate);
        assertEquals('P',(char)xlsx[0]);assertEquals('K',(char)xlsx[1]);
        var workbookParts=new java.util.HashMap<String,String>();
        try(var zip=new java.util.zip.ZipInputStream(new java.io.ByteArrayInputStream(xlsx))){
            java.util.zip.ZipEntry entry;
            while((entry=zip.getNextEntry())!=null)workbookParts.put(entry.getName(),new String(zip.readAllBytes(),java.nio.charset.StandardCharsets.UTF_8));
        }catch(java.io.IOException e){throw new AssertionError(e);}
        assertEquals(5,workbookParts.size());
        assertTrue(workbookParts.containsKey("[Content_Types].xml"));
        String sheet=workbookParts.get("xl/worksheets/sheet1.xml");
        assertNotNull(sheet);
        assertTrue(sheet.contains("该付款群组已成功退款订单数"));
        assertTrue(sheet.contains(reportDate.toString()));
        assertFalse(sheet.contains("<f>"));
        assertFalse(sheet.contains("payment-test-openid"));
        assertFalse(sheet.contains("13800138000"));
        assertEquals(3,sheet.split("<row r=", -1).length-1);
        
    }


    @Test
    void warehouseOperationsProtectReservationsAndAllowSuperAdminSelfApproval(){
        JdbcTemplate jdbc=freshDatabase();
        Flyway.configure().dataSource(jdbc.getDataSource()).locations("classpath:db/migration").load().migrate();
        jdbc.update("INSERT INTO sys_merchant(merchant_code,merchant_name) VALUES('warehouse-test','仓库测试')");
        long m=jdbc.queryForObject("SELECT id FROM sys_merchant WHERE merchant_code='warehouse-test'",Long.class);
        for(String name:java.util.List.of("wh-submit","wh-review"))jdbc.update("""
            INSERT INTO sys_staff(merchant_id,username,password_hash,display_name,status,failed_login_count,password_changed_at)
            VALUES(?,?,'test-only-hash',?,1,0,NOW(3))
            """,m,name,name);
        long actor=jdbc.queryForObject("SELECT id FROM sys_staff WHERE merchant_id=? AND username='wh-submit'",Long.class,m);
        long reviewer=jdbc.queryForObject("SELECT id FROM sys_staff WHERE merchant_id=? AND username='wh-review'",Long.class,m);
        jdbc.update("INSERT INTO product(merchant_id,style_code,product_name,status,deleted,base_price) VALUES(?,'WH-STYLE','库存商品',1,0,10.00)",m);
        long product=jdbc.queryForObject("SELECT id FROM product WHERE merchant_id=? AND style_code='WH-STYLE'",Long.class,m);
        jdbc.update("INSERT INTO product_sku(merchant_id,product_id,sku_code,color_name,size_name,status) VALUES(?,?,'WH-SKU','黑色','M',1)",m,product);
        long sku=jdbc.queryForObject("SELECT id FROM product_sku WHERE merchant_id=? AND sku_code='WH-SKU'",Long.class,m);
        var svc=new com.jiejie.fahuo.app.service.AdminWarehouseService(jdbc,new DataSourceTransactionManager(jdbc.getDataSource()),new com.jiejie.fahuo.system.service.OperationLogService(jdbc));
        var options=svc.skuOptions(m,"黑色",1,20);
        assertEquals(1L,options.total());
        var option=options.items().get(0);
        assertEquals(sku,option.skuId());
        assertEquals("库存商品",option.productName());
        assertEquals("黑色",option.colorName());
        assertEquals("M",option.sizeName());
        assertEquals(0L,svc.skuOptions(m+1,"WH-SKU",1,20).total());
        var a=svc.saveWarehouse(m,null,actor,new com.jiejie.fahuo.app.service.AdminWarehouseService.WarehouseCommand("A","仓A",null,1,true,0));
        var b=svc.saveWarehouse(m,null,actor,new com.jiejie.fahuo.app.service.AdminWarehouseService.WarehouseCommand("B","仓B",null,1,true,1));
        assertEquals(1L,svc.warehouses(m).stream().filter(w->w.isDefault()).count());
        assertEquals(b.id(),svc.warehouses(m).get(0).id());
        var inbound=new com.jiejie.fahuo.app.service.AdminWarehouseService.OperationCommand("wh-inbound-test-001","INBOUND",a.id(),null,sku,10L,"入库");
        var first=svc.submit(m,actor,inbound);
        assertEquals(first.id(),svc.submit(m,actor,inbound).id());
        assertEquals(0L,svc.stocks(m,null,null,false,1,20).total());
        assertThrows(BusinessException.class,()->svc.review(m,first.id(),actor,true,"自审"));
        assertEquals("APPROVED",svc.review(m,first.id(),reviewer,true,"通过").status());
        svc.review(m,first.id(),reviewer,true,"通过");
        var inboundStock=svc.stocks(m,a.id(),sku,false,1,20).items().get(0);
        assertEquals(10L,inboundStock.onHand());
        assertEquals("黑色",inboundStock.colorName());
        assertEquals("M",inboundStock.sizeName());
        jdbc.update("UPDATE inventory SET reserved_qty=4 WHERE merchant_id=? AND warehouse_id=? AND sku_id=?",m,a.id(),sku);
        var outbound=svc.submit(m,actor,new com.jiejie.fahuo.app.service.AdminWarehouseService.OperationCommand("wh-outbound-test-01","OUTBOUND",a.id(),null,sku,7L,"非销售出库"));
        assertThrows(BusinessException.class,()->svc.review(m,outbound.id(),reviewer,true,"通过"));
        assertEquals("REJECTED",svc.review(m,outbound.id(),reviewer,false,"库存不足").status());
        var transfer=svc.submit(m,actor,new com.jiejie.fahuo.app.service.AdminWarehouseService.OperationCommand("wh-transfer-test-01","TRANSFER",a.id(),b.id(),sku,5L,"调拨"));
        svc.review(m,transfer.id(),reviewer,true,"通过");
        assertEquals(5L,svc.stocks(m,a.id(),sku,false,1,20).items().get(0).onHand());
        assertEquals(4L,svc.stocks(m,a.id(),sku,false,1,20).items().get(0).reserved());
        assertEquals(5L,svc.stocks(m,b.id(),sku,false,1,20).items().get(0).onHand());
        svc.warning(m,a.id(),sku,actor,1L);
        assertEquals(1L,svc.stocks(m,null,null,true,1,20).total());
        var count=svc.submit(m,actor,new com.jiejie.fahuo.app.service.AdminWarehouseService.OperationCommand("wh-count-test-0001","STOCKTAKE",a.id(),null,sku,4L,"盘点"));
        jdbc.update("UPDATE inventory SET on_hand_qty=6 WHERE merchant_id=? AND warehouse_id=? AND sku_id=?",m,a.id(),sku);
        assertThrows(BusinessException.class,()->svc.review(m,count.id(),reviewer,true,"通过"));
        assertThrows(BusinessException.class,()->svc.saveWarehouse(m,a.id(),actor,new com.jiejie.fahuo.app.service.AdminWarehouseService.WarehouseCommand("A","仓A",null,0,false,0)));
        assertEquals(3L,svc.flows(m,null,sku,1,20).total());
        svc.review(m,count.id(),reviewer,false,"重新盘点");
        var fresh=svc.submit(m,actor,new com.jiejie.fahuo.app.service.AdminWarehouseService.OperationCommand("wh-count-test-0002","STOCKTAKE",a.id(),null,sku,4L,"重新盘点"));
        assertEquals("APPROVED",svc.review(m,fresh.id(),reviewer,true,"通过").status());
        assertEquals(4L,svc.stocks(m,a.id(),sku,false,1,20).items().get(0).onHand());
        assertEquals(4L,svc.flows(m,null,sku,1,20).total());
        var fence=svc.submit(m,actor,new com.jiejie.fahuo.app.service.AdminWarehouseService.OperationCommand("wh-count-test-0003","STOCKTAKE",a.id(),null,sku,4L,"盘点"));
        var plus=svc.submit(m,actor,new com.jiejie.fahuo.app.service.AdminWarehouseService.OperationCommand("wh-inbound-test-002","INBOUND",a.id(),null,sku,1L,"入库"));
        svc.review(m,plus.id(),reviewer,true,"通过");
        var minus=svc.submit(m,actor,new com.jiejie.fahuo.app.service.AdminWarehouseService.OperationCommand("wh-outbound-test-02","OUTBOUND",a.id(),null,sku,1L,"出库"));
        svc.review(m,minus.id(),reviewer,true,"通过");
        // Even a net-zero movement with identical timestamps must invalidate stocktake.
        jdbc.update("UPDATE inventory SET updated_at=? WHERE merchant_id=? AND warehouse_id=? AND sku_id=?",fence.expectedUpdatedAt(),m,a.id(),sku);
        assertThrows(BusinessException.class,()->svc.review(m,fence.id(),reviewer,true,"过期盘点"));
        var empty=svc.saveWarehouse(m,null,actor,new com.jiejie.fahuo.app.service.AdminWarehouseService.WarehouseCommand("C","空仓",null,1,false,2));
        var pending=svc.submit(m,actor,new com.jiejie.fahuo.app.service.AdminWarehouseService.OperationCommand("wh-inbound-test-003","INBOUND",empty.id(),null,sku,1L,"待入库"));
        assertThrows(BusinessException.class,()->svc.saveWarehouse(m,empty.id(),actor,new com.jiejie.fahuo.app.service.AdminWarehouseService.WarehouseCommand("C","空仓",null,0,false,2)));
        svc.review(m,pending.id(),reviewer,false,"取消入库");
        assertEquals(0,svc.saveWarehouse(m,empty.id(),actor,new com.jiejie.fahuo.app.service.AdminWarehouseService.WarehouseCommand("C","空仓",null,0,false,2)).status());
        assertEquals(0L,svc.stocks(m+1,null,null,false,1,20).total());
        assertThrows(BusinessException.class,()->svc.review(m+1,transfer.id(),reviewer,true,"越权"));
        var adminWarehouse=svc.saveWarehouse(m,null,actor,new com.jiejie.fahuo.app.service.AdminWarehouseService.WarehouseCommand("D","管理员审批仓",null,1,false,3));
        var adminOnly=svc.submit(m,actor,new com.jiejie.fahuo.app.service.AdminWarehouseService.OperationCommand("wh-admin-single-0001","INBOUND",adminWarehouse.id(),null,sku,2L,"超级管理员单人审批验收"));
        assertEquals("APPROVED",svc.review(m,adminOnly.id(),actor,true,"超级管理员审批",true).status());
        assertEquals(2L,svc.stocks(m,adminWarehouse.id(),sku,false,1,20).items().get(0).onHand());
    }

    @Test
    void purchaseReceiptAndReturnAreApprovedExactlyOnce(){
        JdbcTemplate jdbc=freshDatabase();
        Flyway.configure().dataSource(jdbc.getDataSource()).locations("classpath:db/migration").load().migrate();
        jdbc.update("INSERT INTO sys_merchant(merchant_code,merchant_name) VALUES('purchase-test','采购测试')");
        long m=jdbc.queryForObject("SELECT id FROM sys_merchant WHERE merchant_code='purchase-test'",Long.class);
        for(String name:java.util.List.of("purchase-submit","purchase-review"))jdbc.update("""
            INSERT INTO sys_staff(merchant_id,username,password_hash,display_name,status,failed_login_count,password_changed_at)
            VALUES(?,?,'test-only-hash',?,1,0,NOW(3))
            """,m,name,name);
        long actor=jdbc.queryForObject("SELECT id FROM sys_staff WHERE merchant_id=? AND username='purchase-submit'",Long.class,m);
        long reviewer=jdbc.queryForObject("SELECT id FROM sys_staff WHERE merchant_id=? AND username='purchase-review'",Long.class,m);
        jdbc.update("INSERT INTO product(merchant_id,style_code,product_name,status,deleted,base_price) VALUES(?,'P-STYLE','采购商品',1,0,50.00)",m);
        long product=jdbc.queryForObject("SELECT id FROM product WHERE merchant_id=? AND style_code='P-STYLE'",Long.class,m);
        jdbc.update("INSERT INTO product_sku(merchant_id,product_id,sku_code,status) VALUES(?,?,'P-SKU',1)",m,product);
        long sku=jdbc.queryForObject("SELECT id FROM product_sku WHERE merchant_id=? AND sku_code='P-SKU'",Long.class,m);
        var tm=new DataSourceTransactionManager(jdbc.getDataSource());
        var logs=new com.jiejie.fahuo.system.service.OperationLogService(jdbc);
        var wh=new com.jiejie.fahuo.app.service.AdminWarehouseService(jdbc,tm,logs);
        var purchase=new com.jiejie.fahuo.app.service.AdminPurchaseService(jdbc,tm,wh,logs);
        var warehouse=wh.saveWarehouse(m,null,actor,new com.jiejie.fahuo.app.service.AdminWarehouseService.WarehouseCommand("PO","采购仓",null,1,true,0));
        var supplier=purchase.saveSupplier(m,null,actor,new com.jiejie.fahuo.app.service.AdminPurchaseService.SupplierCommand("SUP","测试供货商","联系人","13800138000",null,null,1));
        assertEquals("****8000",supplier.maskedPhone());
        assertEquals("13800138000",purchase.contact(m,supplier.id(),actor).phone());
        var command=new com.jiejie.fahuo.app.service.AdminPurchaseService.Create("purchase-key-0001",supplier.id(),warehouse.id(),null,java.util.List.of(new com.jiejie.fahuo.app.service.AdminPurchaseService.Line(sku,10L,new BigDecimal("20.00"))));
        var order=purchase.create(m,actor,command);
        assertEquals(order.id(),purchase.create(m,actor,command).id());
        assertEquals(new BigDecimal("200.00"),order.orderedAmount());
        assertThrows(BusinessException.class,()->purchase.reviewOrder(m,order.id(),actor,true,"自审"));
        assertThrows(BusinessException.class,()->wh.saveWarehouse(m,warehouse.id(),actor,new com.jiejie.fahuo.app.service.AdminWarehouseService.WarehouseCommand("PO","采购仓",null,0,false,0)));
        purchase.reviewOrder(m,order.id(),reviewer,true,"确认采购");
        var item=purchase.detail(m,order.id()).items().get(0);
        var receipt=purchase.submitMove(m,order.id(),actor,new com.jiejie.fahuo.app.service.AdminPurchaseService.MoveCommand("receipt-key-00001",item.id(),"RECEIVE",6L,"验收6件"));
        var over=purchase.submitMove(m,order.id(),actor,new com.jiejie.fahuo.app.service.AdminPurchaseService.MoveCommand("receipt-key-00002",item.id(),"RECEIVE",5L,"另批到货"));
        assertEquals(0L,wh.stocks(m,null,null,false,1,20).total());
        assertThrows(BusinessException.class,()->purchase.reviewMove(m,order.id(),receipt.id(),actor,true,"自审"));
        purchase.reviewMove(m,order.id(),receipt.id(),reviewer,true,"验收通过");
        purchase.reviewMove(m,order.id(),receipt.id(),reviewer,true,"验收通过");
        assertEquals(6L,wh.stocks(m,warehouse.id(),sku,false,1,20).items().get(0).onHand());
        assertEquals(new BigDecimal("120.00000000"),jdbc.queryForObject("SELECT cost_value FROM inventory WHERE merchant_id=? AND warehouse_id=? AND sku_id=?",BigDecimal.class,m,warehouse.id(),sku));
        assertThrows(BusinessException.class,()->purchase.reviewMove(m,order.id(),over.id(),reviewer,true,"超量"));
        assertThrows(BusinessException.class,()->purchase.close(m,order.id(),reviewer,"仍有待复核单"));
        purchase.reviewMove(m,order.id(),over.id(),reviewer,false,"超量");
        jdbc.update("UPDATE inventory SET reserved_qty=5 WHERE merchant_id=? AND warehouse_id=? AND sku_id=?",m,warehouse.id(),sku);
        var returned=purchase.submitMove(m,order.id(),actor,new com.jiejie.fahuo.app.service.AdminPurchaseService.MoveCommand("return-key-000001",item.id(),"RETURN",2L,"退货"));
        assertThrows(BusinessException.class,()->purchase.reviewMove(m,order.id(),returned.id(),reviewer,true,"预占保护"));
        assertEquals(6L,wh.stocks(m,warehouse.id(),sku,false,1,20).items().get(0).onHand());
        jdbc.update("UPDATE inventory SET reserved_qty=3 WHERE merchant_id=? AND warehouse_id=? AND sku_id=?",m,warehouse.id(),sku);
        purchase.reviewMove(m,order.id(),returned.id(),reviewer,true,"核实退货");
        assertEquals(4L,wh.stocks(m,warehouse.id(),sku,false,1,20).items().get(0).onHand());
        assertEquals(new BigDecimal("80.00000000"),jdbc.queryForObject("SELECT cost_value FROM inventory WHERE merchant_id=? AND warehouse_id=? AND sku_id=?",BigDecimal.class,m,warehouse.id(),sku));
        var closed=purchase.close(m,order.id(),reviewer,"不再收余量");
        assertEquals(new BigDecimal("120.00"),closed.receivedAmount());
        assertEquals(new BigDecimal("40.00"),closed.returnedAmount());
        assertEquals(new BigDecimal("80.00"),closed.netReceivedAmount());
        assertEquals(2L,wh.flows(m,null,sku,1,20).total());
        assertEquals(1L,purchase.history(m,supplier.id(),sku,1,20).total());
        assertEquals(1L,purchase.list(m,"CLOSED",supplier.id(),warehouse.id(),order.purchaseNo(),1,20).total());
        assertEquals(0L,purchase.list(m,null,null,null,"MISSING",1,20).total());
        assertEquals(3L,purchase.movements(m,order.id(),1,2).total());
        assertEquals(2,purchase.movements(m,order.id(),1,2).items().size());
        assertEquals(1,purchase.movements(m,order.id(),2,2).items().size());
        var finance=new com.jiejie.fahuo.app.service.AdminFinanceCenterService(jdbc,tm,logs);
        var today=java.time.LocalDate.now(java.time.ZoneId.of("Asia/Shanghai"));
        var voucher=new com.jiejie.fahuo.app.service.AdminFinanceCenterService.Command("SUPPLIER_PAYMENT",order.id(),"bank-proof-0001",new BigDecimal("80.00"),today,"已核实外部付款");
        var payment=finance.submit(m,actor,voucher);
        assertEquals(payment.id(),finance.submit(m,actor,voucher).id());
        assertThrows(BusinessException.class,()->finance.review(m,payment.id(),actor,true,"自审"));
        assertEquals(new BigDecimal("80.00"),finance.settlements(m,null,1,20).items().get(0).due());
        finance.review(m,payment.id(),reviewer,true,"外部凭证核实");
        finance.review(m,payment.id(),reviewer,true,"外部凭证核实");
        assertEquals(0,finance.settlements(m,null,1,20).items().get(0).due().signum());
        assertThrows(BusinessException.class,()->finance.submit(m,actor,new com.jiejie.fahuo.app.service.AdminFinanceCenterService.Command("SUPPLIER_PAYMENT",order.id(),"bank-proof-0002",new BigDecimal("1.00"),today,"超付")));
        var lateReturnCommand=new com.jiejie.fahuo.app.service.AdminPurchaseService.MoveCommand("return-key-000002",item.id(),"RETURN",1L,"关闭后退货");
        var lateReturn=purchase.submitMove(m,order.id(),actor,lateReturnCommand);
        assertEquals(lateReturn.id(),purchase.submitMove(m,order.id(),actor,lateReturnCommand).id());
        assertEquals(lateReturn.id(),purchase.movements(m,order.id(),1,1).items().get(0).id());
        assertThrows(BusinessException.class,()->purchase.reviewMove(m+1,order.id(),lateReturn.id(),reviewer,true,"越权"));
        purchase.reviewMove(m,order.id(),lateReturn.id(),reviewer,true,"验收退货");
        assertEquals(new BigDecimal("60.00"),purchase.detail(m,order.id()).order().netReceivedAmount());
        assertEquals(new BigDecimal("20.00"),finance.settlements(m,null,1,20).items().get(0).recoverable());
        var credit=finance.submit(m,actor,new com.jiejie.fahuo.app.service.AdminFinanceCenterService.Command("SUPPLIER_REFUND",order.id(),"bank-credit-0001",new BigDecimal("20.00"),today,"已核实供应商退款"));
        finance.review(m,credit.id(),reviewer,true,"确认到账");
        var expense=finance.submit(m,actor,new com.jiejie.fahuo.app.service.AdminFinanceCenterService.Command("EXPENSE",null,"expense-proof-0001",new BigDecimal("5.00"),today,"外部费用"));
        finance.review(m,expense.id(),reviewer,true,"确认费用");
        var overview=finance.overview(m);
        assertEquals(new BigDecimal("80.00"),overview.supplierPayments());
        assertEquals(new BigDecimal("20.00"),overview.supplierRefunds());
        assertEquals(new BigDecimal("-65.00"),overview.recordedNetCashFlow());
        assertEquals(0,overview.recoverable().signum());
        assertEquals(0L,finance.records(m+1,null,1,20).total());
        assertThrows(BusinessException.class,()->finance.review(m+1,expense.id(),reviewer,true,"越权"));
        assertEquals(3L,wh.stocks(m,warehouse.id(),sku,false,1,20).items().get(0).onHand());
        assertEquals(3L,wh.stocks(m,warehouse.id(),sku,false,1,20).items().get(0).reserved());
        assertEquals(3L,wh.flows(m,null,sku,1,20).total());
        assertEquals(new BigDecimal("60.00000000"),jdbc.queryForObject("SELECT cost_value FROM inventory WHERE merchant_id=? AND warehouse_id=? AND sku_id=?",BigDecimal.class,m,warehouse.id(),sku));
        assertThrows(BusinessException.class,()->purchase.detail(m+1,order.id()));
        assertThrows(BusinessException.class,()->purchase.submitMove(m,order.id(),actor,new com.jiejie.fahuo.app.service.AdminPurchaseService.MoveCommand("receipt-key-00003",item.id(),"RECEIVE",1L,"关闭后收货")));
    }

    @Test
    void staffSessionVersionAndSystemSettingsAreIsolated(){
        JdbcTemplate jdbc=freshDatabase();
        Flyway.configure().dataSource(jdbc.getDataSource()).locations("classpath:db/migration").load().migrate();
        var encoder=new BCryptPasswordEncoder();
        var tm=new DataSourceTransactionManager(jdbc.getDataSource());
        var tx=new TransactionTemplate(tm);
        tx.executeWithoutResult(s->new AuthBootstrapRunner(jdbc,encoder,"system-test","系统测试","root-admin","Test-Only-Password-123","管理员").run(new DefaultApplicationArguments(new String[0])));
        var jwt=new JwtTokenService(Base64.getEncoder().encodeToString(new byte[32]),"system-test",15,7);
        var auth=new com.jiejie.fahuo.auth.service.AuthService(jdbc,encoder,jwt);
        var filter=new com.jiejie.fahuo.auth.security.JwtAuthenticationFilter(jwt,jdbc);
        var root=auth.login(new com.jiejie.fahuo.auth.dto.LoginRequest("system-test","root-admin","Test-Only-Password-123"),null,null);
        var principal=jwt.parseAccessToken(root.accessToken());
        assertEquals("system-test",root.user().merchantCode());
        assertEquals("system-test",auth.profile(principal).merchantCode());
        long m=principal.merchantId(),actor=principal.staffId();
        var brandingService=new com.jiejie.fahuo.app.service.AdminSystemService(jdbc,tm,new com.jiejie.fahuo.system.service.OperationLogService(jdbc),encoder,new org.springframework.mock.env.MockEnvironment(),org.mockito.Mockito.mock(org.springframework.data.redis.core.StringRedisTemplate.class),(mid,usage,file)->new com.jiejie.fahuo.app.storage.ImageStorageService.StoredImage("/uploads/logo-test.png","image/png",3));
        assertEquals("发货管理系统",brandingService.branding(m).systemName());
        var savedBranding=brandingService.setBranding(m,actor,"测试系统",new org.springframework.mock.web.MockMultipartFile("logo","logo.png","image/png",new byte[]{1,2,3}),false);
        assertEquals("测试系统",savedBranding.systemName());
        assertEquals("/uploads/logo-test.png",savedBranding.logoUrl());
        assertEquals("测试系统",brandingService.brandingByCode("system-test").systemName());
        assertNull(brandingService.setBranding(m,actor,"测试系统",null,true).logoUrl());
        assertTrue(filter.isCurrentStaff(principal));
        var employees=new com.jiejie.fahuo.system.service.StaffManagementService(jdbc,encoder);
        var roles=new com.jiejie.fahuo.system.service.RoleManagementService(jdbc);
        long role=tx.execute(s->roles.create(m,"TEST_ROLE","测试角色"));
        long staff=tx.execute(s->employees.createStaff(m,new com.jiejie.fahuo.system.dto.StaffCreateRequest("staff-test","Test-Only-Password-456","测试员工",null,java.util.List.of(role))));
        var login=auth.login(new com.jiejie.fahuo.auth.dto.LoginRequest("system-test","staff-test","Test-Only-Password-456"),null,null);
        var p=jwt.parseAccessToken(login.accessToken());
        assertTrue(filter.isCurrentStaff(p));
        tx.executeWithoutResult(s->roles.assignPermissions(m,role,java.util.List.of()));
        assertFalse(filter.isCurrentStaff(p));
        assertThrows(BusinessException.class,()->tx.execute(s->auth.refresh(login.refreshToken(),null,null)));
        var login2=auth.login(new com.jiejie.fahuo.auth.dto.LoginRequest("system-test","staff-test","Test-Only-Password-456"),null,null);
        tx.executeWithoutResult(s->employees.changeStatus(m,staff,actor,0));
        assertFalse(filter.isCurrentStaff(jwt.parseAccessToken(login2.accessToken())));
        assertThrows(BusinessException.class,()->tx.execute(s->auth.refresh(login2.refreshToken(),null,null)));
        assertThrows(BusinessException.class,()->tx.executeWithoutResult(s->employees.changeStatus(m,actor,staff,0)));
        var service=new com.jiejie.fahuo.app.service.AdminSystemService(jdbc,tm,new com.jiejie.fahuo.system.service.OperationLogService(jdbc),encoder,new org.springframework.mock.env.MockEnvironment(),null,null);
        assertFalse(service.shipping(m).enabled());
        service.setShipping(m,actor,new com.jiejie.fahuo.app.service.AdminSystemService.ShippingCommand(new BigDecimal("8.50"),true));
        assertEquals(new BigDecimal("8.50"),service.shipping(m).fee());
        assertFalse(service.shipping(m+1).enabled());
        assertTrue(service.health().mysql());
        assertTrue(service.loginLogs(m,null,true,1,20).total()>=3);
        assertEquals(0L,service.sessions(m+1,null,1,20).total());
        assertThrows(BusinessException.class,()->service.revoke(principal,staff+99999));
        assertTrue(service.notices(principal).isEmpty());
        assertThrows(BusinessException.class,()->service.read(principal,"ORDER:9999"));
        service.changePassword(principal,new com.jiejie.fahuo.app.service.AdminSystemService.PasswordCommand("Test-Only-Password-123","Test-Only-Password-789"));
        assertFalse(filter.isCurrentStaff(principal));
        assertThrows(BusinessException.class,()->tx.execute(s->auth.refresh(root.refreshToken(),null,null)));
        assertTrue(filter.isCurrentStaff(jwt.parseAccessToken(auth.login(new com.jiejie.fahuo.auth.dto.LoginRequest("system-test","root-admin","Test-Only-Password-789"),null,null).accessToken())));
    }

    @Test
    void publicCatalogPaginatesOnlyPublishedMerchantProductsAndMatchesEnabledSkus(){
        JdbcTemplate jdbc=freshDatabase();
        Flyway.configure().dataSource(jdbc.getDataSource()).locations("classpath:db/migration").load().migrate();
        jdbc.update("INSERT INTO sys_merchant(merchant_code,merchant_name) VALUES('catalog-test','目录测试'),('catalog-other','其他商家')");
        long m=jdbc.queryForObject("SELECT id FROM sys_merchant WHERE merchant_code='catalog-test'",Long.class);
        long other=jdbc.queryForObject("SELECT id FROM sys_merchant WHERE merchant_code='catalog-other'",Long.class);
        jdbc.update("INSERT INTO product(merchant_id,style_code,product_name,status,deleted,sort_order) VALUES(?, 'A','A',1,0,10),(?, 'B','保温杯 316不锈钢',1,0,10),(?, 'C','C',1,0,5),(?, 'HIDDEN','隐藏',0,0,20),(?, 'DELETED','删除',1,1,30),(?, 'OTHER','其他商家',1,0,99)",m,m,m,m,m,other);
        long a=jdbc.queryForObject("SELECT id FROM product WHERE merchant_id=? AND style_code='A'",Long.class,m);
        long b=jdbc.queryForObject("SELECT id FROM product WHERE merchant_id=? AND style_code='B'",Long.class,m);
        long c=jdbc.queryForObject("SELECT id FROM product WHERE merchant_id=? AND style_code='C'",Long.class,m);
        jdbc.update("INSERT INTO product_sku(merchant_id,product_id,sku_code,status,sort_order,color_name,size_name) VALUES(?,?,'A-DISABLED',0,0,'黑','S'),(?,?,'A-SECOND',1,2,'白','L'),(?,?,'A-FIRST',1,1,'绿','M')",m,a,m,a,m,a);
        var catalog=new com.jiejie.fahuo.product.ProductCatalogService(jdbc,"catalog-test");
        var first=catalog.catalog(null,null,2);
        assertEquals(java.util.List.of(b,a),first.items().stream().map(x->x.id()).toList());
        assertTrue(first.hasMore());
        assertNull(first.items().get(0).representativeSku());
        assertEquals(2L,first.items().get(1).skuCount());
        assertEquals("A-FIRST",first.items().get(1).representativeSku().skuCode());
        var next=catalog.catalog(first.nextSort(),first.nextId(),2);
        assertEquals(java.util.List.of(c),next.items().stream().map(x->x.id()).toList());
        assertFalse(next.hasMore());
        assertNull(next.nextId());
        assertEquals("STYLE_CODE",catalog.search(" A ").get(0).matchedBy());
        assertEquals("A-SECOND",catalog.search("A-SECOND").get(0).matchedSku().skuCode());
        assertTrue(catalog.search("A-DISABLED").isEmpty());
        assertTrue(catalog.search("HIDDEN").isEmpty());
        assertTrue(catalog.search("OTHER").isEmpty());
        assertEquals("保温杯 316不锈钢",catalog.search("保温杯").get(0).productName());
        assertEquals("PRODUCT_NAME",catalog.search("保温").get(0).matchedBy());
        assertEquals("A-SECOND",catalog.search("SECOND").get(0).matchedSku().skuCode());
        assertTrue(catalog.search("%").isEmpty());
        assertThrows(BusinessException.class,()->catalog.catalog(null,1L,12));
        assertThrows(BusinessException.class,()->catalog.catalog(null,null,21));
    }

    @Test
    void productShareTrackingIsIdempotentAndAnalyticsAreMerchantScoped() {
        JdbcTemplate jdbc = freshDatabase();
        Flyway.configure().dataSource(jdbc.getDataSource())
                .locations("classpath:db/migration").load().migrate();
        jdbc.update("INSERT INTO sys_merchant(merchant_code,merchant_name) VALUES('share-test','分享测试商家'),('share-other','其他商家')");
        long merchantId = jdbc.queryForObject("SELECT id FROM sys_merchant WHERE merchant_code='share-test'",Long.class);
        jdbc.update("""
            INSERT INTO product(merchant_id,style_code,product_name,status,deleted)
            VALUES(?, 'SHARE-STYLE', '分享测试商品', 1, 0)
            """,merchantId);
        long productId = jdbc.queryForObject("SELECT id FROM product WHERE merchant_id=? AND style_code='SHARE-STYLE'",Long.class,merchantId);
        jdbc.update("""
            INSERT INTO product_sku(merchant_id,product_id,sku_code,color_name,size_name,status)
            VALUES(?, ?, 'SHARE-SKU', '黑色', 'M', 1)
            """,merchantId,productId);
        long skuId = jdbc.queryForObject("SELECT id FROM product_sku WHERE merchant_id=? AND product_id=?",Long.class,merchantId,productId);
        jdbc.update("""
            INSERT INTO livestream_price_activity(merchant_id,activity_code,activity_name,starts_at,ends_at,status)
            VALUES(?, 'SHARE-LIVE', '分享直播活动', '2020-01-01 00:00:00.000', '2030-01-01 00:00:00.000', 1)
            """,merchantId);
        long activityId = jdbc.queryForObject("SELECT id FROM livestream_price_activity WHERE merchant_id=? AND activity_code='SHARE-LIVE'",Long.class,merchantId);
        jdbc.update("""
            INSERT INTO livestream_price_activity_item(merchant_id,activity_id,product_id,sku_id,activity_price)
            VALUES(?, ?, ?, ?, 39.00)
            """,merchantId,activityId,productId,skuId);

        var service = new com.jiejie.fahuo.app.service.ProductShareTrackingService(jdbc,"share-test");
        var share = new com.jiejie.fahuo.app.service.ProductShareTrackingService.EventCommand(
                "event_share_1234567890123456","share_1234567890123456","SHARE_INITIATED",
                "LIVESTREAM","LIVE_ROOM",productId,skuId,activityId);
        assertTrue(service.record(share).inserted());
        assertFalse(service.record(share).inserted());
        var open = new com.jiejie.fahuo.app.service.ProductShareTrackingService.EventCommand(
                "event_open_1234567890123456","share_1234567890123456","PRODUCT_OPEN",
                "LIVESTREAM","LIVE_ROOM",productId,skuId,activityId);
        assertTrue(service.record(open).inserted());

        var report = service.analytics(merchantId,java.time.LocalDate.now().minusDays(1),java.time.LocalDate.now().plusDays(1));
        assertEquals(1,report.shareCount());
        assertEquals(1,report.openCount());
        assertEquals(1,report.rows().size());
        assertEquals(1,report.rows().get(0).openedShareCount());
        assertEquals("LIVESTREAM",report.rows().get(0).shareSource());
        assertEquals("LIVE_ROOM",report.rows().get(0).shareChannel());
        assertEquals(2,jdbc.queryForObject("SELECT COUNT(*) FROM product_share_event WHERE merchant_id=?",Integer.class,merchantId));

        jdbc.update("INSERT INTO product(merchant_id,style_code,product_name,status,deleted) VALUES(?, 'OTHER-STYLE','其他商品',1,0)",merchantId);
        long otherProductId = jdbc.queryForObject("SELECT id FROM product WHERE merchant_id=? AND style_code='OTHER-STYLE'",Long.class,merchantId);
        jdbc.update("INSERT INTO product_sku(merchant_id,product_id,sku_code,status) VALUES(?, ?, 'OTHER-SKU',1)",merchantId,otherProductId);
        long otherSkuId = jdbc.queryForObject("SELECT id FROM product_sku WHERE merchant_id=? AND product_id=?",Long.class,merchantId,otherProductId);
        var mismatchedSku = new com.jiejie.fahuo.app.service.ProductShareTrackingService.EventCommand(
                "event_bad_1234567890123456","share_bad_1234567890123456","PRODUCT_OPEN",
                "PRODUCT_DETAIL","FRIEND",productId,otherSkuId,null);
        assertThrows(BusinessException.class,()->service.record(mismatchedSku));
        assertEquals(0,service.analytics(999999L,java.time.LocalDate.now().minusDays(1),java.time.LocalDate.now().plusDays(1)).shareCount());
    }

    @Test
    void v45PackageWaybillSchemaIsTenantScopedAndSupportsOneActiveWaybillPerPackage() {
        JdbcTemplate jdbc=freshDatabase();
        Flyway.configure().dataSource(jdbc.getDataSource())
                .locations("classpath:db/migration").load().migrate();

        assertEquals(1,jdbc.queryForObject("""
                SELECT COUNT(*) FROM information_schema.tables
                WHERE table_schema=DATABASE() AND table_name='logistics_package_label_order'
                """,Integer.class));
        assertEquals(1,jdbc.queryForObject("""
                SELECT COUNT(*) FROM information_schema.tables
                WHERE table_schema=DATABASE() AND table_name='logistics_package_waybill'
                """,Integer.class));
        assertEquals(1,jdbc.queryForObject("""
                SELECT COUNT(*) FROM information_schema.tables
                WHERE table_schema=DATABASE() AND table_name='logistics_package_provider_job'
                """,Integer.class));
        assertEquals(1,jdbc.queryForObject("""
                SELECT COUNT(*) FROM information_schema.columns
                WHERE table_schema=DATABASE() AND table_name='logistics_package_waybill'
                  AND column_name='track_json' AND data_type='json'
                """,Integer.class));
        assertEquals(1,jdbc.queryForObject("""
                SELECT COUNT(DISTINCT index_name) FROM information_schema.statistics
                WHERE table_schema=DATABASE() AND table_name='logistics_package_waybill'
                  AND index_name='uk_package_waybill_active' AND non_unique=0
                """,Integer.class));
        assertEquals(3,jdbc.queryForObject("""
                SELECT COUNT(DISTINCT seq_in_index) FROM information_schema.statistics
                WHERE table_schema=DATABASE() AND table_name='logistics_package_waybill'
                  AND index_name='uk_package_waybill_active' AND non_unique=0
                """,Integer.class));
        assertEquals(4,jdbc.queryForObject("""
                SELECT COUNT(DISTINCT seq_in_index) FROM information_schema.statistics
                WHERE table_schema=DATABASE() AND table_name='logistics_package_label_order'
                  AND index_name='uk_package_label_request' AND non_unique=0
                """,Integer.class));
        assertEquals(1,jdbc.queryForObject("""
                SELECT COUNT(*) FROM information_schema.table_constraints
                WHERE table_schema=DATABASE() AND table_name='logistics_package_provider_job'
                  AND constraint_name='fk_package_provider_job_waybill'
                  AND constraint_type='FOREIGN KEY'
                """,Integer.class));
        assertEquals(2,jdbc.queryForObject("""
                SELECT COUNT(*) FROM information_schema.key_column_usage
                WHERE table_schema=DATABASE() AND table_name='logistics_package_provider_job'
                  AND constraint_name='fk_package_provider_job_waybill'
                  AND referenced_table_name='logistics_package_waybill'
                """,Integer.class));
    }

    @Test
    void v42PackageWaybillTrackingUniqueIsActiveOnlyAndJobHasLeaseColumns() {
        JdbcTemplate jdbc=freshDatabase();
        Flyway.configure().dataSource(jdbc.getDataSource())
                .locations("classpath:db/migration").load().migrate();

        // Tracking uniqueness is scoped to ACTIVE rows via active_slot, so a
        // carrier re-issuing the same number after cancel is not blocked by VOID.
        assertEquals(4,jdbc.queryForObject("""
                SELECT COUNT(DISTINCT seq_in_index) FROM information_schema.statistics
                WHERE table_schema=DATABASE() AND table_name='logistics_package_waybill'
                  AND index_name='uk_package_waybill_tracking' AND non_unique=0
                """,Integer.class));
        assertEquals(1,jdbc.queryForObject("""
                SELECT COUNT(*) FROM information_schema.statistics
                WHERE table_schema=DATABASE() AND table_name='logistics_package_waybill'
                  AND index_name='uk_package_waybill_tracking' AND column_name='active_slot'
                """,Integer.class));
        assertEquals(2,jdbc.queryForObject("""
                SELECT COUNT(*) FROM information_schema.columns
                WHERE table_schema=DATABASE() AND table_name='logistics_package_provider_job'
                  AND column_name IN ('lease_token','claimed_at')
                """,Integer.class));
    }

}
