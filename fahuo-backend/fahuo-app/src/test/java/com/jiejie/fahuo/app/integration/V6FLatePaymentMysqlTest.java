package com.jiejie.fahuo.app.integration;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jiejie.fahuo.app.service.ConsumerAddressService;
import com.jiejie.fahuo.app.service.ConsumerOrderService;
import com.jiejie.fahuo.app.service.ConsumerPaymentService;
import com.jiejie.fahuo.app.wechat.WechatPayGateway;
import com.jiejie.fahuo.auth.model.ConsumerPrincipal;
import com.jiejie.fahuo.product.ConsumerPriceQuoteService;
import com.jiejie.fahuo.product.SchemeEPricingService;
import com.wechat.pay.java.service.payments.model.Transaction;
import com.wechat.pay.java.service.payments.model.TransactionAmount;
import com.wechat.pay.java.service.payments.model.TransactionPayer;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.MySQLContainer;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * V6-18 (Issue #101): late notification vs actually-paid-after-close are
 * different events and are pinned separately. Current recovery policy is
 * characterized, NOT changed: business confirmation is still pending on
 * whether a payment whose actual success_time is after the deadline (or
 * after the order was closed) should auto-resume fulfilment when stock
 * can be re-reserved.
 */
class V6FLatePaymentMysqlTest {

    // Testcontainers by default (CI); isolated scratch MySQL via
    // -Dv6f.test.jdbc.url/user/password on Apollo (no Docker access).
    // freshDatabase() Flyway-cleans the schema: never a business DB.
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.4")
            .withDatabaseName("fahuo_v6f_late_it")
            .withUsername("test")
            .withPassword("test")
            .withEnv("MYSQL_ROOT_HOST", "%");

    private static String[] jdbcTarget() {
        String url = System.getProperty("v6f.test.jdbc.url");
        if (url != null && !url.isBlank())
            return new String[]{url, System.getProperty("v6f.test.jdbc.user", "test"),
                    System.getProperty("v6f.test.jdbc.password", "test")};
        if (!MYSQL.isRunning()) MYSQL.start();
        return new String[]{MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword()};
    }

    private JdbcTemplate freshDatabase() {
        String[] target = jdbcTarget();
        JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(
                target[0], target[1], target[2]));
        Flyway.configure().dataSource(jdbc.getDataSource()).locations("classpath:db/migration")
                .cleanDisabled(false).load().clean();
        Flyway.configure().dataSource(jdbc.getDataSource()).locations("classpath:db/migration")
                .load().migrate();
        return jdbc;
    }

    private record Fixture(JdbcTemplate jdbc, long merchantId, long customerId,
                           long warehouseId, long warehouse2Id, long skuId,
                           ConsumerPrincipal principal,
                           com.jiejie.fahuo.app.service.ConsumerOrderService.OrderView order,
                           ConsumerPaymentService payments,
                           AtomicReference<Transaction> paymentRemote,
                           String outTradeNo, String transactionId) {}

    private Fixture fixture() {
        JdbcTemplate jdbc = freshDatabase();
        jdbc.update("INSERT INTO sys_merchant(merchant_code,merchant_name) VALUES('v6f-late','V6F测试商家')");
        Long merchantId = jdbc.queryForObject(
                "SELECT id FROM sys_merchant WHERE merchant_code='v6f-late'", Long.class);
        jdbc.update("""
                INSERT INTO customer(merchant_id,customer_no,wx_openid,display_name,status)
                VALUES(?, 'KHV6FL01', 'v6f-late-openid', 'V6F测试客户', 1)
                """, merchantId);
        Long customerId = jdbc.queryForObject(
                "SELECT id FROM customer WHERE merchant_id=? AND wx_openid='v6f-late-openid'",
                Long.class, merchantId);
        ConsumerPrincipal principal = new ConsumerPrincipal(customerId, merchantId, "V6F测试客户");
        jdbc.update("""
                INSERT INTO product(merchant_id,style_code,product_name,status,deleted,base_price)
                VALUES(?, 'V6F-STYLE', 'V6F测试商品', 1, 0, 50.00)
                """, merchantId);
        Long productId = jdbc.queryForObject(
                "SELECT id FROM product WHERE merchant_id=? AND style_code='V6F-STYLE'",
                Long.class, merchantId);
        jdbc.update("""
                INSERT INTO product_sku
                    (merchant_id,product_id,sku_code,color_name,size_name,status)
                VALUES(?, ?, 'V6F-SKU', '黑色', 'M', 1)
                """, merchantId, productId);
        Long skuId = jdbc.queryForObject(
                "SELECT id FROM product_sku WHERE merchant_id=? AND sku_code='V6F-SKU'",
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
                VALUES(?, 'V6F-WH', 'V6F测试仓', 1, 1, 0)
                """, merchantId);
        Long warehouseId = jdbc.queryForObject(
                "SELECT id FROM warehouse WHERE merchant_id=? AND warehouse_code='V6F-WH'",
                Long.class, merchantId);
        jdbc.update("""
                INSERT INTO warehouse
                    (merchant_id,warehouse_code,warehouse_name,status,is_default,sort_order)
                VALUES(?, 'V6F-WH2', 'V6F第二仓', 1, 0, 1)
                """, merchantId);
        Long warehouse2Id = jdbc.queryForObject(
                "SELECT id FROM warehouse WHERE merchant_id=? AND warehouse_code='V6F-WH2'",
                Long.class, merchantId);
        jdbc.update("""
                INSERT INTO inventory(merchant_id,warehouse_id,sku_id,on_hand_qty,reserved_qty)
                VALUES(?, ?, ?, 10, 0)
                """, merchantId, warehouseId, skuId);
        jdbc.update("""
                INSERT INTO inventory(merchant_id,warehouse_id,sku_id,on_hand_qty,reserved_qty)
                VALUES(?, ?, ?, 10, 0)
                """, merchantId, warehouse2Id, skuId);
        jdbc.update("""
                INSERT INTO merchant_shipping_config(merchant_id,flat_shipping_fee,status)
                VALUES(?, 0.00, 1)
                """, merchantId);

        TransactionTemplate transaction = new TransactionTemplate(
                new DataSourceTransactionManager(jdbc.getDataSource()));
        ConsumerAddressService addressService = new ConsumerAddressService(jdbc, "v6f-late");
        var address = transaction.execute(status -> addressService.create(principal,
                new ConsumerAddressService.AddressCommand(
                        "李四", "13800138001", "浙江省", "杭州市", "西湖区",
                        "V6F测试路1号", null, true)));
        ConsumerPriceQuoteService quotes = new ConsumerPriceQuoteService(
                jdbc, new SchemeEPricingService(jdbc), "v6f-late");
        ConsumerOrderService orders = new ConsumerOrderService(
                jdbc, quotes, addressService, "v6f-late");
        var order = transaction.execute(status ->
                orders.createOrder(principal, address.id(), "v6f-order-key-001", ""));

        String outTradeNo = "12345678901234567890123456789012";
        jdbc.update("""
                INSERT INTO payment_transaction
                    (merchant_id,order_id,customer_id,payment_channel,attempt_no,
                     out_trade_no,amount,currency,status)
                VALUES(?, ?, ?, 'WECHAT', 1, ?, 100.00, 'CNY', 'PREPAY')
                """, merchantId, order.orderId(), customerId, outTradeNo);

        var paymentRemote = new AtomicReference<Transaction>();
        WechatPayGateway gateway = new WechatPayGateway() {
            @Override public boolean isEnabled() { return true; }
            @Override public String appId() { return "wx-v6f-late"; }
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
                new DataSourceTransactionManager(jdbc.getDataSource()), "v6f-late");
        return new Fixture(jdbc, merchantId, customerId, warehouseId, warehouse2Id, skuId,
                principal, order, payments, paymentRemote, outTradeNo,
                "4200000000000000000000000000000046");
    }

    private Transaction paidTransaction(Fixture f, String outTradeNo, String transactionId,
                                        java.time.LocalDateTime successLocal) {
        TransactionAmount amount = new TransactionAmount();
        amount.setCurrency("CNY");
        amount.setTotal(10000);
        TransactionPayer payer = new TransactionPayer();
        payer.setOpenid("v6f-late-openid");
        Transaction paid = new Transaction();
        paid.setAppid("wx-v6f-late");
        paid.setMchid("1900000001");
        paid.setOutTradeNo(outTradeNo);
        paid.setTransactionId(transactionId);
        paid.setTradeState(Transaction.TradeStateEnum.SUCCESS);
        paid.setTradeType(Transaction.TradeTypeEnum.JSAPI);
        paid.setAmount(amount);
        paid.setPayer(payer);
        // successLocal is in database-local time (the frame paid_at and
        // payment_deadline_at live in); encode it at the DB offset so the
        // production parse converts back to exactly this wall time in any
        // container timezone.
        Integer offset = f.jdbc().queryForObject(
                "SELECT TIMESTAMPDIFF(SECOND, UTC_TIMESTAMP(3), NOW(3))", Integer.class);
        paid.setSuccessTime(successLocal.atOffset(
                ZoneOffset.ofTotalSeconds(offset == null ? 28800 : offset)).toString());
        return paid;
    }

    private String orderStatus(Fixture f) {
        return f.jdbc().queryForObject("SELECT order_status FROM sales_order WHERE id=?",
                String.class, f.order().orderId());
    }

    private long[] stock(Fixture f, long warehouseId) {
        return new long[]{
                f.jdbc().queryForObject("SELECT on_hand_qty FROM inventory WHERE merchant_id=? AND warehouse_id=? AND sku_id=?",
                        Long.class, f.merchantId(), warehouseId, f.skuId()),
                f.jdbc().queryForObject("SELECT reserved_qty FROM inventory WHERE merchant_id=? AND warehouse_id=? AND sku_id=?",
                        Long.class, f.merchantId(), warehouseId, f.skuId())};
    }

    /** Moves the order's deadline into the past; returns the deadline. */
    private java.time.LocalDateTime expireDeadline(Fixture f) {
        // Database-local frame, matching NOW(3) comparisons in production.
        java.time.LocalDateTime deadline = f.jdbc().queryForObject(
                "SELECT NOW(3)", java.time.LocalDateTime.class)
                .minusMinutes(5).withNano(0);
        f.jdbc().update("""
                UPDATE sales_order SET created_at=?, payment_deadline_at=? WHERE id=?
                """, deadline.minusMinutes(15), deadline, f.order().orderId());
        return deadline;
    }

    private void closeAndRelease(Fixture f) {
        f.jdbc().update("UPDATE sales_order SET order_status='CLOSED', closed_at=NOW(3) WHERE id=?",
                f.order().orderId());
        f.jdbc().update("UPDATE sales_order_item_reservation SET status='RELEASED' WHERE order_id=?",
                f.order().orderId());
        f.jdbc().update("UPDATE inventory SET reserved_qty=0 WHERE merchant_id=? AND warehouse_id=? AND sku_id=?",
                f.merchantId(), f.warehouseId(), f.skuId());
    }

    private long deductCount(Fixture f) {
        return f.jdbc().queryForObject("""
                SELECT COUNT(*) FROM inventory_txn
                WHERE merchant_id=? AND reference_type='SALES_ORDER' AND reference_id=? AND txn_type='DEDUCT'
                """, Long.class, f.merchantId(), f.order().orderId());
    }

    @Test
    void lateNotificationWithActualPaymentBeforeDeadlineSettlesNormally() {
        Fixture f = fixture();
        // Notification/verification happens now, after the deadline, but the
        // money actually succeeded one minute before it. This is not a late
        // payment: settle, deduct once, paid_at = actual success_time.
        var deadline = expireDeadline(f);
        var success = deadline.minusMinutes(1);
        f.paymentRemote().set(paidTransaction(f, f.outTradeNo(), f.transactionId(), success));
        assertEquals("SUCCESS:PAID", f.payments().verifyExceptionPayment(f.merchantId(), f.outTradeNo()));
        assertEquals("PAID", orderStatus(f));
        assertNull(f.jdbc().queryForObject(
                "SELECT payment_review_reason FROM sales_order WHERE id=?",
                String.class, f.order().orderId()));
        assertEquals(success, f.jdbc().queryForObject(
                "SELECT paid_at FROM sales_order WHERE id=?",
                java.time.LocalDateTime.class, f.order().orderId()));
        assertArrayEquals(new long[]{8L, 0L}, stock(f, f.warehouseId()));
        assertEquals(1, deductCount(f));
    }

    @Test
    void actualPaymentAfterDeadlineWhileStillPendingCurrentlyAutoResumes() {
        Fixture f = fixture();
        // Pinned current policy (待业务确认, not changed here): actual
        // success after the deadline, order not yet closed and reservation
        // intact -> the repair fast-path clears the review reason and the
        // order auto-resumes to PAID with one deduction.
        var deadline = expireDeadline(f);
        var success = deadline.plusMinutes(2);
        f.paymentRemote().set(paidTransaction(f, f.outTradeNo(), f.transactionId(), success));
        assertEquals("SUCCESS:PAID", f.payments().verifyExceptionPayment(f.merchantId(), f.outTradeNo()));
        assertEquals("PAID", orderStatus(f));
        assertEquals(success, f.jdbc().queryForObject(
                "SELECT paid_at FROM sales_order WHERE id=?",
                java.time.LocalDateTime.class, f.order().orderId()));
        assertArrayEquals(new long[]{8L, 0L}, stock(f, f.warehouseId()));
        assertEquals(1, deductCount(f));
    }

    @Test
    void actualPaymentAfterCloseWithStockAvailableCurrentlyAutoResumes() {
        Fixture f = fixture();
        // Pinned current policy (待业务确认): order already CLOSED and
        // reservation released, actual success after the deadline, stock
        // still available -> re-reserve, deduct, back to PAID. The real
        // receipt is recorded either way; it is never dropped.
        var deadline = expireDeadline(f);
        closeAndRelease(f);
        var success = deadline.plusMinutes(3);
        f.paymentRemote().set(paidTransaction(f, f.outTradeNo(), f.transactionId(), success));
        assertEquals("SUCCESS:PAID", f.payments().verifyExceptionPayment(f.merchantId(), f.outTradeNo()));
        assertEquals("PAID", orderStatus(f));
        assertEquals("SUCCESS", f.jdbc().queryForObject(
                "SELECT status FROM payment_transaction WHERE out_trade_no=?",
                String.class, f.outTradeNo()));
        assertArrayEquals(new long[]{8L, 0L}, stock(f, f.warehouseId()));
        assertEquals(1, deductCount(f));
    }

    @Test
    void actualPaymentAfterCloseWithoutStockStaysInReviewWithReceiptRecorded() {
        Fixture f = fixture();
        // Same closed-after-paid shape but no stock anywhere: protection
        // holds. Order stays PAYMENT_REVIEW for refund/manual handling, the
        // SUCCESS receipt and paid amount are recorded, nothing deducts.
        var deadline = expireDeadline(f);
        closeAndRelease(f);
        f.jdbc().update("UPDATE inventory SET on_hand_qty=0 WHERE merchant_id=? AND sku_id=?",
                f.merchantId(), f.skuId());
        var success = deadline.plusMinutes(3);
        f.paymentRemote().set(paidTransaction(f, f.outTradeNo(), f.transactionId(), success));
        assertEquals("SUCCESS:PAYMENT_REVIEW",
                f.payments().verifyExceptionPayment(f.merchantId(), f.outTradeNo()));
        assertEquals("PAYMENT_REVIEW", orderStatus(f));
        assertEquals("PAID", f.jdbc().queryForObject(
                "SELECT payment_status FROM sales_order WHERE id=?",
                String.class, f.order().orderId()));
        assertEquals(0, new java.math.BigDecimal("100.00").compareTo(f.jdbc().queryForObject(
                "SELECT paid_amount FROM sales_order WHERE id=?",
                java.math.BigDecimal.class, f.order().orderId())));
        String reason = f.jdbc().queryForObject(
                "SELECT payment_review_reason FROM sales_order WHERE id=?",
                String.class, f.order().orderId());
        assertNotNull(reason);
        assertTrue(reason.contains("自动修复失败"), reason);
        assertEquals("SUCCESS", f.jdbc().queryForObject(
                "SELECT status FROM payment_transaction WHERE out_trade_no=?",
                String.class, f.outTradeNo()));
        assertEquals(0, deductCount(f));
        assertArrayEquals(new long[]{0L, 0L}, stock(f, f.warehouseId()));
    }
}
