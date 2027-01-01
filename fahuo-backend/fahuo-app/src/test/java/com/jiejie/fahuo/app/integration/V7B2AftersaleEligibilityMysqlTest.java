package com.jiejie.fahuo.app.integration;

import com.jiejie.fahuo.app.service.AdminAftersaleService;
import com.jiejie.fahuo.app.service.AdminWarehouseService;
import com.jiejie.fahuo.auth.model.ConsumerPrincipal;
import com.jiejie.fahuo.system.service.OperationLogService;
import org.flywaydb.core.Flyway;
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
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * V7 batch 2 (015/016/025): server-computed aftersale eligibility and
 * canSendReturn. The client must never guess return registration from
 * case type alone, an APPROVED per-line partial refund must free the
 * active slot with the remaining quota visible, and a signed order past
 * the return window must be blocked before the user fills in a reason.
 * Read-only gate: submit paths keep re-validating every rule.
 */
@Testcontainers
class V7B2AftersaleEligibilityMysqlTest {
    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.4")
            .withDatabaseName("fahuo_v7_b2_it")
            .withUsername("test")
            .withPassword("test")
            .withEnv("MYSQL_ROOT_HOST", "%");

    private JdbcTemplate jdbc;
    private AdminAftersaleService aftersale;
    private ConsumerPrincipal principal;
    private long merchantId;
    private long staffId;
    private long customerId;
    private long warehouseId;
    private long productId;
    private long skuId;
    private long sku2Id;
    private final AtomicInteger sequence = new AtomicInteger();

    @BeforeEach
    void setUp() {
        DriverManagerDataSource dataSource = new DriverManagerDataSource(
                MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
        jdbc = new JdbcTemplate(dataSource);
        Flyway.configure().dataSource(dataSource).locations("classpath:db/migration")
                .cleanDisabled(false).load().clean();
        Flyway.configure().dataSource(dataSource).locations("classpath:db/migration")
                .load().migrate();
        DataSourceTransactionManager tm = new DataSourceTransactionManager(dataSource);
        OperationLogService logs = new OperationLogService(jdbc);
        seed();
        aftersale = new AdminAftersaleService(jdbc, tm, logs,
                new AdminWarehouseService(jdbc, tm, logs));
    }

    private void seed() {
        jdbc.update("INSERT INTO sys_merchant(merchant_code,merchant_name,status) VALUES('v7-b2-it','V7B2 测试商家',1)");
        merchantId = jdbc.queryForObject("SELECT id FROM sys_merchant WHERE merchant_code='v7-b2-it'", Long.class);
        jdbc.update("INSERT INTO sys_staff(merchant_id,username,password_hash,display_name,status,failed_login_count,password_changed_at)"
                + " VALUES(?,'v7-b2-admin','test-only-hash','管理员',1,0,NOW(3))", merchantId);
        staffId = jdbc.queryForObject("SELECT id FROM sys_staff WHERE merchant_id=?", Long.class, merchantId);
        jdbc.update("INSERT INTO customer(merchant_id,customer_no,wx_openid,display_name,status)"
                + " VALUES(?,'V7B2-CUSTOMER','v7-b2-openid','V7B2 客户',1)", merchantId);
        customerId = jdbc.queryForObject("SELECT id FROM customer WHERE merchant_id=?", Long.class, merchantId);
        principal = new ConsumerPrincipal(customerId, merchantId, "V7B2 客户");
        jdbc.update("INSERT INTO warehouse(merchant_id,warehouse_code,warehouse_name,status,is_default,sort_order)"
                + " VALUES(?,'V7B2-WH','主仓',1,1,0)", merchantId);
        warehouseId = jdbc.queryForObject("SELECT id FROM warehouse WHERE merchant_id=?", Long.class, merchantId);
        jdbc.update("INSERT INTO product(merchant_id,style_code,product_name,status,deleted,base_price)"
                + " VALUES(?,'V7B2-STYLE','测试鞋',1,0,50.00)", merchantId);
        productId = jdbc.queryForObject("SELECT id FROM product WHERE merchant_id=?", Long.class, merchantId);
        jdbc.update("INSERT INTO product_sku(merchant_id,product_id,sku_code,color_name,size_name,status)"
                + " VALUES(?,?,'V7B2-SKU-40','红','40',1),(?,?,'V7B2-SKU-41','红','41',1)",
                merchantId, productId, merchantId, productId);
        skuId = jdbc.queryForObject("SELECT id FROM product_sku WHERE sku_code='V7B2-SKU-40'", Long.class);
        sku2Id = jdbc.queryForObject("SELECT id FROM product_sku WHERE sku_code='V7B2-SKU-41'", Long.class);
    }

    /** Paid order: 2 x 50.00 + 10.00 shipping = 110.00 payable/paid. */
    private String paidOrder(String orderStatus, String fulfillmentStatus) {
        int n = sequence.incrementAndGet();
        String orderNo = "V7B2" + n;
        jdbc.update("""
                INSERT INTO sales_order(merchant_id,order_no,customer_id,address_id,warehouse_id,idempotency_key,
                  order_status,payment_status,fulfillment_status,item_amount,shipping_fee,payable_amount,paid_amount,
                  recipient_name_snapshot,recipient_phone_snapshot,address_snapshot,created_at,payment_deadline_at,paid_at)
                VALUES(?,?,?,?,?, ?,?,'PAID',?,100.00,10.00,110.00,110.00,'张三','13800138000','{}',
                  NOW(3),DATE_ADD(NOW(3),INTERVAL 1 DAY),NOW(3))
                """, merchantId, orderNo, customerId, 1, warehouseId, "v7-b2-key-" + n,
                orderStatus, fulfillmentStatus);
        long orderId = jdbc.queryForObject("SELECT id FROM sales_order WHERE order_no=?", Long.class, orderNo);
        jdbc.update("""
                INSERT INTO sales_order_item(merchant_id,order_id,product_id,sku_id,product_name_snapshot,
                  style_code_snapshot,sku_code_snapshot,specification_snapshot,unit_price,quantity,line_amount,
                  price_source_snapshot,price_quote_snapshot)
                VALUES(?,?,?,?, '测试鞋','V7B2-STYLE','V7B2-SKU-40','{}',50.00,2,100.00,'SKU_BASE','{}')
                """, merchantId, orderId, productId, skuId);
        jdbc.update("""
                INSERT INTO payment_transaction(merchant_id,order_id,customer_id,payment_channel,attempt_no,
                  out_trade_no,transaction_id,amount,currency,status)
                VALUES(?,?,?,'WECHAT',1,?,?,110.00,'CNY','SUCCESS')
                """, merchantId, orderId, customerId,
                String.format("V7B2T%026d", n), String.format("42000000000000000000000000000%03d", n));
        return orderNo;
    }

    private long orderId(String orderNo) {
        return jdbc.queryForObject("SELECT id FROM sales_order WHERE order_no=?", Long.class, orderNo);
    }

    private long itemId(String orderNo) {
        return jdbc.queryForObject("SELECT id FROM sales_order_item WHERE order_id=?", Long.class, orderId(orderNo));
    }

    @Test
    void shippedOrderEligibilityOpensWholePartialAndExchange() {
        String orderNo = paidOrder("SHIPPED", "SHIPPED");
        var e = aftersale.consumerEligibility(principal, orderNo);
        assertTrue(e.canApply());
        assertTrue(e.canApplyPartial());
        assertTrue(e.canApplyExchange());
        assertEquals(0, new BigDecimal("110.00").compareTo(e.remainingRefundableAmount()));
        assertEquals(1, e.lines().size());
        assertEquals(2, e.lines().get(0).returnableQuantity());
        assertFalse(e.returnWindowExpired());
    }

    @Test
    void unshippedAndPartiallyShippedGatePartialAndExchange() {
        String unshipped = paidOrder("PAID", "UNFULFILLED");
        var e1 = aftersale.consumerEligibility(principal, unshipped);
        assertTrue(e1.canApply(), "whole-order refund-only stays open unshipped");
        assertFalse(e1.canApplyPartial(), "per-line partial is rejected unshipped by the backend");
        assertTrue(e1.canApplyExchange(), "exchange is accepted unshipped");

        String partial = paidOrder("PAID", "PARTIALLY_SHIPPED");
        var e2 = aftersale.consumerEligibility(principal, partial);
        assertFalse(e2.canApplyPartial());
        assertFalse(e2.canApplyExchange(), "exchange is rejected while partially shipped");
        assertNotNull(e2.unshippedAmount());
    }

    @Test
    void approvedPartialFreesSlotAndShowsRemainingQuota() {
        String orderNo = paidOrder("SHIPPED", "SHIPPED");
        var view = aftersale.submitPartialItems(principal, orderNo, "退一件",
                List.of(new AdminAftersaleService.ItemQty(itemId(orderNo), 1)));
        assertTrue(view.hasItems());
        assertFalse(view.canSendReturn(), "not yet accepted by the merchant");
        aftersale.review(merchantId, view.id(), staffId, true, "同意", "寄回主仓");
        var accepted = aftersale.consumerGet(principal, orderNo);
        assertTrue(accepted.canSendReturn(), "shipped per-line partial may register the return");
        aftersale.sendReturn(principal, orderNo, view.id(), "SF", "RETURN12345");
        // Finance approval + successful refund of 50.00 (shipping kept).
        jdbc.update("UPDATE aftersale_case SET status='APPROVED' WHERE id=?", view.id());
        long paymentId = jdbc.queryForObject(
                "SELECT id FROM payment_transaction WHERE order_id=?", Long.class, orderId(orderNo));
        jdbc.update("""
                INSERT INTO payment_refund(merchant_id,payment_id,operator_id,idempotency_key,out_refund_no,amount,reason,status)
                VALUES(?,?,?,?,?,50.00,'售后退款','SUCCESS')
                """, merchantId, paymentId, staffId,
                "v7-b2-refund-" + sequence.incrementAndGet(), "V7B2R" + sequence.get());

        var e = aftersale.consumerEligibility(principal, orderNo);
        assertFalse(e.canApply(), "whole-order blocked after a successful refund");
        assertTrue(e.canApplyPartial(), "approved partial frees the slot for other lines");
        assertTrue(e.canApplyExchange());
        assertEquals(0, new BigDecimal("60.00").compareTo(e.remainingRefundableAmount()),
                "110 paid - 50 refunded = 60 remaining");
        assertEquals(1, e.lines().get(0).claimedQuantity());
        assertEquals(1, e.lines().get(0).returnableQuantity());
        assertTrue(e.blockedReason().contains("整单"));
    }

    @Test
    void canSendReturnIsServerComputedNotTypeAlone() {
        // Unshipped-part PARTIAL_REFUND (no item rows): accepted, but the
        // backend rejects return registration, so the flag must be false.
        String partial = paidOrder("PAID", "PARTIALLY_SHIPPED");
        jdbc.update("INSERT INTO aftersale_case(merchant_id,order_id,customer_id,case_type,reason,amount,status)"
                + " VALUES(?,?,?,'PARTIAL_REFUND','未发部分',40.00,'ACCEPTED')",
                merchantId, orderId(partial), customerId);
        var partialView = aftersale.consumerGet(principal, partial);
        assertFalse(partialView.hasItems());
        assertFalse(partialView.canSendReturn());

        String exchange = paidOrder("SHIPPED", "SHIPPED");
        var ex = aftersale.submitExchange(principal, exchange, "换41码", itemId(exchange), sku2Id, 1);
        assertEquals("EXCHANGE", ex.type());
        aftersale.review(merchantId, ex.id(), staffId, true, "同意换货", "寄回主仓");
        var exView = aftersale.consumerGet(principal, exchange);
        assertTrue(exView.canSendReturn(), "accepted exchange may register the return");

        String refundOnly = paidOrder("PAID", "UNFULFILLED");
        jdbc.update("INSERT INTO aftersale_case(merchant_id,order_id,customer_id,case_type,reason,amount,status)"
                + " VALUES(?,?,?,'REFUND_ONLY','仅退款',110.00,'ACCEPTED')",
                merchantId, orderId(refundOnly), customerId);
        assertFalse(aftersale.consumerGet(principal, refundOnly).canSendReturn());
    }

    @Test
    void signedPastReturnWindowIsBlockedWithReason() {
        String orderNo = paidOrder("COMPLETED", "SIGNED");
        jdbc.update("UPDATE sales_order SET completed_at=DATE_SUB(NOW(3),INTERVAL 30 DAY) WHERE order_no=?",
                orderNo);
        var e = aftersale.consumerEligibility(principal, orderNo);
        assertTrue(e.returnWindowExpired());
        assertNotNull(e.returnWindowEndsAt());
        assertFalse(e.canApply());
        assertFalse(e.canApplyPartial());
        assertFalse(e.canApplyExchange());
        assertTrue(e.blockedReason().contains("退货申请期限"));
    }
}
