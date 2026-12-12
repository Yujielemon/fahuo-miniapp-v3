package com.jiejie.fahuo.app.integration;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jiejie.fahuo.app.service.AdminRefundService;
import com.jiejie.fahuo.app.service.ConsumerAddressService;
import com.jiejie.fahuo.app.service.ConsumerOrderService;
import com.jiejie.fahuo.app.service.ConsumerPaymentService;
import com.jiejie.fahuo.app.wechat.WechatPayGateway;
import com.jiejie.fahuo.app.wechat.WechatRefundGateway;
import com.jiejie.fahuo.auth.model.ConsumerPrincipal;
import com.jiejie.fahuo.common.exception.BusinessException;
import com.jiejie.fahuo.product.ConsumerPriceQuoteService;
import com.jiejie.fahuo.product.SchemeEPricingService;
import com.wechat.pay.java.service.payments.model.Transaction;
import com.wechat.pay.java.service.payments.model.TransactionAmount;
import com.wechat.pay.java.service.payments.model.TransactionPayer;
import com.wechat.pay.java.core.exception.ServiceException;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * V46: PAYMENT_REVIEW auto-verify + reservation repair.
 *
 * Every test uses an isolated MySQL 8.4 Testcontainer. Docker being unavailable
 * disables this class at the JUnit level, but the CI XML gate requires all nine
 * tests to execute with zero skips; an unavailable Docker runtime therefore
 * fails acceptance instead of silently accepting an untested payment path.
 */
@Testcontainers(disabledWithoutDocker = true)
class V46PaymentReviewAutoRepairTest {

    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.4")
            .withDatabaseName("fahuo_v46_test")
            .withUsername("test")
            .withPassword("test")
            .withEnv("MYSQL_ROOT_HOST", "%");

    private JdbcTemplate freshDatabase() {
        JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(
                MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword()));
        Flyway.configure().dataSource(jdbc.getDataSource()).locations("classpath:db/migration")
                .cleanDisabled(false).load().clean();
        Flyway.configure().dataSource(jdbc.getDataSource()).locations("classpath:db/migration")
                .load().migrate();
        return jdbc;
    }

    private record Fixture(JdbcTemplate jdbc, long merchantId, long customerId,
                           long warehouseId, long warehouse2Id, long skuId,
                           ConsumerPrincipal principal,
                           ConsumerOrderService orders,
                           com.jiejie.fahuo.app.service.ConsumerOrderService.OrderView order,
                           ConsumerPaymentService payments,
                           AtomicReference<Transaction> paymentRemote,
                           String outTradeNo, String transactionId) {}

    private Fixture fixture() {
        JdbcTemplate jdbc = freshDatabase();
        jdbc.update("INSERT INTO sys_merchant(merchant_code,merchant_name) VALUES('v46-test','V46测试商家')");
        Long merchantId = jdbc.queryForObject(
                "SELECT id FROM sys_merchant WHERE merchant_code='v46-test'", Long.class);
        jdbc.update("""
                INSERT INTO customer(merchant_id,customer_no,wx_openid,display_name,status)
                VALUES(?, 'KHV46001', 'v46-test-openid', 'V46测试客户', 1)
                """, merchantId);
        Long customerId = jdbc.queryForObject(
                "SELECT id FROM customer WHERE merchant_id=? AND wx_openid='v46-test-openid'",
                Long.class, merchantId);
        ConsumerPrincipal principal = new ConsumerPrincipal(customerId, merchantId, "V46测试客户");
        jdbc.update("""
                INSERT INTO product(merchant_id,style_code,product_name,status,deleted,base_price)
                VALUES(?, 'V46-STYLE', 'V46测试商品', 1, 0, 50.00)
                """, merchantId);
        Long productId = jdbc.queryForObject(
                "SELECT id FROM product WHERE merchant_id=? AND style_code='V46-STYLE'",
                Long.class, merchantId);
        jdbc.update("""
                INSERT INTO product_sku
                    (merchant_id,product_id,sku_code,color_name,size_name,status)
                VALUES(?, ?, 'V46-SKU', '黑色', 'M', 1)
                """, merchantId, productId);
        Long skuId = jdbc.queryForObject(
                "SELECT id FROM product_sku WHERE merchant_id=? AND sku_code='V46-SKU'",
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
                VALUES(?, 'V46-WH', 'V46测试仓', 1, 1, 0)
                """, merchantId);
        Long warehouseId = jdbc.queryForObject(
                "SELECT id FROM warehouse WHERE merchant_id=? AND warehouse_code='V46-WH'",
                Long.class, merchantId);
        jdbc.update("""
                INSERT INTO warehouse
                    (merchant_id,warehouse_code,warehouse_name,status,is_default,sort_order)
                VALUES(?, 'V46-WH2', 'V46第二仓', 1, 0, 1)
                """, merchantId);
        Long warehouse2Id = jdbc.queryForObject(
                "SELECT id FROM warehouse WHERE merchant_id=? AND warehouse_code='V46-WH2'",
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
        ConsumerAddressService addressService = new ConsumerAddressService(jdbc, "v46-test");
        var address = transaction.execute(status -> addressService.create(principal,
                new ConsumerAddressService.AddressCommand(
                        "李四", "13800138001", "浙江省", "杭州市", "西湖区",
                        "V46测试路1号", null, true)));
        ConsumerPriceQuoteService quotes = new ConsumerPriceQuoteService(
                jdbc, new SchemeEPricingService(jdbc), "v46-test");
        ConsumerOrderService orders = new ConsumerOrderService(
                jdbc, quotes, addressService, "v46-test");
        var order = transaction.execute(status ->
                orders.createOrder(principal, address.id(), "v46-order-key-001", ""));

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
            @Override public String appId() { return "wx-v46-test"; }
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
                new DataSourceTransactionManager(jdbc.getDataSource()), "v46-test");
        return new Fixture(jdbc, merchantId, customerId, warehouseId, warehouse2Id, skuId,
                principal, orders, order, payments, paymentRemote, outTradeNo,
                "4200000000000000000000000000000046");
    }

    private Transaction paidTransaction(Fixture f, String outTradeNo, String transactionId) {
        TransactionAmount amount = new TransactionAmount();
        amount.setCurrency("CNY");
        amount.setTotal(10000);
        TransactionPayer payer = new TransactionPayer();
        payer.setOpenid("v46-test-openid");
        Transaction paid = new Transaction();
        paid.setAppid("wx-v46-test");
        paid.setMchid("1900000001");
        paid.setOutTradeNo(outTradeNo);
        paid.setTransactionId(transactionId);
        paid.setTradeState(Transaction.TradeStateEnum.SUCCESS);
        paid.setTradeType(Transaction.TradeTypeEnum.JSAPI);
        paid.setAmount(amount);
        paid.setPayer(payer);
        paid.setSuccessTime(OffsetDateTime.now(ZoneOffset.ofHours(8)).toString());
        return paid;
    }


    private ConsumerPaymentService paymentService(Fixture f, WechatPayGateway gateway) {
        return new ConsumerPaymentService(f.jdbc(), gateway, f.orders(), new ObjectMapper(),
                new DataSourceTransactionManager(f.jdbc().getDataSource()), "v46-test");
    }

    private Transaction remoteState(Fixture f, Transaction.TradeStateEnum state) {
        Transaction remote = new Transaction();
        remote.setAppid("wx-v46-test");
        remote.setMchid("1900000001");
        remote.setOutTradeNo(f.outTradeNo());
        remote.setTradeState(state);
        return remote;
    }

    private void expireOrder(Fixture f) {
        // Preserve ck_sales_order_payment_deadline (payment_deadline_at > created_at):
        // move both timestamps back while keeping the 15-minute window coherent.
        f.jdbc().update("""
                UPDATE sales_order
                SET created_at=DATE_SUB(NOW(3), INTERVAL 20 MINUTE),
                    payment_deadline_at=DATE_SUB(NOW(3), INTERVAL 5 MINUTE)
                WHERE merchant_id=? AND id=?
                """, f.merchantId(), f.order().orderId());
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

    @Test
    void latePaymentAfterCloseIsRepairedAndShipped() {
        Fixture f = fixture();
        // Simulate the timeout close: order CLOSED, reservations RELEASED,
        // reserved stock returned. Money then arrives late via WeChat.
        f.jdbc().update("UPDATE sales_order SET order_status='CLOSED', closed_at=NOW(3) WHERE id=?",
                f.order().orderId());
        f.jdbc().update("UPDATE sales_order_item_reservation SET status='RELEASED' WHERE order_id=?",
                f.order().orderId());
        f.jdbc().update("UPDATE inventory SET reserved_qty=0 WHERE merchant_id=? AND warehouse_id=? AND sku_id=?",
                f.merchantId(), f.warehouseId(), f.skuId());
        f.paymentRemote().set(paidTransaction(f, f.outTradeNo(), f.transactionId()));
        assertEquals("SUCCESS:PAID", f.payments().verifyExceptionPayment(f.merchantId(), f.outTradeNo()));
        assertEquals("PAID", orderStatus(f));
        assertEquals("PAID", f.jdbc().queryForObject("SELECT payment_status FROM sales_order WHERE id=?",
                String.class, f.order().orderId()));
        assertNull(f.jdbc().queryForObject("SELECT payment_review_reason FROM sales_order WHERE id=?",
                String.class, f.order().orderId()));
        assertArrayEquals(new long[]{8L, 0L}, stock(f, f.warehouseId()));
        assertEquals("DEDUCTED", f.jdbc().queryForObject(
                "SELECT status FROM sales_order_item_reservation WHERE merchant_id=? AND order_id=?",
                String.class, f.merchantId(), f.order().orderId()));
        assertEquals(1, f.jdbc().queryForObject("""
                SELECT COUNT(*) FROM inventory_txn
                WHERE merchant_id=? AND reference_type='SALES_ORDER' AND reference_id=? AND txn_type='RESERVE'
                """, Integer.class, f.merchantId(), f.order().orderId()));
        // One RESERVE row per (order, warehouse, SKU): the repair's reserve
        // accumulates into the original row (+2 at checkout, +2 at repair).
        assertEquals(4L, f.jdbc().queryForObject("""
                SELECT SUM(reserved_delta) FROM inventory_txn
                WHERE merchant_id=? AND reference_type='SALES_ORDER' AND reference_id=? AND txn_type='RESERVE'
                """, Long.class, f.merchantId(), f.order().orderId()));
        assertEquals(1, f.jdbc().queryForObject("""
                SELECT COUNT(*) FROM inventory_txn
                WHERE merchant_id=? AND reference_type='SALES_ORDER' AND reference_id=? AND txn_type='DEDUCT'
                """, Integer.class, f.merchantId(), f.order().orderId()));
    }

    @Test
    void wrongWarehouseReservationIsRepaired() {
        Fixture f = fixture();
        // Reservation was recorded against the second warehouse instead of
        // the order's primary warehouse; move the reserved stock with it.
        f.jdbc().update("UPDATE sales_order_item_reservation SET warehouse_id=? WHERE order_id=?",
                f.warehouse2Id(), f.order().orderId());
        f.jdbc().update("UPDATE inventory SET reserved_qty=0 WHERE merchant_id=? AND warehouse_id=? AND sku_id=?",
                f.merchantId(), f.warehouseId(), f.skuId());
        f.jdbc().update("UPDATE inventory SET reserved_qty=2 WHERE merchant_id=? AND warehouse_id=? AND sku_id=?",
                f.merchantId(), f.warehouse2Id(), f.skuId());
        f.paymentRemote().set(paidTransaction(f, f.outTradeNo(), f.transactionId()));
        assertEquals("SUCCESS:PAID", f.payments().verifyExceptionPayment(f.merchantId(), f.outTradeNo()));
        assertEquals("PAID", orderStatus(f));
        assertEquals(f.warehouseId(), f.jdbc().queryForObject(
                "SELECT warehouse_id FROM sales_order_item_reservation WHERE merchant_id=? AND order_id=?",
                Long.class, f.merchantId(), f.order().orderId()));
        assertArrayEquals(new long[]{8L, 0L}, stock(f, f.warehouseId()));
        assertArrayEquals(new long[]{10L, 0L}, stock(f, f.warehouse2Id()));
    }

    @Test
    void shortReservationRowStaysInReviewThenSweepRepairsAfterCorrection() {
        Fixture f = fixture();
        // Reservation row says 1 unit while the order needs 2 and reserved_qty
        // holds 2: the ledger gap cannot be attributed, so repair must refuse.
        // (Lowering on_hand_qty below reserved_qty is impossible: the
        // ck_inventory_reserved_not_over_on_hand check forbids it.)
        f.jdbc().update("UPDATE sales_order_item_reservation SET quantity=1 WHERE order_id=?",
                f.order().orderId());
        f.paymentRemote().set(paidTransaction(f, f.outTradeNo(), f.transactionId()));
        assertEquals("SUCCESS:PAYMENT_REVIEW",
                f.payments().verifyExceptionPayment(f.merchantId(), f.outTradeNo()));
        assertEquals("PAYMENT_REVIEW", orderStatus(f));
        assertEquals("RESERVED", f.jdbc().queryForObject(
                "SELECT status FROM sales_order_item_reservation WHERE merchant_id=? AND order_id=?",
                String.class, f.merchantId(), f.order().orderId()));
        assertArrayEquals(new long[]{10L, 2L}, stock(f, f.warehouseId()));
        assertEquals(0, f.jdbc().queryForObject("""
                SELECT COUNT(*) FROM inventory_txn
                WHERE merchant_id=? AND reference_type='SALES_ORDER' AND reference_id=? AND txn_type='DEDUCT'
                """, Integer.class, f.merchantId(), f.order().orderId()));
        // Correct the row, then the scheduled sweep re-verifies and ships.
        f.jdbc().update("UPDATE sales_order_item_reservation SET quantity=2 WHERE order_id=?",
                f.order().orderId());
        assertEquals(1, f.payments().resolvePaymentReviews());
        assertEquals(0, f.payments().resolvePaymentReviews());
        assertEquals("PAID", orderStatus(f));
        assertArrayEquals(new long[]{8L, 0L}, stock(f, f.warehouseId()));
    }

    @Test
    void deletedReservationRowsStayInReview() {
        Fixture f = fixture();
        // Reservation rows are gone but reserved_qty still holds 2 units:
        // the gap cannot be attributed to this order, so repair must refuse.
        f.jdbc().update("DELETE FROM sales_order_item_reservation WHERE order_id=?", f.order().orderId());
        f.paymentRemote().set(paidTransaction(f, f.outTradeNo(), f.transactionId()));
        assertEquals("SUCCESS:PAYMENT_REVIEW",
                f.payments().verifyExceptionPayment(f.merchantId(), f.outTradeNo()));
        assertEquals("PAYMENT_REVIEW", orderStatus(f));
        assertTrue(f.jdbc().queryForObject("SELECT payment_review_reason FROM sales_order WHERE id=?",
                String.class, f.order().orderId()).contains("库存预占账与明细不一致"));
        assertArrayEquals(new long[]{10L, 2L}, stock(f, f.warehouseId()));
        assertEquals(0, f.jdbc().queryForObject("""
                SELECT COUNT(*) FROM inventory_txn
                WHERE merchant_id=? AND reference_type='SALES_ORDER' AND reference_id=? AND txn_type='DEDUCT'
                """, Integer.class, f.merchantId(), f.order().orderId()));
    }

    @Test
    void duplicatePaymentStaysInReviewWithoutDoubleDeduction() {
        Fixture f = fixture();
        f.paymentRemote().set(paidTransaction(f, f.outTradeNo(), f.transactionId()));
        assertEquals("SUCCESS:PAID", f.payments().verifyExceptionPayment(f.merchantId(), f.outTradeNo()));
        assertArrayEquals(new long[]{8L, 0L}, stock(f, f.warehouseId()));
        String secondTradeNo = "22345678901234567890123456789012";
        f.jdbc().update("""
                INSERT INTO payment_transaction(merchant_id,order_id,customer_id,payment_channel,attempt_no,out_trade_no,amount,currency,status)
                VALUES(?,?,?,'WECHAT',2,?,100.00,'CNY','PREPAY')
                """, f.merchantId(), f.order().orderId(), f.customerId(), secondTradeNo);
        f.paymentRemote().set(paidTransaction(f, secondTradeNo, "4200000000000000000000000000000047"));
        assertEquals("SUCCESS:PAYMENT_REVIEW",
                f.payments().verifyExceptionPayment(f.merchantId(), secondTradeNo));
        assertEquals("PAYMENT_REVIEW", orderStatus(f));
        assertEquals(new BigDecimal("200.00"), f.jdbc().queryForObject(
                "SELECT paid_amount FROM sales_order WHERE id=?", BigDecimal.class, f.order().orderId()));
        assertArrayEquals(new long[]{8L, 0L}, stock(f, f.warehouseId()));
        assertEquals(1, f.jdbc().queryForObject("""
                SELECT COUNT(*) FROM inventory_txn
                WHERE merchant_id=? AND reference_type='SALES_ORDER' AND reference_id=? AND txn_type='DEDUCT'
                """, Integer.class, f.merchantId(), f.order().orderId()));
    }

    @Test
    void repairFailureCanBeRefundedInFullAndReleasesReservation() {
        Fixture f = fixture();
        // Short reservation row (1 of 2 units): repair refuses, order stays
        // in PAYMENT_REVIEW with its RESERVED row intact for the refund path.
        f.jdbc().update("UPDATE sales_order_item_reservation SET quantity=1 WHERE order_id=?",
                f.order().orderId());
        f.paymentRemote().set(paidTransaction(f, f.outTradeNo(), f.transactionId()));
        assertEquals("SUCCESS:PAYMENT_REVIEW",
                f.payments().verifyExceptionPayment(f.merchantId(), f.outTradeNo()));
        var refundRemote = new AtomicReference<WechatRefundGateway.RefundResult>();
        WechatRefundGateway refundGateway = new WechatRefundGateway() {
            @Override public boolean refundCreationEnabled() { return true; }
            @Override public boolean isEnabled() { return true; }
            @Override public RefundResult createRefund(String transactionId, String no, long fen, long total, String reason) {
                refundRemote.set(new RefundResult(no, f.outTradeNo(), transactionId, "refund-" + no,
                        "SUCCESS", fen, total, "CNY"));
                return refundRemote.get();
            }
            @Override public RefundResult queryRefund(String no) { return refundRemote.get(); }
            @Override public String parseRefundNotification(String serial, String nonce, String signature,
                    String timestamp, String signType, String body) {
                throw new UnsupportedOperationException();
            }
        };
        var refunds = new AdminRefundService(f.jdbc(), refundGateway,
                new DataSourceTransactionManager(f.jdbc().getDataSource()));
        assertThrows(BusinessException.class, () -> refunds.create(f.merchantId(), 1L, f.outTradeNo(),
                new BigDecimal("50.00"), "部分退款", "v46-refund-key-001"));
        var refund = refunds.create(f.merchantId(), 1L, f.outTradeNo(),
                new BigDecimal("100.00"), "预占修复失败全额退款", "v46-refund-key-002");
        assertEquals("SUCCESS", refund.status());
        assertEquals("REFUNDED", orderStatus(f));
        // The 1 recorded reserved unit is released; the other unit is the
        // orphaned ledger gap from the short row and stays for manual cleanup.
        assertArrayEquals(new long[]{10L, 1L}, stock(f, f.warehouseId()));
        assertEquals("RELEASED", f.jdbc().queryForObject(
                "SELECT status FROM sales_order_item_reservation WHERE merchant_id=? AND order_id=?",
                String.class, f.merchantId(), f.order().orderId()));
        assertEquals(1, f.jdbc().queryForObject("""
                SELECT COUNT(*) FROM inventory_txn
                WHERE merchant_id=? AND reference_type='SALES_ORDER' AND reference_id=? AND txn_type='RELEASE'
                """, Integer.class, f.merchantId(), f.order().orderId()));
    }

    @Test
    void legacyPartialRefundSuccessCannotReleasePaymentReviewReservations() {
        Fixture f = fixture();
        // Reproduce a paid PAYMENT_REVIEW order with a legacy partial refund row.
        f.jdbc().update("UPDATE sales_order_item_reservation SET quantity=1 WHERE order_id=?",
                f.order().orderId());
        f.paymentRemote().set(paidTransaction(f, f.outTradeNo(), f.transactionId()));
        assertEquals("SUCCESS:PAYMENT_REVIEW",
                f.payments().verifyExceptionPayment(f.merchantId(), f.outTradeNo()));

        Long paymentId = f.jdbc().queryForObject("""
                SELECT id FROM payment_transaction WHERE merchant_id=? AND out_trade_no=?
                """, Long.class, f.merchantId(), f.outTradeNo());
        String refundNo = "v52-legacy-partial-001";
        f.jdbc().update("""
                INSERT INTO payment_refund
                    (merchant_id,payment_id,operator_id,idempotency_key,out_refund_no,amount,reason,status)
                VALUES(?,?,1,?,?,50.00,'历史遗留部分退款','UNKNOWN')
                """, f.merchantId(), paymentId, "v52-legacy-partial-key", refundNo);

        WechatRefundGateway gateway = new WechatRefundGateway() {
            @Override public boolean refundCreationEnabled() { return true; }
            @Override public boolean isEnabled() { return true; }
            @Override public RefundResult createRefund(String transactionId, String no,
                    long refundFen, long totalFen, String reason) {
                throw new UnsupportedOperationException();
            }
            @Override public RefundResult queryRefund(String no) {
                return new RefundResult(no, f.outTradeNo(), f.transactionId(),
                        "refund-" + no, "SUCCESS", 5000L, 10000L, "CNY");
            }
            @Override public String parseRefundNotification(String serial, String nonce,
                    String signature, String timestamp, String signType, String body) {
                throw new UnsupportedOperationException();
            }
        };
        var refunds = new AdminRefundService(f.jdbc(), gateway,
                new DataSourceTransactionManager(f.jdbc().getDataSource()));

        assertThrows(BusinessException.class, () -> refunds.sync(f.merchantId(), refundNo));
        assertEquals("UNKNOWN", f.jdbc().queryForObject("""
                SELECT status FROM payment_refund WHERE merchant_id=? AND out_refund_no=?
                """, String.class, f.merchantId(), refundNo));
        assertEquals("PAYMENT_REVIEW", orderStatus(f));
        assertEquals("RESERVED", f.jdbc().queryForObject("""
                SELECT status FROM sales_order_item_reservation WHERE merchant_id=? AND order_id=?
                """, String.class, f.merchantId(), f.order().orderId()));
        assertArrayEquals(new long[]{10L, 2L}, stock(f, f.warehouseId()));
        assertEquals(0, f.jdbc().queryForObject("""
                SELECT COUNT(*) FROM inventory_txn
                WHERE merchant_id=? AND reference_type='SALES_ORDER'
                  AND reference_id=? AND txn_type='RELEASE'
                """, Integer.class, f.merchantId(), f.order().orderId()));
    }


    @Test
    void expiredOrderRemainsReservedWhileWechatReportsUserPaying() {
        Fixture f = fixture();
        expireOrder(f);
        AtomicInteger queryCalls = new AtomicInteger();
        AtomicInteger closeCalls = new AtomicInteger();
        WechatPayGateway gateway = new WechatPayGateway() {
            @Override public boolean isEnabled() { return true; }
            @Override public String appId() { return "wx-v46-test"; }
            @Override public String merchantId() { return "1900000001"; }
            @Override public WechatPayGateway.PaymentInvocation createPrepay(
                    String no, int fen, String openid, String description, String timeExpire) {
                throw new UnsupportedOperationException();
            }
            @Override public Transaction query(String no) {
                queryCalls.incrementAndGet();
                return remoteState(f, Transaction.TradeStateEnum.USERPAYING);
            }
            @Override public void close(String no) { closeCalls.incrementAndGet(); }
            @Override public Transaction parseNotification(String serial, String nonce, String signature,
                    String timestamp, String signatureType, String rawBody) {
                throw new UnsupportedOperationException();
            }
        };

        assertEquals(0, paymentService(f, gateway).closeExpiredOrders());
        assertEquals(1, queryCalls.get());
        assertEquals(0, closeCalls.get());
        assertEquals("PENDING_PAYMENT", orderStatus(f));
        assertEquals("UNPAID", f.jdbc().queryForObject(
                "SELECT payment_status FROM sales_order WHERE id=?", String.class, f.order().orderId()));
        assertEquals("RESERVED", f.jdbc().queryForObject("""
                SELECT status FROM sales_order_item_reservation WHERE merchant_id=? AND order_id=?
                """, String.class, f.merchantId(), f.order().orderId()));
        assertArrayEquals(new long[]{10L, 2L}, stock(f, f.warehouseId()));
    }

    @Test
    void closeOrderRaceWithWechatPaidRequeriesAndSettlesExactlyOnce() {
        Fixture f = fixture();
        expireOrder(f);
        AtomicInteger queryCalls = new AtomicInteger();
        ServiceException orderPaid = mock(ServiceException.class);
        when(orderPaid.getErrorCode()).thenReturn("ORDERPAID");
        WechatPayGateway gateway = new WechatPayGateway() {
            @Override public boolean isEnabled() { return true; }
            @Override public String appId() { return "wx-v46-test"; }
            @Override public String merchantId() { return "1900000001"; }
            @Override public WechatPayGateway.PaymentInvocation createPrepay(
                    String no, int fen, String openid, String description, String timeExpire) {
                throw new UnsupportedOperationException();
            }
            @Override public Transaction query(String no) {
                if (queryCalls.incrementAndGet() == 1) {
                    return remoteState(f, Transaction.TradeStateEnum.NOTPAY);
                }
                return paidTransaction(f, f.outTradeNo(), f.transactionId());
            }
            @Override public void close(String no) { throw orderPaid; }
            @Override public Transaction parseNotification(String serial, String nonce, String signature,
                    String timestamp, String signatureType, String rawBody) {
                throw new UnsupportedOperationException();
            }
        };

        assertEquals(0, paymentService(f, gateway).closeExpiredOrders());
        assertEquals(2, queryCalls.get(), "ORDERPAID must trigger a second authoritative WeChat query");
        assertEquals("PAID", orderStatus(f));
        assertEquals("PAID", f.jdbc().queryForObject(
                "SELECT payment_status FROM sales_order WHERE id=?", String.class, f.order().orderId()));
        assertArrayEquals(new long[]{8L, 0L}, stock(f, f.warehouseId()));
        assertEquals("DEDUCTED", f.jdbc().queryForObject("""
                SELECT status FROM sales_order_item_reservation WHERE merchant_id=? AND order_id=?
                """, String.class, f.merchantId(), f.order().orderId()));
        assertEquals(1, f.jdbc().queryForObject("""
                SELECT COUNT(*) FROM inventory_txn
                WHERE merchant_id=? AND reference_type='SALES_ORDER'
                  AND reference_id=? AND txn_type='DEDUCT'
                """, Integer.class, f.merchantId(), f.order().orderId()));
        assertEquals(0, f.jdbc().queryForObject("""
                SELECT COUNT(*) FROM inventory_txn
                WHERE merchant_id=? AND reference_type='SALES_ORDER'
                  AND reference_id=? AND txn_type='RELEASE'
                """, Integer.class, f.merchantId(), f.order().orderId()));
    }

}
