package com.jiejie.fahuo.app.integration;

import com.jiejie.fahuo.app.service.ShareOrderService;
import com.jiejie.fahuo.auth.model.ConsumerPrincipal;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * V4-C v2 (Issue #97): isolated MySQL 8.4 proof for the consumer share
 * list SQL that v1 only mock-captured -- 55-row cursor paging past the
 * legacy latest-50 cap, formal-order category from the scoped JOIN,
 * merchant/customer isolation, and the old-client no-arg default.
 * Testcontainers only; no business database is touched.
 */
@Testcontainers
class ShareOrderMineListMysqlTest {
    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.4")
            .withDatabaseName("fahuo_test").withUsername("test").withPassword("test")
            .withEnv("MYSQL_ROOT_HOST", "%");

    private record Fixture(JdbcTemplate jdbc, ShareOrderService share,
                           ConsumerPrincipal main, ConsumerPrincipal otherCustomer,
                           ConsumerPrincipal otherMerchant, List<Long> mainIds) {}

    private long insertMerchant(JdbcTemplate jdbc, String code) {
        jdbc.update("INSERT INTO sys_merchant(merchant_code,merchant_name) VALUES(?,?)", code, code);
        return jdbc.queryForObject("SELECT id FROM sys_merchant WHERE merchant_code=?", Long.class, code);
    }

    private long insertCustomer(JdbcTemplate jdbc, long merchantId, String no, String openid) {
        jdbc.update("INSERT INTO customer(merchant_id,customer_no,wx_openid,display_name,status) VALUES(?,?,?, ?,1)",
                merchantId, no, openid, openid);
        return jdbc.queryForObject("SELECT id FROM customer WHERE merchant_id=? AND wx_openid=?",
                Long.class, merchantId, openid);
    }

    private long[] insertProductLinkWarehouse(JdbcTemplate jdbc, long merchantId, String tag) {
        jdbc.update("""
                INSERT INTO product(merchant_id,style_code,product_name,cover_image_url,status,deleted,base_price,visibility)
                VALUES(?,?,?,'https://img.example/cover.png',1,0,0.00,'SHARE_ONLY')
                """, merchantId, tag + "-STYLE", tag + "商品");
        long productId = jdbc.queryForObject("SELECT id FROM product WHERE merchant_id=? AND style_code=?",
                Long.class, merchantId, tag + "-STYLE");
        jdbc.update("INSERT INTO share_link(merchant_id,product_id,share_code,status) VALUES(?,?,?,'ENABLED')",
                merchantId, productId, tag + "CODE1234");
        long linkId = jdbc.queryForObject("SELECT id FROM share_link WHERE share_code=?",
                Long.class, tag + "CODE1234");
        jdbc.update("INSERT INTO warehouse(merchant_id,warehouse_code,warehouse_name,status,is_default,sort_order) VALUES(?,?,?,1,1,0)",
                merchantId, tag + "-WH", tag + "仓");
        long warehouseId = jdbc.queryForObject("SELECT id FROM warehouse WHERE merchant_id=? AND warehouse_code=?",
                Long.class, merchantId, tag + "-WH");
        return new long[]{productId, linkId, warehouseId};
    }

    private long insertFormal(JdbcTemplate jdbc, long merchantId, long customerId, long warehouseId,
                              String orderNo, String orderStatus, String paymentStatus, String fulfillment) {
        jdbc.update("""
                INSERT INTO sales_order(merchant_id,order_no,customer_id,address_id,warehouse_id,
                    fulfillment_mode,idempotency_key,order_status,payment_status,fulfillment_status,
                    item_amount,shipping_fee,payable_amount,paid_amount,recipient_name_snapshot,
                    recipient_phone_snapshot,address_snapshot,created_at,payment_deadline_at,paid_at)
                VALUES(?,?,?,0,?,'SINGLE',?,?,?,?,90.00,10.00,100.00,100.00,'张三','13800138000',
                    CAST('{"province":"北京市"}' AS JSON),NOW(3),DATE_ADD(NOW(3),INTERVAL 15 MINUTE),NOW(3))
                """, merchantId, orderNo, customerId, warehouseId, "idem-" + orderNo,
                orderStatus, paymentStatus, fulfillment);
        return jdbc.queryForObject("SELECT id FROM sales_order WHERE merchant_id=? AND order_no=?",
                Long.class, merchantId, orderNo);
    }

    private long insertShare(JdbcTemplate jdbc, long merchantId, long linkId, long customerId,
                             long productId, String key, Long salesOrderId, String salesOrderNo) {
        jdbc.update("""
                INSERT INTO share_order
                    (merchant_id, share_link_id, customer_id, product_id,
                     quantity, amount_input, address_source, address_snapshot, status,
                     idempotency_key, sales_order_id, sales_order_no)
                VALUES (?,?,?,?,1,10.00,'MANUAL',CAST('{"recipientName":"张三"}' AS JSON),?,?,?,?)
                """, merchantId, linkId, customerId, productId,
                salesOrderId == null ? "CANCELLED" : "PAID", key, salesOrderId, salesOrderNo);
        return jdbc.queryForObject("SELECT id FROM share_order WHERE idempotency_key=?", Long.class, key);
    }

    private Fixture fixture() {
        JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(
                MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword()));
        Flyway.configure().dataSource(jdbc.getDataSource())
                .locations("classpath:db/migration").cleanDisabled(false).load().clean();
        Flyway.configure().dataSource(jdbc.getDataSource())
                .locations("classpath:db/migration").load().migrate();

        long merchantId = insertMerchant(jdbc, "mine-main");
        long otherMerchantId = insertMerchant(jdbc, "mine-other");
        long customerId = insertCustomer(jdbc, merchantId, "KH910001", "mine-main-openid");
        long otherCustomerId = insertCustomer(jdbc, merchantId, "KH910002", "mine-other-openid");
        long otherMerchantCustomerId = insertCustomer(jdbc, otherMerchantId, "KH910003", "mine-om-openid");
        long[] main = insertProductLinkWarehouse(jdbc, merchantId, "MINEA");
        long[] other = insertProductLinkWarehouse(jdbc, otherMerchantId, "MINEB");

        // 55 historical share orders for the main customer, oldest first.
        List<Long> mainIds = new ArrayList<>();
        for (int i = 1; i <= 53; i++) {
            mainIds.add(insertShare(jdbc, merchantId, main[1], customerId, main[0],
                    "mine-history-" + i, null, null));
        }
        // Newest two are converted: one shipped, one closed formal order.
        long shippedFormal = insertFormal(jdbc, merchantId, customerId, main[2],
                "MINE-SHIPPED", "SHIPPED", "PAID", "SHIPPED");
        mainIds.add(insertShare(jdbc, merchantId, main[1], customerId, main[0],
                "mine-converted-closed", insertFormal(jdbc, merchantId, customerId, main[2],
                        "MINE-CLOSED", "CLOSED", "PAID", "UNFULFILLED"), "MINE-CLOSED"));
        mainIds.add(insertShare(jdbc, merchantId, main[1], customerId, main[0],
                "mine-converted-shipped", shippedFormal, "MINE-SHIPPED"));
        // Same merchant, another customer; and another merchant entirely.
        for (int i = 1; i <= 3; i++) {
            insertShare(jdbc, merchantId, main[1], otherCustomerId, main[0],
                    "mine-other-customer-" + i, null, null);
            insertShare(jdbc, otherMerchantId, other[1], otherMerchantCustomerId, other[0],
                    "mine-other-merchant-" + i, null, null);
        }
        ShareOrderService share = new ShareOrderService(jdbc,
                new DataSourceTransactionManager(jdbc.getDataSource()), null, null, null);
        return new Fixture(jdbc, share,
                new ConsumerPrincipal(customerId, merchantId, "主客户"),
                new ConsumerPrincipal(otherCustomerId, merchantId, "同商户他客"),
                new ConsumerPrincipal(otherMerchantCustomerId, otherMerchantId, "他商户客户"),
                mainIds);
    }

    @Test
    void cursorPagesThrough55HistoryWithoutDupOrGap() {
        Fixture f = fixture();
        List<Long> seen = new ArrayList<>();
        Long beforeId = null;
        for (int page = 0; page < 10; page++) {
            var rows = f.share().mine(f.main(), beforeId, 21);
            if (rows.isEmpty()) break;
            rows.forEach(r -> seen.add(r.id()));
            beforeId = rows.get(rows.size() - 1).id();
            if (rows.size() < 21) break;
        }
        assertEquals(55, seen.size(), "all 55 history rows reachable");
        assertEquals(55, new HashSet<>(seen).size(), "no duplicates across pages");
        List<Long> expected = new ArrayList<>(f.mainIds());
        java.util.Collections.reverse(expected);
        assertEquals(expected, seen, "newest-first, no gaps, oldest (55th) reachable");
    }

    @Test
    void legacyNoArgMineKeepsLatest50Default() {
        Fixture f = fixture();
        var legacy = f.share().mine(f.main());
        assertEquals(50, legacy.size(), "old client default stays latest 50");
        assertEquals(f.mainIds().get(54), legacy.get(0).id(), "newest first");
        assertTrue(legacy.stream().noneMatch(r -> r.id() == f.mainIds().get(0)),
                "oldest beyond 50 not in legacy response");
        assertEquals(legacy.stream().map(r -> r.id()).toList(),
                f.share().mine(f.main(), null, 50).stream().map(r -> r.id()).toList());
    }

    @Test
    void convertedRowsCarryRealFormalCategory() {
        Fixture f = fixture();
        var rows = f.share().mine(f.main(), null, 5);
        var shipped = rows.stream().filter(r -> "MINE-SHIPPED".equals(r.salesOrderNo()))
                .findFirst().orElseThrow();
        assertEquals("SHIPPED", shipped.formalCategory());
        assertEquals("SHIPPED", shipped.formalOrderStatus());
        assertEquals("SHIPPED", shipped.formalFulfillmentStatus());
        var closed = rows.stream().filter(r -> "MINE-CLOSED".equals(r.salesOrderNo()))
                .findFirst().orElseThrow();
        assertEquals("CLOSED", closed.formalCategory());
        assertEquals("CLOSED", closed.formalOrderStatus());
        var unconverted = rows.stream().filter(r -> r.salesOrderNo() == null)
                .findFirst().orElseThrow();
        assertNull(unconverted.formalCategory(), "unconverted rows have no formal category");
    }

    @Test
    void merchantAndCustomerIsolationAndScopedFormalJoin() {
        Fixture f = fixture();
        assertEquals(3, f.share().mine(f.otherCustomer()).size(),
                "same-merchant other customer sees only own rows");
        assertEquals(3, f.share().mine(f.otherMerchant()).size(),
                "other merchant sees only own rows");
        // Main customer id under the other merchant: nothing leaks.
        var crossed = new ConsumerPrincipal(f.main().customerId(),
                f.otherMerchant().merchantId(), "跨商户");
        assertTrue(f.share().mine(crossed).isEmpty());
        assertTrue(f.share().mine(crossed, null, 21).isEmpty());
        // A share row pointing at another customer's formal order must not
        // inherit its category: the JOIN is customer-scoped.
        long merchantId = f.main().merchantId();
        long linkId = f.jdbc().queryForObject("SELECT share_link_id FROM share_order WHERE id=?",
                Long.class, f.mainIds().get(0));
        long productId = f.jdbc().queryForObject("SELECT product_id FROM share_order WHERE id=?",
                Long.class, f.mainIds().get(0));
        long warehouseId = f.jdbc().queryForObject(
                "SELECT id FROM warehouse WHERE merchant_id=?", Long.class, merchantId);
        long foreignFormal = insertFormal(f.jdbc(), merchantId, f.otherCustomer().customerId(),
                warehouseId, "MINE-FOREIGN", "SHIPPED", "PAID", "SHIPPED");
        long probeId = insertShare(f.jdbc(), merchantId, linkId, f.main().customerId(),
                productId, "mine-foreign-join-probe", foreignFormal, "MINE-FOREIGN");
        var probe = f.share().mine(f.main(), null, 5).stream()
                .filter(r -> r.id() == probeId).findFirst().orElseThrow();
        assertNull(probe.formalCategory(), "other customer's formal order must not join");
        assertNull(probe.formalOrderStatus());
    }
}
