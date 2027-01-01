package com.jiejie.fahuo.app.integration;

import com.jiejie.fahuo.app.service.AdminAftersaleService;
import com.jiejie.fahuo.app.service.AdminWarehouseService;
import com.jiejie.fahuo.auth.model.ConsumerPrincipal;
import com.jiejie.fahuo.common.exception.BusinessException;
import com.jiejie.fahuo.system.service.OperationLogService;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Issue #101 V6 cross-group concurrency (A x D): finance approval of an
 * inspected exchange case racing offline supplement confirmation on the
 * same order/case. Both paths lock the sales_order row first
 * (lockCaseOrder), so they must serialize: exactly one FINANCE_APPROVE
 * and one SUPPLEMENT_PAID record, no refund row for a positive
 * difference, no inventory movement, no deadlock. Direct SQL fixtures;
 * isolated Testcontainers MySQL only.
 */
@Testcontainers
class V6CrossGroupConcurrencyMysqlTest {
    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.4")
            .withDatabaseName("fahuo_v6x_it").withUsername("test").withPassword("test")
            .withEnv("MYSQL_ROOT_HOST", "%");

    private static JdbcTemplate jdbc;
    private static DataSourceTransactionManager tm;
    private static final AtomicInteger SEQ = new AtomicInteger();

    private long merchantId;
    private long staff1;
    private long staff2;
    private long customerId;
    private long productId;
    private long skuId;
    private long exchangeSkuId;
    private long cheaperSkuId;
    private long warehouseId;
    private AdminAftersaleService aftersale;
    private ConsumerPrincipal principal;

    @BeforeAll
    static void migrate() {
        var ds = new DriverManagerDataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
        jdbc = new JdbcTemplate(ds);
        Flyway.configure().dataSource(ds).locations("classpath:db/migration")
                .cleanDisabled(false).load().clean();
        Flyway.configure().dataSource(ds).locations("classpath:db/migration").load().migrate();
        tm = new DataSourceTransactionManager(ds);
    }

    @BeforeEach
    void seed() {
        int n = SEQ.incrementAndGet();
        String code = "v6x-" + n;
        jdbc.update("INSERT INTO sys_merchant(merchant_code,merchant_name,status) VALUES(?,?,1)", code, code);
        merchantId = jdbc.queryForObject("SELECT id FROM sys_merchant WHERE merchant_code=?", Long.class, code);
        for (int i = 1; i <= 2; i++) {
            jdbc.update("""
                    INSERT INTO sys_staff(merchant_id,username,password_hash,display_name,status,failed_login_count,password_changed_at)
                    VALUES(?,?,'test-only-hash',?,1,0,NOW(3))
                    """, merchantId, "v6x-staff-" + i, "staff" + i);
        }
        staff1 = staffId("v6x-staff-1");
        staff2 = staffId("v6x-staff-2");
        jdbc.update("INSERT INTO customer(merchant_id,customer_no,wx_openid,display_name,status) VALUES(?,?,?,'V6X客户',1)",
                merchantId, "V6X-" + n, "v6x-openid-" + n);
        customerId = jdbc.queryForObject("SELECT id FROM customer WHERE merchant_id=?", Long.class, merchantId);
        principal = new ConsumerPrincipal(customerId, merchantId, "V6X客户");
        // Original SKU 50.00, exchange SKU 80.00 (diff +30), cheaper SKU 40.00 (diff -10).
        productId = insertProduct("V6X-STYLE", "50.00");
        skuId = insertSku(productId, "V6X-SKU");
        exchangeSkuId = insertSku(insertProduct("V6X-STYLE-2", "80.00"), "V6X-SKU-2");
        cheaperSkuId = insertSku(insertProduct("V6X-STYLE-3", "40.00"), "V6X-SKU-3");
        jdbc.update("INSERT INTO warehouse(merchant_id,warehouse_code,warehouse_name,status,is_default,sort_order) VALUES(?,'V6X-WH','V6X仓',1,1,0)",
                merchantId);
        warehouseId = jdbc.queryForObject("SELECT id FROM warehouse WHERE merchant_id=?", Long.class, merchantId);
        jdbc.update("INSERT INTO inventory(merchant_id,warehouse_id,sku_id,on_hand_qty,reserved_qty) VALUES(?,?,?,100,0),(?,?,?,100,0),(?,?,?,100,0)",
                merchantId, warehouseId, skuId, merchantId, warehouseId, exchangeSkuId,
                merchantId, warehouseId, cheaperSkuId);
        OperationLogService logs = new OperationLogService(jdbc);
        aftersale = new AdminAftersaleService(jdbc, tm, logs,
                new AdminWarehouseService(jdbc, tm, logs));
    }

    private long staffId(String username) {
        return jdbc.queryForObject("SELECT id FROM sys_staff WHERE merchant_id=? AND username=?",
                Long.class, merchantId, username);
    }

    private long insertProduct(String style, String price) {
        jdbc.update("INSERT INTO product(merchant_id,style_code,product_name,status,deleted,base_price) VALUES(?,?,?,1,0,?)",
                merchantId, style, style, new BigDecimal(price));
        return jdbc.queryForObject("SELECT id FROM product WHERE merchant_id=? AND style_code=?",
                Long.class, merchantId, style);
    }

    private long insertSku(long product, String skuCode) {
        jdbc.update("INSERT INTO product_sku(merchant_id,product_id,sku_code,color_name,size_name,status) VALUES(?,?,?,'蓝','XL',1)",
                merchantId, product, skuCode);
        return jdbc.queryForObject("SELECT id FROM product_sku WHERE merchant_id=? AND sku_code=?",
                Long.class, merchantId, skuCode);
    }

    private record ExchangeFixture(long caseId, String orderNo, long orderId) {}

    /**
 * Issue #101 V6 cross-group concurrency (A x D): finance approval of an
 * inspected exchange case racing offline supplement confirmation on the
 * same order/case. Both paths lock the sales_order row first
 * (lockCaseOrder), so they must serialize: exactly one FINANCE_APPROVE
 * and one SUPPLEMENT_PAID record, no refund row for a positive
 * difference, no inventory movement, no deadlock. Direct SQL fixtures;
 * isolated Testcontainers MySQL only.
 */
    private ExchangeFixture newExchange(long targetSku) {
        int n = SEQ.incrementAndGet();
        String orderNo = "V6X" + n;
        jdbc.update("""
                INSERT INTO sales_order(merchant_id,order_no,customer_id,address_id,warehouse_id,idempotency_key,
                    order_status,payment_status,fulfillment_status,item_amount,discount_amount,shipping_fee,
                    payable_amount,paid_amount,recipient_name_snapshot,recipient_phone_snapshot,address_snapshot,
                    created_at,payment_deadline_at,paid_at)
                VALUES(?,?,?,1,?,?,'SHIPPED','PAID','SHIPPED',50.00,0,10.00,60.00,60.00,
                    '张三','13800138000','{}',NOW(3),DATE_ADD(NOW(3),INTERVAL 1 DAY),NOW(3))
                """, merchantId, orderNo, customerId, warehouseId, "v6x-order-" + n);
        long orderId = jdbc.queryForObject("SELECT id FROM sales_order WHERE merchant_id=? AND order_no=?",
                Long.class, merchantId, orderNo);
        jdbc.update("""
                INSERT INTO sales_order_item(merchant_id,order_id,product_id,sku_id,product_name_snapshot,
                    style_code_snapshot,sku_code_snapshot,specification_snapshot,unit_price,quantity,line_amount,
                    price_source_snapshot,price_quote_snapshot)
                VALUES(?,?,?,?, 'V6X商品','V6X-STYLE','V6X-SKU','{}',50.00,1,50.00,'BASE','{}')
                """, merchantId, orderId, productId, skuId);
        long itemId = jdbc.queryForObject("SELECT id FROM sales_order_item WHERE merchant_id=? AND order_id=?",
                Long.class, merchantId, orderId);
        jdbc.update("""
                INSERT INTO sales_order_item_reservation(merchant_id,order_id,order_item_id,warehouse_id,sku_id,quantity,status)
                VALUES(?,?,?,?,?,1,'DEDUCTED')
                """, merchantId, orderId, itemId, warehouseId, skuId);
        jdbc.update("UPDATE inventory SET on_hand_qty=on_hand_qty-1 WHERE merchant_id=? AND warehouse_id=? AND sku_id=?",
                merchantId, warehouseId, skuId);
        jdbc.update("""
                INSERT INTO payment_transaction(merchant_id,order_id,customer_id,payment_channel,attempt_no,
                    out_trade_no,transaction_id,amount,currency,status,success_time)
                VALUES(?,?,?,'WECHAT',1,?,?,60.00,'CNY','SUCCESS',NOW(3))
                """, merchantId, orderId, customerId, "V6XTRADE" + n, "4200000000000000000000000" + n);
        var view = aftersale.submitExchange(principal, orderNo, "换大一号", itemId, targetSku, 1);
        return new ExchangeFixture(view.id(), orderNo, orderId);
    }

    private String caseField(long caseId, String column) {
        return jdbc.queryForObject("SELECT " + column + " FROM aftersale_case WHERE merchant_id=? AND id=?",
                String.class, merchantId, caseId);
    }

    private long eventCount(long caseId, String action) {
        return jdbc.queryForObject(
                "SELECT COUNT(*) FROM aftersale_event WHERE merchant_id=? AND case_id=? AND action=?",
                Long.class, merchantId, caseId, action);
    }

    private long opLogCount(long caseId, String action) {
        return jdbc.queryForObject(
                "SELECT COUNT(*) FROM sys_operation_log WHERE merchant_id=? AND target_type='AFTERSALE_CASE' AND target_id=? AND action=?",
                Long.class, merchantId, caseId, action);
    }

    private long onHand(long sku) {
        return jdbc.queryForObject("SELECT on_hand_qty FROM inventory WHERE merchant_id=? AND warehouse_id=? AND sku_id=?",
                Long.class, merchantId, warehouseId, sku);
    }


    private ExchangeFixture inspectedExchange() {
        var f = newExchange(exchangeSkuId);
        aftersale.review(merchantId, f.caseId(), staff1, true, "同意换货", "寄回原商品");
        aftersale.sendReturn(principal, f.orderNo(), f.caseId(), "SF", "RETURN12345");
        aftersale.inspect(merchantId, f.caseId(), staff1, "SELLABLE", true, "验收可售");
        return f;
    }

    private void assertCrossInvariant(ExchangeFixture f, long originalBefore, long exchangeBefore) {
        assertEquals("APPROVED", caseField(f.caseId(), "status"));
        assertEquals("PAID", caseField(f.caseId(), "supplement_status"));
        assertEquals(1, eventCount(f.caseId(), "FINANCE_APPROVE"), "exactly one finance approval");
        assertEquals(1, eventCount(f.caseId(), "SUPPLEMENT_PAID"), "exactly one supplement record");
        assertEquals(1, opLogCount(f.caseId(), "FINANCE_APPROVE"));
        assertEquals(1, opLogCount(f.caseId(), "SUPPLEMENT_PAID"));
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM payment_refund WHERE merchant_id=?", Integer.class, merchantId),
                "positive-difference exchange must not create a refund row");
        assertEquals(originalBefore, onHand(skuId), "no restock from approval/supplement race");
        assertEquals(exchangeBefore, onHand(exchangeSkuId), "no exchange-out deduction");
    }

    // A (finance approve) racing D (supplement confirm), same case.
    @Test
    void concurrentApproveVsConfirmSupplement() throws Exception {
        for (int round = 0; round < 3; round++) {
            var f = inspectedExchange();
            long originalBefore = onHand(skuId);
            long exchangeBefore = onHand(exchangeSkuId);
            var results = raceOutcomes(List.of(
                    () -> aftersale.approve(merchantId, f.caseId(), staff2, "差价待补款").status(),
                    () -> aftersale.confirmSupplement(merchantId, f.caseId(), staff2, "已线下补款").supplementStatus()));
            assertEquals("APPROVED", results.get(0), "approve must succeed exactly once: " + results);
            assertEquals("PAID", results.get(1), "confirm must succeed exactly once: " + results);
            assertCrossInvariant(f, originalBefore, exchangeBefore);
        }
    }

    // Four-way: duplicate approve + duplicate confirm all at once.
    // Approve replay with same actor+note is idempotent; confirm replay
    // is idempotent; records must still be exactly one each.
    @Test
    void concurrentDuplicateApproveAndConfirm() throws Exception {
        var f = inspectedExchange();
        long originalBefore = onHand(skuId);
        long exchangeBefore = onHand(exchangeSkuId);
        var results = raceOutcomes(List.of(
                () -> aftersale.approve(merchantId, f.caseId(), staff2, "差价待补款").status(),
                () -> aftersale.approve(merchantId, f.caseId(), staff2, "差价待补款").status(),
                () -> aftersale.confirmSupplement(merchantId, f.caseId(), staff1, "已线下补款").supplementStatus(),
                () -> aftersale.confirmSupplement(merchantId, f.caseId(), staff2, "已线下补款").supplementStatus()));
        assertEquals(List.of("APPROVED", "APPROVED", "PAID", "PAID"), results);
        assertCrossInvariant(f, originalBefore, exchangeBefore);
    }

    // Confirm racing consumer cancel AFTER finance approval: APPROVED is
    // not cancellable into a disposition-less terminal state; either
    // cancel is blocked (case stays APPROVED, supplement PAID once) or,
    // if cancel somehow wins, a disposition record must exist.
    @Test
    void concurrentConfirmVsCancelAfterApproveInvariant() throws Exception {
        for (int round = 0; round < 3; round++) {
            var f = inspectedExchange();
            aftersale.approve(merchantId, f.caseId(), staff2, "差价待补款");
            var results = raceOutcomes(List.of(
                    () -> aftersale.confirmSupplement(merchantId, f.caseId(), staff2, "已线下补款").supplementStatus(),
                    () -> aftersale.cancel(principal, f.orderNo(), f.caseId()).status()));
            String status = caseField(f.caseId(), "status");
            String supplement = caseField(f.caseId(), "supplement_status");
            if ("PAID".equals(supplement)) {
                assertEquals(1, eventCount(f.caseId(), "SUPPLEMENT_PAID"));
                if ("CANCELLED".equals(status)) {
                    assertEquals(1, eventCount(f.caseId(), "SUPPLEMENT_DISPOSITION"),
                            "collected then cancelled must leave disposition: " + results);
                }
            } else {
                assertEquals("PENDING", supplement);
                assertTrue(results.get(0).startsWith("ERR:"), "confirm blocked: " + results);
                assertEquals(0, eventCount(f.caseId(), "SUPPLEMENT_PAID"));
            }
            assertEquals(1, eventCount(f.caseId(), "FINANCE_APPROVE"));
        }
    }

    private List<String> race(List<Callable<String>> tasks) throws Exception {
        var pool = Executors.newFixedThreadPool(tasks.size());
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<String>> futures = tasks.stream()
                    .map(t -> pool.submit(() -> { start.await(); return t.call(); })).toList();
            start.countDown();
            java.util.List<String> out = new java.util.ArrayList<>();
            for (Future<String> future : futures) out.add(future.get(60, TimeUnit.SECONDS));
            return out;
        } finally {
            pool.shutdownNow();
        }
    }

    private List<String> raceOutcomes(List<Callable<String>> tasks) throws Exception {
        return race(tasks.stream().map(t -> (Callable<String>) () -> {
            try {
                return t.call();
            } catch (BusinessException e) {
                return "ERR:" + e.getCode();
            }
        }).toList());
    }
}
