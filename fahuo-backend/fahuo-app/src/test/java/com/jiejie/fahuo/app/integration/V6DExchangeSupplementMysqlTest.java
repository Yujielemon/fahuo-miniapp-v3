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
 * Issue #101 V6 group D (V6-14 / V6-12): exchange offline supplement
 * confirmation must respect the case state. Terminal cases (CANCELLED /
 * REJECTED) must not gain a new collection record; a supplement already
 * collected offline before cancel/reject must leave a checkable disposition
 * record. The supplement is an offline registration only, never a WeChat
 * deduction. V6-12 (who books exchange-out deduction / return inspection)
 * is pending business decision: the inventory test only characterizes the
 * current behaviour and must not be read as the agreed rule.
 * Direct SQL fixtures; isolated Testcontainers MySQL only.
 */
@Testcontainers
class V6DExchangeSupplementMysqlTest {
    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.4")
            .withDatabaseName("fahuo_v6d_it").withUsername("test").withPassword("test")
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
        String code = "v6d-" + n;
        jdbc.update("INSERT INTO sys_merchant(merchant_code,merchant_name,status) VALUES(?,?,1)", code, code);
        merchantId = jdbc.queryForObject("SELECT id FROM sys_merchant WHERE merchant_code=?", Long.class, code);
        for (int i = 1; i <= 2; i++) {
            jdbc.update("""
                    INSERT INTO sys_staff(merchant_id,username,password_hash,display_name,status,failed_login_count,password_changed_at)
                    VALUES(?,?,'test-only-hash',?,1,0,NOW(3))
                    """, merchantId, "v6d-staff-" + i, "staff" + i);
        }
        staff1 = staffId("v6d-staff-1");
        staff2 = staffId("v6d-staff-2");
        jdbc.update("INSERT INTO customer(merchant_id,customer_no,wx_openid,display_name,status) VALUES(?,?,?,'V6D客户',1)",
                merchantId, "V6D-" + n, "v6d-openid-" + n);
        customerId = jdbc.queryForObject("SELECT id FROM customer WHERE merchant_id=?", Long.class, merchantId);
        principal = new ConsumerPrincipal(customerId, merchantId, "V6D客户");
        // Original SKU 50.00, exchange SKU 80.00 (diff +30), cheaper SKU 40.00 (diff -10).
        productId = insertProduct("V6D-STYLE", "50.00");
        skuId = insertSku(productId, "V6D-SKU");
        exchangeSkuId = insertSku(insertProduct("V6D-STYLE-2", "80.00"), "V6D-SKU-2");
        cheaperSkuId = insertSku(insertProduct("V6D-STYLE-3", "40.00"), "V6D-SKU-3");
        jdbc.update("INSERT INTO warehouse(merchant_id,warehouse_code,warehouse_name,status,is_default,sort_order) VALUES(?,'V6D-WH','V6D仓',1,1,0)",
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

    /** Shipped order 1 x 50 + 10 shipping = 60 paid; exchange case submitted. */
    private ExchangeFixture newExchange(long targetSku) {
        int n = SEQ.incrementAndGet();
        String orderNo = "V6D" + n;
        jdbc.update("""
                INSERT INTO sales_order(merchant_id,order_no,customer_id,address_id,warehouse_id,idempotency_key,
                    order_status,payment_status,fulfillment_status,item_amount,discount_amount,shipping_fee,
                    payable_amount,paid_amount,recipient_name_snapshot,recipient_phone_snapshot,address_snapshot,
                    created_at,payment_deadline_at,paid_at)
                VALUES(?,?,?,1,?,?,'SHIPPED','PAID','SHIPPED',50.00,0,10.00,60.00,60.00,
                    '张三','13800138000','{}',NOW(3),DATE_ADD(NOW(3),INTERVAL 1 DAY),NOW(3))
                """, merchantId, orderNo, customerId, warehouseId, "v6d-order-" + n);
        long orderId = jdbc.queryForObject("SELECT id FROM sales_order WHERE merchant_id=? AND order_no=?",
                Long.class, merchantId, orderNo);
        jdbc.update("""
                INSERT INTO sales_order_item(merchant_id,order_id,product_id,sku_id,product_name_snapshot,
                    style_code_snapshot,sku_code_snapshot,specification_snapshot,unit_price,quantity,line_amount,
                    price_source_snapshot,price_quote_snapshot)
                VALUES(?,?,?,?, 'V6D商品','V6D-STYLE','V6D-SKU','{}',50.00,1,50.00,'BASE','{}')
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
                """, merchantId, orderId, customerId, "V6DTRADE" + n, "4200000000000000000000000" + n);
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

    // V6-14: cancel first, then finance confirms the offline supplement.
    // A terminal case must not gain a collection record.
    @Test
    void confirmAfterConsumerCancelBlocked() {
        var f = newExchange(exchangeSkuId);
        assertEquals("PENDING", caseField(f.caseId(), "supplement_status"));
        aftersale.cancel(principal, f.orderNo(), f.caseId());
        assertEquals("CANCELLED", caseField(f.caseId(), "status"));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> aftersale.confirmSupplement(merchantId, f.caseId(), staff2, "已线下补款"));
        assertEquals("AFTERSALE_SUPPLEMENT_STATE", ex.getCode());
        assertEquals("PENDING", caseField(f.caseId(), "supplement_status"),
                "terminal case must not gain a collection record");
        assertEquals(0, eventCount(f.caseId(), "SUPPLEMENT_PAID"));
        assertEquals(0, opLogCount(f.caseId(), "SUPPLEMENT_PAID"));
    }

    // V6-14: staff reject first, then confirm.
    @Test
    void confirmAfterStaffRejectBlocked() {
        var f = newExchange(exchangeSkuId);
        aftersale.review(merchantId, f.caseId(), staff1, false, "不符合换货条件", null);
        assertEquals("REJECTED", caseField(f.caseId(), "status"));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> aftersale.confirmSupplement(merchantId, f.caseId(), staff2, "已线下补款"));
        assertEquals("AFTERSALE_SUPPLEMENT_STATE", ex.getCode());
        assertEquals("PENDING", caseField(f.caseId(), "supplement_status"));
        assertEquals(0, eventCount(f.caseId(), "SUPPLEMENT_PAID"));
        assertEquals(0, opLogCount(f.caseId(), "SUPPLEMENT_PAID"));
    }

    // V6-14 reverse: supplement collected first, then consumer cancels.
    // The collected money must leave a checkable disposition record, and a
    // later confirm attempt must not add another collection record.
    @Test
    void confirmThenCancelLeavesDispositionRecord() {
        var f = newExchange(exchangeSkuId);
        assertEquals("PAID", aftersale.confirmSupplement(merchantId, f.caseId(), staff2, "微信转账已收")
                .supplementStatus());

        aftersale.cancel(principal, f.orderNo(), f.caseId());
        assertEquals("CANCELLED", caseField(f.caseId(), "status"));
        assertEquals("PAID", caseField(f.caseId(), "supplement_status"),
                "collected supplement stays visible for disposition, not silently cleared");
        assertEquals(1, eventCount(f.caseId(), "SUPPLEMENT_DISPOSITION"),
                "terminal case with collected supplement needs a disposition record");
        String actorType = jdbc.queryForObject(
                "SELECT actor_type FROM aftersale_event WHERE merchant_id=? AND case_id=? AND action='SUPPLEMENT_DISPOSITION'",
                String.class, merchantId, f.caseId());
        assertEquals("CONSUMER", actorType);

        // Replay cancel: no second disposition record.
        aftersale.cancel(principal, f.orderNo(), f.caseId());
        assertEquals(1, eventCount(f.caseId(), "SUPPLEMENT_DISPOSITION"));

        // Confirm again on the terminal case: blocked, no new record.
        BusinessException ex = assertThrows(BusinessException.class,
                () -> aftersale.confirmSupplement(merchantId, f.caseId(), staff2, "再次确认"));
        assertEquals("AFTERSALE_SUPPLEMENT_STATE", ex.getCode());
        assertEquals(1, eventCount(f.caseId(), "SUPPLEMENT_PAID"));
        assertEquals(1, opLogCount(f.caseId(), "SUPPLEMENT_PAID"));
    }

    // V6-14 reverse: supplement collected first, then staff rejects.
    @Test
    void confirmThenRejectLeavesDispositionRecord() {
        var f = newExchange(exchangeSkuId);
        aftersale.confirmSupplement(merchantId, f.caseId(), staff2, "现金已收");

        aftersale.review(merchantId, f.caseId(), staff1, false, "实物不符合换货", null);
        assertEquals("REJECTED", caseField(f.caseId(), "status"));
        assertEquals("PAID", caseField(f.caseId(), "supplement_status"));
        assertEquals(1, eventCount(f.caseId(), "SUPPLEMENT_DISPOSITION"));
        assertEquals(1, opLogCount(f.caseId(), "SUPPLEMENT_DISPOSITION"));
        String desc = jdbc.queryForObject(
                "SELECT description FROM sys_operation_log WHERE merchant_id=? AND target_id=? AND action='SUPPLEMENT_DISPOSITION'",
                String.class, merchantId, f.caseId());
        assertTrue(desc.contains("30"), "disposition record carries the amount: " + desc);
        assertTrue(desc.contains("待财务处置"), "disposition record states pending handling: " + desc);

        // Replay the same reject: no duplicate disposition record.
        aftersale.review(merchantId, f.caseId(), staff1, false, "实物不符合换货", null);
        assertEquals(1, eventCount(f.caseId(), "SUPPLEMENT_DISPOSITION"));
        assertEquals(1, opLogCount(f.caseId(), "SUPPLEMENT_DISPOSITION"));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> aftersale.confirmSupplement(merchantId, f.caseId(), staff2, "再次确认"));
        assertEquals("AFTERSALE_SUPPLEMENT_STATE", ex.getCode());
        assertEquals(1, eventCount(f.caseId(), "SUPPLEMENT_PAID"));
    }

    // V6-14: repeat and concurrent confirmation create exactly one record.
    @Test
    void repeatAndConcurrentConfirmOnlyOneRecord() throws Exception {
        var f = newExchange(exchangeSkuId);
        List<Callable<String>> tasks = List.of(
                () -> aftersale.confirmSupplement(merchantId, f.caseId(), staff1, "线下已收").supplementStatus(),
                () -> aftersale.confirmSupplement(merchantId, f.caseId(), staff2, "线下已收").supplementStatus());
        for (String result : race(tasks)) assertEquals("PAID", result);
        // Sequential replay by yet another note/actor stays idempotent.
        assertEquals("PAID", aftersale.confirmSupplement(merchantId, f.caseId(), staff2, "重复确认")
                .supplementStatus());
        assertEquals(1, eventCount(f.caseId(), "SUPPLEMENT_PAID"));
        assertEquals(1, opLogCount(f.caseId(), "SUPPLEMENT_PAID"));
    }

    // V6-14: confirm racing consumer cancel. Either confirm wins and the
    // cancel leaves a disposition record, or cancel wins and confirm is
    // blocked with no collection record. Never PAID + terminal without a
    // disposition record.
    @Test
    void concurrentConfirmVsCancelInvariant() throws Exception {
        for (int round = 0; round < 3; round++) {
            var f = newExchange(exchangeSkuId);
            var results = raceOutcomes(List.of(
                    () -> aftersale.confirmSupplement(merchantId, f.caseId(), staff2, "线下已收").supplementStatus(),
                    () -> aftersale.cancel(principal, f.orderNo(), f.caseId()).status()));
            assertEquals("CANCELLED", caseField(f.caseId(), "status"));
            String supplement = caseField(f.caseId(), "supplement_status");
            if ("PAID".equals(supplement)) {
                assertEquals("PAID", results.get(0), "confirm won the race");
                assertEquals(1, eventCount(f.caseId(), "SUPPLEMENT_PAID"));
                assertEquals(1, eventCount(f.caseId(), "SUPPLEMENT_DISPOSITION"),
                        "collected then cancelled must leave a disposition record");
            } else {
                assertEquals("PENDING", supplement);
                assertTrue(results.get(0).startsWith("ERR:"),
                        "cancel won the race, confirm must be blocked: " + results.get(0));
                assertEquals(0, eventCount(f.caseId(), "SUPPLEMENT_PAID"));
                assertEquals(0, eventCount(f.caseId(), "SUPPLEMENT_DISPOSITION"));
            }
        }
    }

    // V6-14: confirm racing staff reject, same invariant.
    @Test
    void concurrentConfirmVsRejectInvariant() throws Exception {
        for (int round = 0; round < 3; round++) {
            var f = newExchange(exchangeSkuId);
            var results = raceOutcomes(List.of(
                    () -> aftersale.confirmSupplement(merchantId, f.caseId(), staff2, "线下已收").supplementStatus(),
                    () -> aftersale.review(merchantId, f.caseId(), staff1, false, "驳回换货", null).status()));
            assertEquals("REJECTED", caseField(f.caseId(), "status"));
            String supplement = caseField(f.caseId(), "supplement_status");
            if ("PAID".equals(supplement)) {
                assertEquals("PAID", results.get(0));
                assertEquals(1, eventCount(f.caseId(), "SUPPLEMENT_PAID"));
                assertEquals(1, eventCount(f.caseId(), "SUPPLEMENT_DISPOSITION"));
                assertEquals(1, opLogCount(f.caseId(), "SUPPLEMENT_DISPOSITION"));
            } else {
                assertEquals("PENDING", supplement);
                assertTrue(results.get(0).startsWith("ERR:"),
                        "reject won the race, confirm must be blocked: " + results.get(0));
                assertEquals(0, eventCount(f.caseId(), "SUPPLEMENT_PAID"));
                assertEquals(0, eventCount(f.caseId(), "SUPPLEMENT_DISPOSITION"));
            }
        }
    }

    // Existing flow stays valid: review -> return -> inspect -> finance
    // approve (APPROVED is not terminal for the supplement) -> offline
    // confirmation. The record must read as an offline registration, and no
    // WeChat payment/refund row may appear for the supplement.
    @Test
    void approvedFlowConfirmIsOfflineRegistrationOnly() {
        var f = newExchange(exchangeSkuId);
        aftersale.review(merchantId, f.caseId(), staff1, true, "同意换货", "寄回原商品");
        aftersale.sendReturn(principal, f.orderNo(), f.caseId(), "SF", "RETURN12345");
        aftersale.inspect(merchantId, f.caseId(), staff1, "SELLABLE", true, "验收可售");
        var approved = aftersale.approve(merchantId, f.caseId(), staff2, "差价待补款");
        assertEquals("APPROVED", approved.status());
        assertNull(approved.refundNo());

        assertEquals("PAID", aftersale.confirmSupplement(merchantId, f.caseId(), staff2, "已线下补款")
                .supplementStatus());
        String desc = jdbc.queryForObject(
                "SELECT description FROM sys_operation_log WHERE merchant_id=? AND target_id=? AND action='SUPPLEMENT_PAID'",
                String.class, merchantId, f.caseId());
        assertTrue(desc.contains("线下"), "record must say offline: " + desc);
        assertTrue(desc.contains("非微信扣款"), "record must distinguish from WeChat deduction: " + desc);
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM payment_transaction WHERE merchant_id=? AND order_id=?",
                Integer.class, merchantId, f.orderId()), "no new payment row for the offline supplement");
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM payment_refund WHERE merchant_id=?",
                Integer.class, merchantId), "no refund row for a positive-difference exchange");
    }

    // Negative difference is a refund, not an offline collection.
    @Test
    void confirmNegativeDifferenceBlocked() {
        var f = newExchange(cheaperSkuId);
        assertEquals("REFUND", caseField(f.caseId(), "supplement_status"));
        assertThrows(BusinessException.class,
                () -> aftersale.confirmSupplement(merchantId, f.caseId(), staff2, "误确认"));
        assertEquals(0, eventCount(f.caseId(), "SUPPLEMENT_PAID"));
    }

    // V6-12 characterization only (pending business decision, do not treat
    // as the agreed rule): today the system books neither the exchange-out
    // SKU deduction nor the returned-goods restock for an EXCHANGE case;
    // inventory is untouched through approval + supplement confirmation.
    // Who should book these, and how to exclude already-booked offline
    // movements, is undecided, so this test pins current behaviour for the
    // decision discussion instead of inventing a rule.
    @Test
    void exchangeInventoryCurrentlyNotBookedBySystem() {
        var f = newExchange(exchangeSkuId);
        // Fixture order is already shipped (original SKU deducted at shipment);
        // the exchange flow itself must not move either SKU today.
        long originalBefore = onHand(skuId);
        long exchangeBefore = onHand(exchangeSkuId);
        aftersale.review(merchantId, f.caseId(), staff1, true, "同意换货", "寄回原商品");
        aftersale.sendReturn(principal, f.orderNo(), f.caseId(), "SF", "RETURN12345");
        aftersale.inspect(merchantId, f.caseId(), staff1, "SELLABLE", true, "验收可售");
        aftersale.approve(merchantId, f.caseId(), staff2, "差价待补款");
        aftersale.confirmSupplement(merchantId, f.caseId(), staff2, "已线下补款");

        assertEquals(originalBefore, onHand(skuId),
                "returned original SKU is not restocked by the exchange flow today");
        assertEquals(exchangeBefore, onHand(exchangeSkuId),
                "exchange-out SKU is not deducted by the exchange flow today");
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM inventory_txn WHERE merchant_id=? AND reference_type='AFTERSALE_CASE' AND reference_id=?",
                Integer.class, merchantId, f.caseId()));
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
