package com.jiejie.fahuo.app.integration;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jiejie.fahuo.app.service.AdminAftersaleService;
import com.jiejie.fahuo.app.service.AdminRefundRestockService;
import com.jiejie.fahuo.app.service.AdminWarehouseService;
import com.jiejie.fahuo.app.service.Kuaidi100InterceptService;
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
 * Issue #101 V6 group A (V6-01/02/13/19/22): refusal shipping-fee deduction
 * vs whole-order restock / quarantine close, historical-refund system case
 * creation, cumulative restock cap, partial-return restock lock order and
 * intercept return linkage. Direct SQL fixtures; isolated Testcontainers
 * MySQL only.
 */
@Testcontainers
class V6AftersaleRestockMysqlTest {
    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.4")
            .withDatabaseName("fahuo_v6a_it").withUsername("test").withPassword("test")
            .withEnv("MYSQL_ROOT_HOST", "%");

    private static JdbcTemplate jdbc;
    private static DataSourceTransactionManager tm;
    private static final AtomicInteger SEQ = new AtomicInteger();

    private long merchantId;
    private long staff1;
    private long staff2;
    private long staff3;
    private long customerId;
    private long productId;
    private long sku1;
    private long sku2;
    private long warehouseId;
    private AdminAftersaleService aftersale;
    private AdminRefundRestockService restock;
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
        String code = "v6a-" + n;
        jdbc.update("INSERT INTO sys_merchant(merchant_code,merchant_name,status) VALUES(?,?,1)", code, code);
        merchantId = jdbc.queryForObject("SELECT id FROM sys_merchant WHERE merchant_code=?", Long.class, code);
        for (int i = 1; i <= 3; i++) {
            jdbc.update("""
                    INSERT INTO sys_staff(merchant_id,username,password_hash,display_name,status,failed_login_count,password_changed_at)
                    VALUES(?,?,'test-only-hash',?,1,0,NOW(3))
                    """, merchantId, "v6a-staff-" + i, "staff" + i);
        }
        staff1 = staffId("v6a-staff-1");
        staff2 = staffId("v6a-staff-2");
        staff3 = staffId("v6a-staff-3");
        jdbc.update("INSERT INTO customer(merchant_id,customer_no,wx_openid,display_name,status) VALUES(?,?,?,'V6A客户',1)",
                merchantId, "V6A-" + n, "v6a-openid-" + n);
        customerId = jdbc.queryForObject("SELECT id FROM customer WHERE merchant_id=?", Long.class, merchantId);
        principal = new ConsumerPrincipal(customerId, merchantId, "V6A客户");
        jdbc.update("INSERT INTO product(merchant_id,style_code,product_name,status,deleted,base_price) VALUES(?,'V6A-STYLE','V6A商品',1,0,45.00)",
                merchantId);
        productId = jdbc.queryForObject("SELECT id FROM product WHERE merchant_id=?", Long.class, merchantId);
        jdbc.update("INSERT INTO product_sku(merchant_id,product_id,sku_code,color_name,size_name,status) VALUES(?,?,'V6A-SKU-1','蓝','XL',1),(?,?,'V6A-SKU-2','红','XL',1)",
                merchantId, productId, merchantId, productId);
        sku1 = jdbc.queryForObject("SELECT id FROM product_sku WHERE merchant_id=? AND sku_code='V6A-SKU-1'", Long.class, merchantId);
        sku2 = jdbc.queryForObject("SELECT id FROM product_sku WHERE merchant_id=? AND sku_code='V6A-SKU-2'", Long.class, merchantId);
        jdbc.update("INSERT INTO warehouse(merchant_id,warehouse_code,warehouse_name,status,is_default,sort_order) VALUES(?,'V6A-WH','V6A仓',1,1,0)",
                merchantId);
        warehouseId = jdbc.queryForObject("SELECT id FROM warehouse WHERE merchant_id=?", Long.class, merchantId);
        jdbc.update("INSERT INTO inventory(merchant_id,warehouse_id,sku_id,on_hand_qty,reserved_qty) VALUES(?,?,?,100,0),(?,?,?,100,0)",
                merchantId, warehouseId, sku1, merchantId, warehouseId, sku2);
        OperationLogService logs = new OperationLogService(jdbc);
        AdminWarehouseService warehouse = new AdminWarehouseService(jdbc, tm, logs);
        aftersale = new AdminAftersaleService(jdbc, tm, logs, warehouse);
        restock = new AdminRefundRestockService(jdbc, tm, warehouse, logs);
    }

    private long staffId(String username) {
        return jdbc.queryForObject("SELECT id FROM sys_staff WHERE merchant_id=? AND username=?",
                Long.class, merchantId, username);
    }

    private record OrderFixture(long orderId, String orderNo, long itemId, long paymentId) {}

    /** Shipped single-warehouse order: item 90 (2 x 45) + shipping, paid in full. */
    private OrderFixture shippedOrder(String shippingFee) {
        return shippedOrder(new BigDecimal("90.00"), new BigDecimal(shippingFee), 2, sku1, true);
    }

    private OrderFixture shippedOrder(BigDecimal itemAmount, BigDecimal shippingFee, int qty, long sku,
                                      boolean normalPayment) {
        int n = SEQ.incrementAndGet();
        String orderNo = "V6A" + n;
        BigDecimal payable = itemAmount.add(shippingFee);
        jdbc.update("""
                INSERT INTO sales_order(merchant_id,order_no,customer_id,address_id,warehouse_id,idempotency_key,
                    order_status,payment_status,fulfillment_status,item_amount,discount_amount,shipping_fee,
                    payable_amount,paid_amount,recipient_name_snapshot,recipient_phone_snapshot,address_snapshot,
                    created_at,payment_deadline_at,paid_at)
                VALUES(?,?,?,1,?,?,'SHIPPED','PAID','SHIPPED',?,0,?,?,?,'张三','13800138000','{}',
                    NOW(3),DATE_ADD(NOW(3),INTERVAL 1 DAY),NOW(3))
                """, merchantId, orderNo, customerId, warehouseId, "v6a-order-" + n,
                itemAmount, shippingFee, payable, payable);
        long orderId = jdbc.queryForObject("SELECT id FROM sales_order WHERE merchant_id=? AND order_no=?",
                Long.class, merchantId, orderNo);
        BigDecimal unit = itemAmount.divide(BigDecimal.valueOf(qty), 2, java.math.RoundingMode.HALF_UP);
        jdbc.update("""
                INSERT INTO sales_order_item(merchant_id,order_id,product_id,sku_id,product_name_snapshot,
                    style_code_snapshot,sku_code_snapshot,specification_snapshot,unit_price,quantity,line_amount,
                    price_source_snapshot,price_quote_snapshot)
                VALUES(?,?,?,?, 'V6A商品','V6A-STYLE','V6A-SKU','{}',?,?,?,'BASE','{}')
                """, merchantId, orderId, productId, sku, unit, qty, itemAmount);
        long itemId = jdbc.queryForObject("SELECT id FROM sales_order_item WHERE merchant_id=? AND order_id=?",
                Long.class, merchantId, orderId);
        jdbc.update("""
                INSERT INTO sales_order_item_reservation(merchant_id,order_id,order_item_id,warehouse_id,sku_id,quantity,status)
                VALUES(?,?,?,?,?,?,'DEDUCTED')
                """, merchantId, orderId, itemId, warehouseId, sku, qty);
        jdbc.update("UPDATE inventory SET on_hand_qty=on_hand_qty-? WHERE merchant_id=? AND warehouse_id=? AND sku_id=?",
                qty, merchantId, warehouseId, sku);
        jdbc.update("""
                INSERT INTO inventory_txn(merchant_id,warehouse_id,sku_id,txn_type,on_hand_delta,reserved_delta,
                    reference_type,reference_id,remark)
                VALUES(?,?,?,'DEDUCT',?,?,'SALES_ORDER',?,'发货扣减')
                """, merchantId, warehouseId, sku, -qty, -qty, orderId);
        jdbc.update("""
                INSERT INTO shipping_task(merchant_id,order_id,warehouse_id,status,carrier_code,tracking_no,created_by,shipped_by,shipped_at)
                VALUES(?,?,?,'SHIPPED','zhongtong',?,?,?,NOW(3))
                """, merchantId, orderId, warehouseId, "ZT" + n, staff1, staff1);
        long paymentId = 0;
        if (normalPayment) {
            jdbc.update("""
                    INSERT INTO payment_transaction(merchant_id,order_id,customer_id,payment_channel,attempt_no,
                        out_trade_no,transaction_id,amount,currency,status,success_time)
                    VALUES(?,?,?,'WECHAT',1,?,?,?,'CNY','SUCCESS',NOW(3))
                    """, merchantId, orderId, customerId, "V6ATRADE" + n, "4200000000000000000000000" + n, payable);
            paymentId = jdbc.queryForObject("SELECT id FROM payment_transaction WHERE merchant_id=? AND order_id=?",
                    Long.class, merchantId, orderId);
        }
        return new OrderFixture(orderId, orderNo, itemId, paymentId);
    }

    private long onHand(long sku) {
        return jdbc.queryForObject("SELECT on_hand_qty FROM inventory WHERE merchant_id=? AND warehouse_id=? AND sku_id=?",
                Long.class, merchantId, warehouseId, sku);
    }

    private void insertRefund(long paymentId, String amount, String status, int superseded) {
        int n = SEQ.incrementAndGet();
        jdbc.update("""
                INSERT INTO payment_refund(merchant_id,payment_id,operator_id,idempotency_key,out_refund_no,amount,reason,status,superseded)
                VALUES(?,?,?,? ,?,?, '历史退款',?,?)
                """, merchantId, paymentId, staff1, "v6a-refund-" + n,
                String.format("%032d", n), new BigDecimal(amount), status, superseded);
    }

    private long manualCount(long orderId) {
        return jdbc.queryForObject(
                "SELECT COUNT(*) FROM aftersale_manual_review WHERE merchant_id=? AND order_id=? AND status='PENDING'",
                Long.class, merchantId, orderId);
    }

    /** Refusal/intercept case through inspection + finance approval; refund marked SUCCESS. */
    private long approvedSystemCase(OrderFixture o, String source, String disposition) {
        Long caseId = aftersale.createSystemReturnCase(merchantId, o.orderId(), source, "zhongtong",
                "ZTRET" + o.orderId(), source + "退回");
        assertNotNull(caseId, "system case should be created");
        aftersale.inspect(merchantId, caseId, staff1, disposition, true, "整单实物已收到");
        var approved = aftersale.approve(merchantId, caseId, staff2, "资金审批");
        if (approved.refundNo() != null) {
            jdbc.update("UPDATE payment_refund SET status='SUCCESS' WHERE merchant_id=? AND out_refund_no=?",
                    merchantId, approved.refundNo());
        }
        jdbc.update("""
                UPDATE share_payment_refund SET status='SUCCESS'
                WHERE merchant_id=? AND aftersale_case_id=? AND refund_type='AFTERSALE' AND superseded=0
                """, merchantId, caseId);
        return caseId;
    }

    // V6-01: refusal deducts the 10 shipping fee (refund 90 of 100 paid);
    // sellable whole-order restock must not demand the full 100.
    @Test
    void refusalSellableRestockAfterShippingDeduction() {
        OrderFixture o = shippedOrder("10.00");
        long before = onHand(sku1);
        approvedSystemCase(o, "REFUSAL", "SELLABLE");
        var submitted = restock.submit(merchantId, staff3,
                new AdminRefundRestockService.Command(o.orderNo(), "v6a-restock-refusal-01", "拒收退回可售", true));
        var reviewed = restock.review(merchantId, submitted.id(), staff1, true, true, "复核可售");
        assertEquals("APPROVED", reviewed.status());
        assertEquals(before + 2, onHand(sku1));
        assertEquals("REFUNDED", jdbc.queryForObject(
                "SELECT order_status FROM sales_order WHERE merchant_id=? AND id=?",
                String.class, merchantId, o.orderId()));
    }

    // V6-01: quarantine close after a shipping-deducted refusal refund;
    // sellable stock must not increase and the inspector cannot self-close.
    @Test
    void refusalQuarantineCloseAfterShippingDeduction() {
        OrderFixture o = shippedOrder("10.00");
        long before = onHand(sku1);
        long caseId = approvedSystemCase(o, "REFUSAL", "QUARANTINE");
        BusinessException self = assertThrows(BusinessException.class,
                () -> aftersale.closeQuarantine(merchantId, caseId, staff1));
        assertEquals("AFTERSALE_SELF_REVIEW", self.getCode());
        aftersale.closeQuarantine(merchantId, caseId, staff3);
        assertEquals("REFUNDED", jdbc.queryForObject(
                "SELECT order_status FROM sales_order WHERE merchant_id=? AND id=?",
                String.class, merchantId, o.orderId()));
        assertEquals(before, onHand(sku1), "quarantine must not add sellable stock");
        assertEquals(0L, jdbc.queryForObject("""
                SELECT COUNT(*) FROM inventory_txn WHERE merchant_id=? AND txn_type='REFUND_RESTOCK'
                """, Long.class, merchantId));
    }

    // V6-01 controls: intercept full refund and zero-shipping refusal restock.
    @Test
    void interceptFullAndZeroShippingRefusalRestock() {
        OrderFixture intercept = shippedOrder("10.00");
        approvedSystemCase(intercept, "INTERCEPT", "SELLABLE");
        var s1 = restock.submit(merchantId, staff3,
                new AdminRefundRestockService.Command(intercept.orderNo(), "v6a-restock-intercept", "拦截退回可售", true));
        assertEquals("APPROVED", restock.review(merchantId, s1.id(), staff1, true, true, "复核").status());

        OrderFixture freeShip = shippedOrder("0.00");
        approvedSystemCase(freeShip, "REFUSAL", "SELLABLE");
        var s2 = restock.submit(merchantId, staff3,
                new AdminRefundRestockService.Command(freeShip.orderNo(), "v6a-restock-freeship", "拒收退回可售", true));
        assertEquals("APPROVED", restock.review(merchantId, s2.id(), staff1, true, true, "复核").status());
    }

    // V6-01 anti-relaxation: a consumer return case refunded only 90 of 100
    // (no refusal source) must still be blocked from whole-order restock.
    @Test
    void consumerCaseShortRefundStillBlockedFromRestock() {
        OrderFixture o = shippedOrder("10.00");
        jdbc.update("""
                INSERT INTO aftersale_case(merchant_id,order_id,customer_id,case_type,status,reason,amount,
                    reviewed_by,inspected_by,disposition,finance_by,source)
                VALUES(?,?,?,'RETURN_REFUND','APPROVED','消费者退货',90.00,?,?,'SELLABLE',?,'CONSUMER')
                """, merchantId, o.orderId(), customerId, staff1, staff1, staff2);
        insertRefund(o.paymentId(), "90.00", "SUCCESS", 0);
        // Link the refund to the case so the case refund reads SUCCESS.
        jdbc.update("""
                UPDATE aftersale_case c JOIN payment_refund r ON r.merchant_id=c.merchant_id
                SET c.refund_no=r.out_refund_no, c.refund_channel='PAYMENT'
                WHERE c.merchant_id=? AND c.order_id=? AND r.payment_id=?
                """, merchantId, o.orderId(), o.paymentId());
        BusinessException ex = assertThrows(BusinessException.class, () -> restock.submit(merchantId, staff3,
                new AdminRefundRestockService.Command(o.orderNo(), "v6a-restock-consumer90", "退回可售", true)));
        assertEquals("RESTOCK_REFUND", ex.getCode());
        assertEquals(0L, jdbc.queryForObject(
                "SELECT COUNT(*) FROM refund_restock WHERE merchant_id=? AND order_id=?",
                Long.class, merchantId, o.orderId()), "failed first submit must not occupy the restock key");
    }

    // V6-01 share channel: gross 110, price-difference refund 10 (separate),
    // refusal aftersale refund 90 via share legs; restock must pass.
    @Test
    void shareRefusalRestockWithPriceDifferenceRefund() {
        OrderFixture o = shippedOrder(new BigDecimal("90.00"), new BigDecimal("10.00"), 2, sku1, false);
        int n = SEQ.incrementAndGet();
        jdbc.update("INSERT INTO share_link(merchant_id,product_id,share_code,status) VALUES(?,?,?,'ENABLED')",
                merchantId, productId, "V6ASHARE" + n);
        long linkId = jdbc.queryForObject("SELECT id FROM share_link WHERE merchant_id=?", Long.class, merchantId);
        jdbc.update("""
                INSERT INTO share_order(merchant_id,share_link_id,customer_id,product_id,sku_id,quantity,
                    amount_input,amount_approved,freight,address_snapshot,status,idempotency_key,sales_order_id,sales_order_no)
                VALUES(?,?,?,?,?,2,110.00,90.00,10.00,'{}','PAID',?,?,?)
                """, merchantId, linkId, customerId, productId, sku1, "v6a-share-" + n, o.orderId(), o.orderNo());
        long shareOrderId = jdbc.queryForObject("SELECT id FROM share_order WHERE merchant_id=?", Long.class, merchantId);
        jdbc.update("""
                INSERT INTO share_payment_transaction(merchant_id,share_order_id,customer_id,purpose,attempt_no,
                    out_trade_no,transaction_id,amount,currency,payment_channel,status,success_time)
                VALUES(?,?,?,'INITIAL',1,?,?,110.00,'CNY','WECHAT','SUCCESS',NOW(3))
                """, merchantId, shareOrderId, customerId, "V6ASHARETRADE" + n, "420000000000000000000001" + n);
        long legId = jdbc.queryForObject("SELECT id FROM share_payment_transaction WHERE merchant_id=?",
                Long.class, merchantId);
        jdbc.update("""
                INSERT INTO share_payment_refund(merchant_id,share_order_id,share_payment_id,out_refund_no,
                    amount,reason,refund_type,status)
                VALUES(?,?,?,?,10.00,'退差','PRICE_DIFF','SUCCESS')
                """, merchantId, shareOrderId, legId, String.format("%032d", 900000 + n));
        long before = onHand(sku1);
        approvedSystemCase(o, "REFUSAL", "SELLABLE");
        var submitted = restock.submit(merchantId, staff3,
                new AdminRefundRestockService.Command(o.orderNo(), "v6a-restock-share-refusal", "拒收退回可售", true));
        assertEquals("APPROVED", restock.review(merchantId, submitted.id(), staff1, true, true, "复核").status());
        assertEquals(before + 2, onHand(sku1));
    }

    // V6-02 + freight composition: historical successful partial refund 30,
    // refusal would need a remainder whose shipping composition is undecided
    // (70 vs 60) -> manual review record, no stuck whole-order case.
    @Test
    void historicalPartialRefundRoutesToManualReview() {
        OrderFixture o = shippedOrder("10.00");
        insertRefund(o.paymentId(), "30.00", "SUCCESS", 0);
        Long caseId = aftersale.createSystemReturnCase(merchantId, o.orderId(), "REFUSAL",
                "zhongtong", "ZTRET-HIST", "消费者拒收");
        assertNull(caseId, "must not create a whole-order case that inspection will reject");
        assertEquals(0L, jdbc.queryForObject(
                "SELECT COUNT(*) FROM aftersale_case WHERE merchant_id=? AND order_id=?",
                Long.class, merchantId, o.orderId()));
        assertEquals(1L, manualCount(o.orderId()));
        // Callback redelivery: still one traceable manual record, no case.
        assertNull(aftersale.createSystemReturnCase(merchantId, o.orderId(), "REFUSAL",
                "zhongtong", "ZTRET-HIST", "消费者拒收"));
        assertEquals(1L, manualCount(o.orderId()));
    }

    // V6-02: in-flight historical refund also routes to manual (composition
    // and final outcome unknown), for intercept as well as refusal.
    @Test
    void historicalInFlightRefundRoutesToManualReview() {
        OrderFixture o = shippedOrder("10.00");
        insertRefund(o.paymentId(), "30.00", "PROCESSING", 0);
        assertNull(aftersale.createSystemReturnCase(merchantId, o.orderId(), "INTERCEPT",
                "zhongtong", "ZTRET-INFLIGHT", "拦截退回"));
        assertEquals(0L, jdbc.queryForObject(
                "SELECT COUNT(*) FROM aftersale_case WHERE merchant_id=? AND order_id=?",
                Long.class, merchantId, o.orderId()));
        assertEquals(1L, manualCount(o.orderId()));
    }

    // V6-02 legacy stock: a pre-fix RETURN_SENT system case with a historical
    // refund is stuck at inspection; staff can audited-reject it to free the
    // active slot, and re-creation routes to manual instead of re-sticking.
    @Test
    void legacyStuckSystemCaseCanBeRejectedByStaff() {
        OrderFixture o = shippedOrder("10.00");
        insertRefund(o.paymentId(), "30.00", "SUCCESS", 0);
        jdbc.update("""
                INSERT INTO aftersale_case(merchant_id,order_id,customer_id,case_type,status,reason,amount,
                    reviewed_by,review_note,return_instruction,return_carrier,return_tracking,source)
                VALUES(?,?,?,'RETURN_REFUND','RETURN_SENT','消费者拒收',70.00,0,'系统自动受理','等待验收','zhongtong','ZTLEGACY','REFUSAL')
                """, merchantId, o.orderId(), customerId);
        long caseId = jdbc.queryForObject("SELECT id FROM aftersale_case WHERE merchant_id=? AND order_id=?",
                Long.class, merchantId, o.orderId());
        assertThrows(BusinessException.class,
                () -> aftersale.inspect(merchantId, caseId, staff1, "SELLABLE", true, "验收"));
        var rejected = aftersale.review(merchantId, caseId, staff1, false, "历史部分退款，人工核实后关闭系统单", null);
        assertEquals("REJECTED", rejected.status());
        assertNull(aftersale.createSystemReturnCase(merchantId, o.orderId(), "REFUSAL",
                "zhongtong", "ZTLEGACY", "消费者拒收"));
        assertEquals(1L, manualCount(o.orderId()));
        assertEquals(0L, jdbc.queryForObject("""
                SELECT COUNT(*) FROM aftersale_case WHERE merchant_id=? AND order_id=? AND active_order_id IS NOT NULL
                """, Long.class, merchantId, o.orderId()));
    }

    // V6-19: 1 of 2 already restocked by a partial return; whole-order
    // restock may only bring back the remaining 1 (cumulative <= deducted).
    @Test
    void cumulativeRestockNetsPriorPartialRestock() {
        OrderFixture o = shippedOrder("10.00");
        jdbc.update("""
                INSERT INTO aftersale_case(merchant_id,order_id,customer_id,case_type,status,reason,amount,source)
                VALUES(?,?,?,'PARTIAL_REFUND','APPROVED','部分退货',45.00,'CONSUMER')
                """, merchantId, o.orderId(), customerId);
        long partialCaseId = jdbc.queryForObject(
                "SELECT id FROM aftersale_case WHERE merchant_id=? AND order_id=? AND case_type='PARTIAL_REFUND'",
                Long.class, merchantId, o.orderId());
        jdbc.update("UPDATE inventory SET on_hand_qty=on_hand_qty+1 WHERE merchant_id=? AND warehouse_id=? AND sku_id=?",
                merchantId, warehouseId, sku1);
        jdbc.update("""
                INSERT INTO inventory_txn(merchant_id,warehouse_id,sku_id,txn_type,on_hand_delta,reserved_delta,
                    reference_type,reference_id,remark)
                VALUES(?,?,?,'REFUND_RESTOCK',1,0,'AFTERSALE_CASE',?,'部分退货可售回原仓')
                """, merchantId, warehouseId, sku1, partialCaseId);
        long before = onHand(sku1);
        approvedSystemCase(o, "INTERCEPT", "SELLABLE");
        var submitted = restock.submit(merchantId, staff3,
                new AdminRefundRestockService.Command(o.orderNo(), "v6a-restock-cumulative", "整单退回可售", true));
        assertEquals("APPROVED", restock.review(merchantId, submitted.id(), staff1, true, true, "复核").status());
        assertEquals(before + 1, onHand(sku1), "cumulative restock must not exceed the deducted quantity");
    }

    // V6-19: already restocked more than deducted -> blocked, and the failed
    // first submit leaves no row so the same request key can be reused.
    @Test
    void overRestockedHistoryBlocksAndKeyStaysReusable() {
        OrderFixture o = shippedOrder("10.00");
        jdbc.update("""
                INSERT INTO aftersale_case(merchant_id,order_id,customer_id,case_type,status,reason,amount,source)
                VALUES(?,?,?,'PARTIAL_REFUND','APPROVED','部分退货',45.00,'CONSUMER')
                """, merchantId, o.orderId(), customerId);
        long partialCaseId = jdbc.queryForObject(
                "SELECT id FROM aftersale_case WHERE merchant_id=? AND order_id=? AND case_type='PARTIAL_REFUND'",
                Long.class, merchantId, o.orderId());
        jdbc.update("""
                INSERT INTO inventory_txn(merchant_id,warehouse_id,sku_id,txn_type,on_hand_delta,reserved_delta,
                    reference_type,reference_id,remark)
                VALUES(?,?,?,'REFUND_RESTOCK',3,0,'AFTERSALE_CASE',?,'异常多回库')
                """, merchantId, warehouseId, sku1, partialCaseId);
        approvedSystemCase(o, "INTERCEPT", "SELLABLE");
        assertThrows(BusinessException.class, () -> restock.submit(merchantId, staff3,
                new AdminRefundRestockService.Command(o.orderNo(), "v6a-restock-over-key", "整单退回可售", true)));
        assertEquals(0L, jdbc.queryForObject(
                "SELECT COUNT(*) FROM refund_restock WHERE merchant_id=? AND order_id=?",
                Long.class, merchantId, o.orderId()));
        // Manual correction of the bogus flow, then the same key succeeds.
        jdbc.update("DELETE FROM inventory_txn WHERE merchant_id=? AND reference_type='AFTERSALE_CASE' AND reference_id=?",
                merchantId, partialCaseId);
        var submitted = restock.submit(merchantId, staff3,
                new AdminRefundRestockService.Command(o.orderNo(), "v6a-restock-over-key", "整单退回可售", true));
        assertEquals("PENDING", submitted.status());
    }

    // V6-19: concurrent duplicate approvals restock exactly once; concurrent
    // submits with different keys create exactly one restock row.
    @Test
    void concurrentRestockSubmitAndApproveOnce() throws Exception {
        OrderFixture o = shippedOrder("10.00");
        approvedSystemCase(o, "INTERCEPT", "SELLABLE");
        long before = onHand(sku1);
        var pool = Executors.newFixedThreadPool(4);
        try {
            CountDownLatch gate = new CountDownLatch(1);
            Callable<String> submitA = () -> {
                gate.await();
                try {
                    return "OK:" + restock.submit(merchantId, staff3, new AdminRefundRestockService.Command(
                            o.orderNo(), "v6a-restock-conc-a", "整单退回可售", true)).id();
                } catch (BusinessException ex) {
                    return "ERR:" + ex.getCode();
                }
            };
            Callable<String> submitB = () -> {
                gate.await();
                try {
                    return "OK:" + restock.submit(merchantId, staff3, new AdminRefundRestockService.Command(
                            o.orderNo(), "v6a-restock-conc-b", "整单退回可售", true)).id();
                } catch (BusinessException ex) {
                    return "ERR:" + ex.getCode();
                }
            };
            Future<String> fa = pool.submit(submitA);
            Future<String> fb = pool.submit(submitB);
            gate.countDown();
            List<String> submits = List.of(fa.get(30, TimeUnit.SECONDS), fb.get(30, TimeUnit.SECONDS));
            assertEquals(1, submits.stream().filter(s -> s.startsWith("OK:")).count(), submits.toString());
            long restockId = jdbc.queryForObject(
                    "SELECT id FROM refund_restock WHERE merchant_id=? AND order_id=?", Long.class, merchantId, o.orderId());

            CountDownLatch gate2 = new CountDownLatch(1);
            Callable<String> approve2 = () -> {
                gate2.await();
                try {
                    return "OK:" + restock.review(merchantId, restockId, staff2, true, true, "复核").status();
                } catch (BusinessException ex) {
                    return "ERR:" + ex.getCode();
                }
            };
            Callable<String> approve1 = () -> {
                gate2.await();
                try {
                    return "OK:" + restock.review(merchantId, restockId, staff1, true, true, "复核").status();
                } catch (BusinessException ex) {
                    return "ERR:" + ex.getCode();
                }
            };
            Future<String> f2 = pool.submit(approve2);
            Future<String> f1 = pool.submit(approve1);
            gate2.countDown();
            List<String> approvals = List.of(f2.get(30, TimeUnit.SECONDS), f1.get(30, TimeUnit.SECONDS));
            assertEquals(1, approvals.stream().filter(s -> s.startsWith("OK:")).count(), approvals.toString());
        } finally {
            pool.shutdownNow();
        }
        assertEquals(before + 2, onHand(sku1), "stock restored exactly once");
    }

    // V6-13: two partial returns claiming SKUs in opposite line order,
    // approved concurrently; both must complete (global warehouse/SKU lock
    // order) with exact stock. Repeated rounds.
    @Test
    void concurrentPartialReturnsOppositeSkuOrder() throws Exception {
        for (int round = 0; round < 2; round++) {
            long caseA = partialReturnCase(List.of(sku1, sku2));
            long caseB = partialReturnCase(List.of(sku2, sku1));
            long before1 = onHand(sku1);
            long before2 = onHand(sku2);
            var pool = Executors.newFixedThreadPool(2);
            try {
                CountDownLatch gate = new CountDownLatch(1);
                Callable<String> a = () -> {
                    gate.await();
                    return aftersale.approve(merchantId, caseA, staff2, "资金审批").status();
                };
                Callable<String> b = () -> {
                    gate.await();
                    return aftersale.approve(merchantId, caseB, staff3, "资金审批").status();
                };
                Future<String> fa = pool.submit(a);
                Future<String> fb = pool.submit(b);
                gate.countDown();
                assertEquals("APPROVED", fa.get(30, TimeUnit.SECONDS));
                assertEquals("APPROVED", fb.get(30, TimeUnit.SECONDS));
            } finally {
                pool.shutdownNow();
            }
            assertEquals(before1 + 2, onHand(sku1));
            assertEquals(before2 + 2, onHand(sku2));
        }
    }

    /** Signed order with both SKUs, partial return inspected sellable, awaiting finance approval. */
    private long partialReturnCase(List<Long> skuOrder) {
        int n = SEQ.incrementAndGet();
        String orderNo = "V6AP" + n;
        jdbc.update("""
                INSERT INTO sales_order(merchant_id,order_no,customer_id,address_id,warehouse_id,idempotency_key,
                    order_status,payment_status,fulfillment_status,item_amount,discount_amount,shipping_fee,
                    payable_amount,paid_amount,recipient_name_snapshot,recipient_phone_snapshot,address_snapshot,
                    created_at,payment_deadline_at,paid_at,completed_at)
                VALUES(?,?,?,1,?,?,'COMPLETED','PAID','SIGNED',90.00,0,10.00,100.00,100.00,
                    '张三','13800138000','{}',NOW(3),DATE_ADD(NOW(3),INTERVAL 1 DAY),NOW(3),NOW(3))
                """, merchantId, orderNo, customerId, warehouseId, "v6a-partial-order-" + n);
        long orderId = jdbc.queryForObject("SELECT id FROM sales_order WHERE merchant_id=? AND order_no=?",
                Long.class, merchantId, orderNo);
        java.util.Map<Long, Long> itemBySku = new java.util.HashMap<>();
        for (long sku : List.of(sku1, sku2)) {
            jdbc.update("""
                    INSERT INTO sales_order_item(merchant_id,order_id,product_id,sku_id,product_name_snapshot,
                        style_code_snapshot,sku_code_snapshot,specification_snapshot,unit_price,quantity,line_amount,
                        price_source_snapshot,price_quote_snapshot)
                    VALUES(?,?,?,?, 'V6A商品','V6A-STYLE','V6A-SKU','{}',45.00,1,45.00,'BASE','{}')
                    """, merchantId, orderId, productId, sku);
            long itemId = jdbc.queryForObject(
                    "SELECT id FROM sales_order_item WHERE merchant_id=? AND order_id=? AND sku_id=?",
                    Long.class, merchantId, orderId, sku);
            itemBySku.put(sku, itemId);
            jdbc.update("""
                    INSERT INTO sales_order_item_reservation(merchant_id,order_id,order_item_id,warehouse_id,sku_id,quantity,status)
                    VALUES(?,?,?,?,?,1,'DEDUCTED')
                    """, merchantId, orderId, itemId, warehouseId, sku);
            jdbc.update("UPDATE inventory SET on_hand_qty=on_hand_qty-1 WHERE merchant_id=? AND warehouse_id=? AND sku_id=?",
                    merchantId, warehouseId, sku);
        }
        jdbc.update("""
                INSERT INTO inventory_txn(merchant_id,warehouse_id,sku_id,txn_type,on_hand_delta,reserved_delta,
                    reference_type,reference_id,remark)
                VALUES(?,?,?,'DEDUCT',-1,-1,'SALES_ORDER',?,'发货扣减'),(?,?,?,'DEDUCT',-1,-1,'SALES_ORDER',?,'发货扣减')
                """, merchantId, warehouseId, sku1, orderId, merchantId, warehouseId, sku2, orderId);
        jdbc.update("""
                INSERT INTO shipping_task(merchant_id,order_id,warehouse_id,status,carrier_code,tracking_no,created_by,shipped_by,shipped_at)
                VALUES(?,?,?,'SHIPPED','zhongtong',?,?,?,NOW(3))
                """, merchantId, orderId, warehouseId, "ZTP" + n, staff1, staff1);
        jdbc.update("""
                INSERT INTO payment_transaction(merchant_id,order_id,customer_id,payment_channel,attempt_no,
                    out_trade_no,transaction_id,amount,currency,status,success_time)
                VALUES(?,?,?,'WECHAT',1,?,?,100.00,'CNY','SUCCESS',NOW(3))
                """, merchantId, orderId, customerId, "V6APTRADE" + n, "420000000000000000000002" + n);
        var items = skuOrder.stream()
                .map(sku -> new AdminAftersaleService.ItemQty(itemBySku.get(sku), 1)).toList();
        var submitted = aftersale.submitPartialItems(principal, orderNo, "退两件", items);
        aftersale.review(merchantId, submitted.id(), staff1, true, "同意退货", "寄回主仓");
        aftersale.sendReturn(principal, orderNo, submitted.id(), "SF", "RETURN" + n);
        var inspections = skuOrder.stream()
                .map(sku -> new AdminAftersaleService.ItemInspection(itemBySku.get(sku), 1, 1, 0)).toList();
        aftersale.inspectItems(merchantId, submitted.id(), staff1, inspections, "实收两件可售");
        return submitted.id();
    }

    // V6-22: intercept success while another type of active case exists must
    // not be reported as linked to that case; it leaves a manual record.
    @Test
    void interceptWithOtherActiveCaseLeavesManualRecord() {
        OrderFixture o = shippedOrder("10.00");
        jdbc.update("""
                INSERT INTO aftersale_case(merchant_id,order_id,customer_id,case_type,status,reason,amount,source)
                VALUES(?,?,?,'PARTIAL_REFUND','PENDING','部分退款申请',45.00,'CONSUMER')
                """, merchantId, o.orderId(), customerId);
        long taskId = jdbc.queryForObject("SELECT id FROM shipping_task WHERE merchant_id=? AND order_id=?",
                Long.class, merchantId, o.orderId());
        jdbc.update("""
                INSERT INTO logistics_waybill(merchant_id,task_id,provider,provider_order_no,carrier_code,tracking_no,status,created_by)
                VALUES(?,?,'EXTERNAL',?,'zhongtong','ZTINT22','ACTIVE',?)
                """, merchantId, taskId, o.orderNo(), staff1);
        long waybillId = jdbc.queryForObject("SELECT id FROM logistics_waybill WHERE merchant_id=? AND task_id=?",
                Long.class, merchantId, taskId);
        jdbc.update("""
                INSERT INTO kuaidi100_intercept_order(merchant_id,waybill_id,order_no,carrier_code,tracking_no,
                    intercept_type,status,return_tracking_no,created_by)
                VALUES(?,?,?,'zhongtong','ZTINT22','RETURN_SEND_ADDR','SUCCESS','ZTINT22',?)
                """, merchantId, waybillId, o.orderNo(), staff1);
        Kuaidi100InterceptService intercept = new Kuaidi100InterceptService(jdbc, tm, null, null,
                new ObjectMapper(), "v6a", "", "", aftersale);
        var view = intercept.interceptStatus(merchantId, waybillId);
        assertEquals("SUCCESS", view.status());
        assertEquals(0L, jdbc.queryForObject("""
                SELECT COUNT(*) FROM aftersale_case WHERE merchant_id=? AND order_id=? AND source='INTERCEPT'
                """, Long.class, merchantId, o.orderId()), "intercept return must not silently reuse the partial case");
        assertEquals(1L, manualCount(o.orderId()));
    }

    private long seedInterceptSuccess(OrderFixture o, String tracking) {
        long taskId = jdbc.queryForObject("SELECT id FROM shipping_task WHERE merchant_id=? AND order_id=?",
                Long.class, merchantId, o.orderId());
        jdbc.update("""
                INSERT INTO logistics_waybill(merchant_id,task_id,provider,provider_order_no,carrier_code,tracking_no,status,created_by)
                VALUES(?,?,'EXTERNAL',?,'zhongtong',?,'ACTIVE',?)
                """, merchantId, taskId, o.orderNo(), tracking, staff1);
        long waybillId = jdbc.queryForObject("SELECT id FROM logistics_waybill WHERE merchant_id=? AND task_id=?",
                Long.class, merchantId, taskId);
        jdbc.update("""
                INSERT INTO kuaidi100_intercept_order(merchant_id,waybill_id,order_no,carrier_code,tracking_no,
                    intercept_type,status,return_tracking_no,created_by,updated_at)
                VALUES(?,?,?,'zhongtong',?,'RETURN_SEND_ADDR','SUCCESS',?,?,DATE_SUB(NOW(3),INTERVAL 5 MINUTE))
                """, merchantId, waybillId, o.orderNo(), tracking, tracking, staff1);
        return waybillId;
    }

    private Kuaidi100InterceptService interceptService() {
        return new Kuaidi100InterceptService(jdbc, tm, null, null,
                new ObjectMapper(), "v6a", "", "", aftersale);
    }

    // V6-22: callback linkage never landed and nobody polls afterwards;
    // the retry sweep still creates the intercept return case.
    @Test
    void interceptLinkageRetryWithoutPoll() {
        OrderFixture o = shippedOrder("10.00");
        seedInterceptSuccess(o, "ZTINT-RETRY");
        assertEquals(0L, jdbc.queryForObject(
                "SELECT COUNT(*) FROM aftersale_case WHERE merchant_id=? AND order_id=?",
                Long.class, merchantId, o.orderId()));
        assertEquals(1, interceptService().retryInterceptReturnLinkage());
        var row = jdbc.queryForMap("""
                SELECT case_type,status,source,amount FROM aftersale_case
                WHERE merchant_id=? AND order_id=?
                """, merchantId, o.orderId());
        assertEquals("RETURN_REFUND", row.get("case_type"));
        assertEquals("RETURN_SENT", row.get("status"));
        assertEquals("INTERCEPT", row.get("source"));
        assertEquals(0, new BigDecimal("100.00").compareTo((BigDecimal) row.get("amount")));
        // Idempotent: a second sweep creates nothing new.
        assertEquals(0, interceptService().retryInterceptReturnLinkage());
        assertEquals(1L, jdbc.queryForObject(
                "SELECT COUNT(*) FROM aftersale_case WHERE merchant_id=? AND order_id=?",
                Long.class, merchantId, o.orderId()));
    }

    // V6-22: other active case at intercept time -> manual record; once that
    // case is rejected, the retry sweep creates the intercept case and
    // closes the manual record.
    @Test
    void interceptRetryAfterOtherActiveCaseFinishes() {
        OrderFixture o = shippedOrder("10.00");
        jdbc.update("""
                INSERT INTO aftersale_case(merchant_id,order_id,customer_id,case_type,status,reason,amount,source)
                VALUES(?,?,?,'PARTIAL_REFUND','PENDING','部分退款申请',45.00,'CONSUMER')
                """, merchantId, o.orderId(), customerId);
        long partialCaseId = jdbc.queryForObject(
                "SELECT id FROM aftersale_case WHERE merchant_id=? AND order_id=?",
                Long.class, merchantId, o.orderId());
        seedInterceptSuccess(o, "ZTINT-RETRY2");
        assertEquals(0, interceptService().retryInterceptReturnLinkage());
        assertEquals(1L, manualCount(o.orderId()));
        aftersale.review(merchantId, partialCaseId, staff1, false, "部分退款不成立", null);
        assertEquals(1, interceptService().retryInterceptReturnLinkage());
        assertEquals(1L, jdbc.queryForObject("""
                SELECT COUNT(*) FROM aftersale_case
                WHERE merchant_id=? AND order_id=? AND source='INTERCEPT' AND status='RETURN_SENT'
                """, Long.class, merchantId, o.orderId()));
        assertEquals(0L, manualCount(o.orderId()), "manual record closed after linkage");
    }

    // V6-01/02 guard: refund still in flight (not SUCCESS) blocks restock;
    // a superseded abnormal attempt does not.
    @Test
    void inFlightRefundBlocksRestockSupersededDoesNot() {
        OrderFixture o = shippedOrder("10.00");
        Long caseId = aftersale.createSystemReturnCase(merchantId, o.orderId(), "REFUSAL",
                "zhongtong", "ZTRET-FLIGHT", "拒收退回");
        assertNotNull(caseId);
        aftersale.inspect(merchantId, caseId, staff1, "SELLABLE", true, "验收可售");
        var approved = aftersale.approve(merchantId, caseId, staff2, "资金审批");
        jdbc.update("UPDATE payment_refund SET status='PROCESSING' WHERE merchant_id=? AND out_refund_no=?",
                merchantId, approved.refundNo());
        assertThrows(BusinessException.class, () -> restock.submit(merchantId, staff3,
                new AdminRefundRestockService.Command(o.orderNo(), "v6a-restock-inflight", "退回可售", true)));
        jdbc.update("UPDATE payment_refund SET status='SUCCESS' WHERE merchant_id=? AND out_refund_no=?",
                merchantId, approved.refundNo());
        insertRefund(o.paymentId(), "90.00", "ABNORMAL", 1);
        var submitted = restock.submit(merchantId, staff3,
                new AdminRefundRestockService.Command(o.orderNo(), "v6a-restock-inflight", "退回可售", true));
        assertEquals("PENDING", submitted.status());
    }
}
