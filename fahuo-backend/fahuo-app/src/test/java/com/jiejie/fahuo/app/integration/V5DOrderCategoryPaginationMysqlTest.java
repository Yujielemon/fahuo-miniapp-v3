package com.jiejie.fahuo.app.integration;

import com.jiejie.fahuo.app.service.ConsumerAddressService;
import com.jiejie.fahuo.app.service.ConsumerOrderService;
import com.jiejie.fahuo.app.service.ShareOrderService;
import com.jiejie.fahuo.auth.model.ConsumerPrincipal;
import com.jiejie.fahuo.common.exception.BusinessException;
import com.jiejie.fahuo.product.ConsumerPriceQuoteService;
import com.jiejie.fahuo.product.SchemeEPricingService;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * V5 D (Issue #99, R13/R15): real-SQL order-category and cursor-pagination
 * boundaries on isolated MySQL 8.4.
 *
 * R15: the lightweight ShareOrderMineListTest stub only substring-matched
 * the category SQL, so a broken CASE expression would still pass. Here
 * every ORDER_CATEGORY branch and its precedence is executed by MySQL
 * through both consumers of the expression (formal order list/summary and
 * converted share rows). The lightweight test is kept, per Issue #99.
 *
 * R13: the mini-program pagination mock re-implemented the cursor rule
 * (id &lt; beforeId), so it could not catch a backend boundary error.
 * Here the 55-row history is paged against the real backend: exact page
 * ends, strict-cursor exclusion of the cursor row itself, size limits and
 * invalid parameters. Changing the backend to id &lt;= beforeId would
 * duplicate the cursor row and fail these tests.
 */
@Testcontainers
class V5DOrderCategoryPaginationMysqlTest {
    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.4")
            .withDatabaseName("fahuo_v5d_cat_it").withUsername("test").withPassword("test")
            .withEnv("MYSQL_ROOT_HOST", "%");

    private record Fixture(JdbcTemplate jdbc, long merchantId, long actorId, long customerId,
                           long productId, long linkId, long warehouseId,
                           ConsumerPrincipal principal,
                           ConsumerOrderService orders, ShareOrderService share) {}

    private Fixture fixture() {
        JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(
                MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword()));
        Flyway.configure().dataSource(jdbc.getDataSource()).locations("classpath:db/migration")
                .cleanDisabled(false).load().clean();
        Flyway.configure().dataSource(jdbc.getDataSource()).locations("classpath:db/migration")
                .load().migrate();

        jdbc.update("INSERT INTO sys_merchant(merchant_code,merchant_name) VALUES('v5d-cat','V5D类别商家')");
        long merchantId = jdbc.queryForObject(
                "SELECT id FROM sys_merchant WHERE merchant_code='v5d-cat'", Long.class);
        jdbc.update("""
                INSERT INTO sys_staff(merchant_id,username,password_hash,display_name,status,failed_login_count,password_changed_at)
                VALUES(?,'actor','test-only-hash','actor',1,0,NOW(3))""", merchantId);
        long actorId = jdbc.queryForObject(
                "SELECT id FROM sys_staff WHERE merchant_id=? AND username='actor'", Long.class, merchantId);
        jdbc.update("""
                INSERT INTO customer(merchant_id,customer_no,wx_openid,display_name,status)
                VALUES(?,'KHV5DC01','v5d-cat-openid','V5D类别客户',1)""", merchantId);
        long customerId = jdbc.queryForObject(
                "SELECT id FROM customer WHERE merchant_id=? AND wx_openid='v5d-cat-openid'",
                Long.class, merchantId);
        jdbc.update("""
                INSERT INTO product(merchant_id,style_code,product_name,status,deleted,base_price,visibility)
                VALUES(?,'V5DC-STYLE','V5D类别商品',1,0,50.00,'PUBLIC')""", merchantId);
        long productId = jdbc.queryForObject(
                "SELECT id FROM product WHERE merchant_id=? AND style_code='V5DC-STYLE'", Long.class, merchantId);
        jdbc.update("INSERT INTO share_link(merchant_id,product_id,share_code,status) VALUES(?,?,?,'ENABLED')",
                merchantId, productId, "V5DCATCODE01");
        long linkId = jdbc.queryForObject(
                "SELECT id FROM share_link WHERE share_code='V5DCATCODE01'", Long.class);
        jdbc.update("INSERT INTO warehouse(merchant_id,warehouse_code,warehouse_name,status,is_default,sort_order) VALUES(?,'V5DC-WH','V5D类别仓',1,1,0)",
                merchantId);
        long warehouseId = jdbc.queryForObject(
                "SELECT id FROM warehouse WHERE merchant_id=? AND warehouse_code='V5DC-WH'", Long.class, merchantId);

        ConsumerAddressService addresses = new ConsumerAddressService(jdbc, "v5d-cat");
        ConsumerOrderService orders = new ConsumerOrderService(jdbc,
                new ConsumerPriceQuoteService(jdbc, new SchemeEPricingService(jdbc), "v5d-cat"),
                addresses, "v5d-cat");
        ShareOrderService share = new ShareOrderService(jdbc,
                new DataSourceTransactionManager(jdbc.getDataSource()), null, null, null);
        return new Fixture(jdbc, merchantId, actorId, customerId, productId, linkId, warehouseId,
                new ConsumerPrincipal(customerId, merchantId, "V5D类别客户"), orders, share);
    }

    private long insertFormal(Fixture f, String orderNo, String orderStatus,
                              String paymentStatus, String fulfillment) {
        f.jdbc().update("""
                INSERT INTO sales_order(merchant_id,order_no,customer_id,address_id,warehouse_id,
                    fulfillment_mode,idempotency_key,order_status,payment_status,fulfillment_status,
                    item_amount,shipping_fee,payable_amount,paid_amount,recipient_name_snapshot,
                    recipient_phone_snapshot,address_snapshot,created_at,payment_deadline_at,paid_at)
                VALUES(?,?,?,0,?,'SINGLE',?,?,?,?,90.00,10.00,100.00,100.00,'张三','13800138000',
                    CAST('{"province":"北京市"}' AS JSON),NOW(3),DATE_ADD(NOW(3),INTERVAL 15 MINUTE),NOW(3))
                """, f.merchantId(), orderNo, f.customerId(), f.warehouseId(),
                "idem-" + orderNo, orderStatus, paymentStatus, fulfillment);
        return f.jdbc().queryForObject("SELECT id FROM sales_order WHERE merchant_id=? AND order_no=?",
                Long.class, f.merchantId(), orderNo);
    }

    private void insertActiveAftersale(Fixture f, long orderId) {
        f.jdbc().update("""
                INSERT INTO aftersale_case(merchant_id,order_id,customer_id,case_type,status,reason,amount)
                VALUES(?,?,?,'REFUND_ONLY','PENDING','V5D类别售后',10.00)""",
                f.merchantId(), orderId, f.customerId());
    }

    private void insertRefundRow(Fixture f, long orderId, String tag) {
        f.jdbc().update("""
                INSERT INTO payment_transaction(merchant_id,order_id,customer_id,payment_channel,attempt_no,out_trade_no,amount,currency,status,transaction_id)
                VALUES(?,?,?,'WECHAT',1,?,100.00,'CNY','SUCCESS',?)""",
                f.merchantId(), orderId, f.customerId(),
                String.format("%-32s", "V5DCATPAY" + tag).replace(' ', '0'),
                String.format("%-32s", "42000000000000000000000000" + tag).replace(' ', '0'));
        long paymentId = f.jdbc().queryForObject(
                "SELECT id FROM payment_transaction WHERE merchant_id=? AND order_id=?",
                Long.class, f.merchantId(), orderId);
        f.jdbc().update("""
                INSERT INTO payment_refund(merchant_id,payment_id,operator_id,idempotency_key,out_refund_no,amount,reason,status)
                VALUES(?,?,?,?,?,10.00,'V5D类别退款','SUCCESS')""",
                f.merchantId(), paymentId, f.actorId(), "v5d-cat-refund-" + tag,
                String.format("%-32s", "V5DCATREFUND" + tag).replace(' ', '0'));
    }

    private long insertShare(Fixture f, String key, Long salesOrderId, String salesOrderNo) {
        f.jdbc().update("""
                INSERT INTO share_order
                    (merchant_id, share_link_id, customer_id, product_id,
                     quantity, amount_input, address_source, address_snapshot, status,
                     idempotency_key, sales_order_id, sales_order_no)
                VALUES (?,?,?,?,1,10.00,'MANUAL',CAST('{"recipientName":"张三"}' AS JSON),?,?,?,?)
                """, f.merchantId(), f.linkId(), f.customerId(), f.productId(),
                salesOrderId == null ? "CANCELLED" : "PAID", key, salesOrderId, salesOrderNo);
        return f.jdbc().queryForObject("SELECT id FROM share_order WHERE idempotency_key=?", Long.class, key);
    }

    /** One formal order per ORDER_CATEGORY branch, with precedence probes. */
    private Map<String, String> seedCategoryOrders(Fixture f) {
        Map<String, String> expected = new LinkedHashMap<>();
        // REVIEW beats an active aftersale case (CASE order).
        long review = insertFormal(f, "V5DC-REVIEW", "PAYMENT_REVIEW", "PAID", "UNFULFILLED");
        insertActiveAftersale(f, review);
        expected.put("V5DC-REVIEW", "REVIEW");
        expected.put("V5DC-REFUNDED", "AFTERSALE");
        insertFormal(f, "V5DC-REFUNDED", "REFUNDED", "PAID", "UNFULFILLED");
        // CLOSED beats an active aftersale case.
        long closed = insertFormal(f, "V5DC-CLOSED", "CLOSED", "PAID", "UNFULFILLED");
        insertActiveAftersale(f, closed);
        expected.put("V5DC-CLOSED", "CLOSED");
        // Active aftersale beats SHIPPED.
        long activeCase = insertFormal(f, "V5DC-ACTIVE-CASE", "SHIPPED", "PAID", "SHIPPED");
        insertActiveAftersale(f, activeCase);
        expected.put("V5DC-ACTIVE-CASE", "AFTERSALE");
        // Any refund row beats WAIT_SHIP.
        long refundRow = insertFormal(f, "V5DC-REFUND-ROW", "PAID", "PAID", "UNFULFILLED");
        insertRefundRow(f, refundRow, "01");
        expected.put("V5DC-REFUND-ROW", "AFTERSALE");
        // A rejected (inactive) case does not make the order AFTERSALE.
        long rejected = insertFormal(f, "V5DC-REJECTED-CASE", "PAID", "PAID", "UNFULFILLED");
        f.jdbc().update("""
                INSERT INTO aftersale_case(merchant_id,order_id,customer_id,case_type,status,reason,amount)
                VALUES(?,?,?,'REFUND_ONLY','REJECTED','V5D已驳回售后',10.00)""",
                f.merchantId(), rejected, f.customerId());
        expected.put("V5DC-REJECTED-CASE", "WAIT_SHIP");
        insertFormal(f, "V5DC-UNPAID", "PENDING_PAYMENT", "UNPAID", "UNFULFILLED");
        expected.put("V5DC-UNPAID", "UNPAID");
        insertFormal(f, "V5DC-COMPLETED", "COMPLETED", "PAID", "SHIPPED");
        expected.put("V5DC-COMPLETED", "COMPLETED");
        insertFormal(f, "V5DC-SHIPPED", "SHIPPED", "PAID", "SHIPPED");
        expected.put("V5DC-SHIPPED", "SHIPPED");
        insertFormal(f, "V5DC-WAIT-UNFULFILLED", "PAID", "PAID", "UNFULFILLED");
        expected.put("V5DC-WAIT-UNFULFILLED", "WAIT_SHIP");
        insertFormal(f, "V5DC-WAIT-PACKED", "PAID", "PAID", "PACKED");
        expected.put("V5DC-WAIT-PACKED", "WAIT_SHIP");
        insertFormal(f, "V5DC-PARTIAL-SHIPPED", "PAID", "PAID", "PARTIALLY_SHIPPED");
        expected.put("V5DC-PARTIAL-SHIPPED", "SHIPPED");
        // PAID with an unrecognised fulfilment state falls to OTHER.
        insertFormal(f, "V5DC-OTHER", "PAID", "PAID", "CANCELLED");
        expected.put("V5DC-OTHER", "OTHER");
        return expected;
    }

    @Test
    void allCategoriesExecutedByRealSqlInFormalListAndSummary() {
        Fixture f = fixture();
        Map<String, String> expected = seedCategoryOrders(f);
        var page = f.orders().listOrders(f.principal(), "ALL", null, 20);
        assertFalse(page.hasMore());
        assertEquals(expected.size(), page.items().size());
        Map<String, String> actual = new LinkedHashMap<>();
        page.items().forEach(i -> actual.put(i.orderNo(), i.category()));
        assertEquals(expected, actual);
        // Summary counts use the same expression grouped in SQL.
        Map<String, Long> counts = f.orders().orderSummary(f.principal()).counts();
        assertEquals((long) expected.size(), counts.get("ALL"));
        assertEquals(1L, counts.get("REVIEW"));
        assertEquals(3L, counts.get("AFTERSALE"));
        assertEquals(1L, counts.get("CLOSED"));
        assertEquals(1L, counts.get("UNPAID"));
        assertEquals(1L, counts.get("COMPLETED"));
        assertEquals(2L, counts.get("SHIPPED"));
        assertEquals(3L, counts.get("WAIT_SHIP"));
        assertEquals(1L, counts.get("OTHER"));
        // Each category filter returns exactly its own orders.
        for (String category : List.of("REVIEW", "AFTERSALE", "CLOSED", "UNPAID",
                "COMPLETED", "SHIPPED", "WAIT_SHIP", "OTHER")) {
            var filtered = f.orders().listOrders(f.principal(), category, null, 20);
            List<String> want = expected.entrySet().stream()
                    .filter(e -> e.getValue().equals(category)).map(Map.Entry::getKey).sorted().toList();
            List<String> got = filtered.items().stream()
                    .map(ConsumerOrderService.OrderListItem::orderNo).sorted().toList();
            assertEquals(want, got, "filter " + category);
            assertTrue(filtered.items().stream().allMatch(i -> category.equals(i.category())));
        }
    }

    @Test
    void convertedShareRowsCarrySameRealCategories() {
        Fixture f = fixture();
        Map<String, String> expected = seedCategoryOrders(f);
        for (String orderNo : expected.keySet()) {
            long formalId = f.jdbc().queryForObject(
                    "SELECT id FROM sales_order WHERE merchant_id=? AND order_no=?",
                    Long.class, f.merchantId(), orderNo);
            insertShare(f, "v5d-cat-share-" + orderNo, formalId, orderNo);
        }
        insertShare(f, "v5d-cat-share-unconverted", null, null);
        var rows = f.share().mine(f.principal(), null, 50);
        assertEquals(expected.size() + 1, rows.size());
        Map<String, String> actual = new LinkedHashMap<>();
        rows.forEach(r -> {
            if (r.salesOrderNo() != null) actual.put(r.salesOrderNo(), r.formalCategory());
        });
        assertEquals(expected, actual,
                "share formalCategory must match the formal list category for every branch");
        var unconverted = rows.stream().filter(r -> r.salesOrderNo() == null).findFirst().orElseThrow();
        assertNull(unconverted.formalCategory());
    }

    @Test
    void shareCursorBoundariesOver55Rows() {
        Fixture f = fixture();
        List<Long> ids = new ArrayList<>();
        for (int i = 1; i <= 55; i++) ids.add(insertShare(f, "v5d-cat-history-" + i, null, null));
        long newest = ids.get(54), oldest = ids.get(0);

        // Exact page ends: 50 + 5, then empty. Cursor row itself excluded.
        var first = f.share().mine(f.principal(), null, 50);
        assertEquals(50, first.size());
        assertEquals(newest, first.get(0).id());
        long cursor = first.get(first.size() - 1).id();
        assertEquals(ids.get(5), cursor);
        var second = f.share().mine(f.principal(), cursor, 50);
        assertEquals(5, second.size());
        assertTrue(second.stream().noneMatch(r -> r.id() == cursor),
                "strict cursor: id <= beforeId would duplicate the cursor row");
        assertEquals(oldest, second.get(second.size() - 1).id());
        assertTrue(f.share().mine(f.principal(), oldest, 50).isEmpty(),
                "beforeId = oldest id returns nothing, not the oldest row again");
        assertTrue(f.share().mine(f.principal(), 1L, 50).isEmpty());

        // Size 1 walk reaches every row exactly once, newest first.
        List<Long> seen = new ArrayList<>();
        Long before = null;
        for (int page = 0; page < 60; page++) {
            var rows = f.share().mine(f.principal(), before, 1);
            if (rows.isEmpty()) break;
            seen.add(rows.get(0).id());
            before = rows.get(0).id();
        }
        List<Long> expectedOrder = new ArrayList<>(ids);
        java.util.Collections.reverse(expectedOrder);
        assertEquals(expectedOrder, seen);
        assertEquals(55, new HashSet<>(seen).size());

        // Invalid parameters are rejected, never silently clamped.
        for (int badSize : new int[]{0, -1, 51}) {
            BusinessException e = assertThrows(BusinessException.class,
                    () -> f.share().mine(f.principal(), null, badSize));
            assertEquals("SHARE_ORDER_LIST_INVALID", e.getCode());
        }
        BusinessException e = assertThrows(BusinessException.class,
                () -> f.share().mine(f.principal(), 0L, 10));
        assertEquals("SHARE_ORDER_LIST_INVALID", e.getCode());
    }

    @Test
    void formalCursorAndCategoryFilterBoundariesOver55Rows() {
        Fixture f = fixture();
        List<Long> waitIds = new ArrayList<>(), shippedIds = new ArrayList<>();
        for (int i = 1; i <= 55; i++) {
            if (i % 5 == 0) {
                shippedIds.add(insertFormal(f, "V5DC-PAGE-S" + i, "SHIPPED", "PAID", "SHIPPED"));
            } else {
                waitIds.add(insertFormal(f, "V5DC-PAGE-W" + i, "PAID", "PAID", "UNFULFILLED"));
            }
        }
        assertEquals(44, waitIds.size());
        assertEquals(11, shippedIds.size());

        // ALL: 20 + 20 + 15 with hasMore/nextCursor exact at each boundary.
        List<Long> seen = new ArrayList<>();
        Long before = null;
        int[] pageSizes = {20, 20, 15};
        for (int p = 0; p < pageSizes.length; p++) {
            var page = f.orders().listOrders(f.principal(), "ALL", before, 20);
            assertEquals(pageSizes[p], page.items().size(), "page " + p);
            assertEquals(p < pageSizes.length - 1, page.hasMore(), "hasMore page " + p);
            if (page.hasMore()) {
                assertEquals(page.items().get(page.items().size() - 1).cursor(), page.nextCursor());
                before = Long.parseLong(page.nextCursor());
            } else {
                assertNull(page.nextCursor());
            }
            page.items().forEach(i -> seen.add(Long.parseLong(i.cursor())));
        }
        assertEquals(55, seen.size());
        assertEquals(55, new HashSet<>(seen).size(), "no duplicates across formal pages");
        List<Long> descending = new ArrayList<>(seen);
        descending.sort(java.util.Comparator.reverseOrder());
        assertEquals(descending, seen, "newest first, no gaps");

        // Category filter paging: full pages of the category, strict cursor.
        List<Long> waitSeen = new ArrayList<>();
        before = null;
        for (int p = 0; p < 5; p++) {
            var page = f.orders().listOrders(f.principal(), "WAIT_SHIP", before, 20);
            if (page.items().isEmpty()) break;
            assertTrue(page.items().stream().allMatch(i -> "WAIT_SHIP".equals(i.category())));
            page.items().forEach(i -> waitSeen.add(Long.parseLong(i.cursor())));
            if (!page.hasMore()) break;
            before = Long.parseLong(page.nextCursor());
        }
        List<Long> waitExpected = new ArrayList<>(waitIds);
        waitExpected.sort(java.util.Comparator.reverseOrder());
        assertEquals(waitExpected, waitSeen);
        var shipped = f.orders().listOrders(f.principal(), "SHIPPED", null, 20);
        assertEquals(11, shipped.items().size());
        assertFalse(shipped.hasMore());
        assertTrue(f.orders().listOrders(f.principal(), "OTHER", null, 20).items().isEmpty());

        // Invalid filter/size/cursor rejected with the list error code.
        for (Runnable bad : List.<Runnable>of(
                () -> f.orders().listOrders(f.principal(), "NOPE", null, 20),
                () -> f.orders().listOrders(f.principal(), "ALL", null, 0),
                () -> f.orders().listOrders(f.principal(), "ALL", null, 21),
                () -> f.orders().listOrders(f.principal(), "ALL", 0L, 20))) {
            BusinessException e = assertThrows(BusinessException.class, bad::run);
            assertEquals("ORDER_LIST_INVALID", e.getCode());
        }
    }

    /**
     * V7-020 (Issue #112 A): category filters are direct predicates with
     * the LIMIT in the same scan, and the summary is base buckets minus
     * the EXISTS overlap. The newest WAIT_SHIP-status orders are all
     * claimed by a refund row, so a predicate that forgot the NOT
     * EXISTS pair (or a summary that forgot the overlap move) would
     * surface them under WAIT_SHIP and miscount both categories.
     */
    @Test
    void categoryPredicateSkipsAftersaleClaimedHeadAndSummaryMovesOverlap() {
        Fixture f = fixture();
        // Older clean WAIT_SHIP orders: exactly one full page.
        for (int i = 1; i <= 20; i++) {
            insertFormal(f, "V5DC-NIGHT-W" + i, "PAID", "PAID", "UNFULFILLED");
        }
        // Newer WAIT_SHIP-status orders claimed by a refund row.
        for (int i = 1; i <= 25; i++) {
            long id = insertFormal(f, "V5DC-NIGHT-R" + i, "PAID", "PAID", "UNFULFILLED");
            insertRefundRow(f, id, String.format("%02d", i));
        }
        // UNPAID status claimed by an active case vs clean UNPAID.
        for (int i = 1; i <= 3; i++) {
            long id = insertFormal(f, "V5DC-NIGHT-U" + i, "PENDING_PAYMENT", "UNPAID", "UNFULFILLED");
            insertActiveAftersale(f, id);
        }
        insertFormal(f, "V5DC-NIGHT-U4", "PENDING_PAYMENT", "UNPAID", "UNFULFILLED");
        insertFormal(f, "V5DC-NIGHT-U5", "PENDING_PAYMENT", "UNPAID", "UNFULFILLED");
        // OTHER bucket claimed by a refund row vs clean OTHER.
        for (int i = 1; i <= 2; i++) {
            long id = insertFormal(f, "V5DC-NIGHT-O" + i, "PAID", "PAID", "CANCELLED");
            insertRefundRow(f, id, "9" + i);
        }
        insertFormal(f, "V5DC-NIGHT-O3", "PAID", "PAID", "CANCELLED");

        var waitShip = f.orders().listOrders(f.principal(), "WAIT_SHIP", null, 20);
        assertEquals(20, waitShip.items().size(),
                "predicate must skip the 25 refund-claimed head rows and still fill the page");
        assertFalse(waitShip.hasMore());
        assertTrue(waitShip.items().stream().allMatch(i -> i.orderNo().startsWith("V5DC-NIGHT-W")));
        assertEquals(2, f.orders().listOrders(f.principal(), "UNPAID", null, 20).items().size());
        assertEquals(1, f.orders().listOrders(f.principal(), "OTHER", null, 20).items().size());

        // AFTERSALE pages across both claim kinds with no duplicates.
        List<String> aftersale = new ArrayList<>();
        Long before = null;
        for (int page = 0; page < 4; page++) {
            var result = f.orders().listOrders(f.principal(), "AFTERSALE", before, 20);
            result.items().forEach(i -> aftersale.add(i.orderNo()));
            if (!result.hasMore()) break;
            before = Long.parseLong(result.nextCursor());
        }
        assertEquals(30, aftersale.size());
        assertEquals(30, new HashSet<>(aftersale).size());

        Map<String, Long> counts = f.orders().orderSummary(f.principal()).counts();
        assertEquals(53L, counts.get("ALL"));
        assertEquals(20L, counts.get("WAIT_SHIP"));
        assertEquals(30L, counts.get("AFTERSALE"));
        assertEquals(2L, counts.get("UNPAID"));
        assertEquals(1L, counts.get("OTHER"));
    }
}
