package com.jiejie.fahuo.app.integration;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jiejie.fahuo.app.service.ConsumerAddressService;
import com.jiejie.fahuo.app.service.ConsumerOrderService;
import com.jiejie.fahuo.app.service.ConsumerPaymentService;
import com.jiejie.fahuo.app.wechat.WechatPayGateway;
import com.jiejie.fahuo.auth.model.ConsumerPrincipal;
import com.jiejie.fahuo.product.ConsumerPriceQuoteService;
import com.jiejie.fahuo.product.SchemeEPricingService;
import com.wechat.pay.java.core.exception.ServiceException;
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
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;

/**
 * V52 H04: payment callback versus the 15-minute expiry close.
 *
 * The expiry sweep (ConsumerPaymentService.closeExpiredOrders) queries WeChat
 * before closing, and both settlement and close take the sales_order row lock
 * before the payment_transaction row lock, so a same-second race must end in
 * exactly one terminal state with the reservation deducted or released once.
 * Docker is mandatory (no disabledWithoutDocker) so the CI gate can assert
 * the executed count instead of silently skipping, as with V45-3/V45-4.
 */
@Testcontainers
class V52PaymentCloseRaceTest {

    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.4")
            .withDatabaseName("fahuo_v52_it")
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
                           ConsumerOrderService.OrderView order,
                           ConsumerPaymentService payments,
                           AtomicReference<Supplier<Transaction>> remoteQuery,
                           AtomicReference<Runnable> closeHook,
                           AtomicInteger closeCalls,
                           String outTradeNo, String transactionId) {}

    private Fixture fixture() {
        JdbcTemplate jdbc = freshDatabase();
        jdbc.update("INSERT INTO sys_merchant(merchant_code,merchant_name) VALUES('v52-test','V52测试商家')");
        Long merchantId = jdbc.queryForObject(
                "SELECT id FROM sys_merchant WHERE merchant_code='v52-test'", Long.class);
        jdbc.update("""
                INSERT INTO customer(merchant_id,customer_no,wx_openid,display_name,status)
                VALUES(?, 'KHV52001', 'v52-test-openid', 'V52测试客户', 1)
                """, merchantId);
        Long customerId = jdbc.queryForObject(
                "SELECT id FROM customer WHERE merchant_id=? AND wx_openid='v52-test-openid'",
                Long.class, merchantId);
        ConsumerPrincipal principal = new ConsumerPrincipal(customerId, merchantId, "V52测试客户");
        jdbc.update("""
                INSERT INTO product(merchant_id,style_code,product_name,status,deleted,base_price)
                VALUES(?, 'V52-STYLE', 'V52测试商品', 1, 0, 50.00)
                """, merchantId);
        Long productId = jdbc.queryForObject(
                "SELECT id FROM product WHERE merchant_id=? AND style_code='V52-STYLE'",
                Long.class, merchantId);
        jdbc.update("""
                INSERT INTO product_sku
                    (merchant_id,product_id,sku_code,color_name,size_name,status)
                VALUES(?, ?, 'V52-SKU', '黑色', 'M', 1)
                """, merchantId, productId);
        Long skuId = jdbc.queryForObject(
                "SELECT id FROM product_sku WHERE merchant_id=? AND sku_code='V52-SKU'",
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
                VALUES(?, 'V52-WH', 'V52测试仓', 1, 1, 0)
                """, merchantId);
        Long warehouseId = jdbc.queryForObject(
                "SELECT id FROM warehouse WHERE merchant_id=? AND warehouse_code='V52-WH'",
                Long.class, merchantId);
        jdbc.update("""
                INSERT INTO warehouse
                    (merchant_id,warehouse_code,warehouse_name,status,is_default,sort_order)
                VALUES(?, 'V52-WH2', 'V52第二仓', 1, 0, 1)
                """, merchantId);
        Long warehouse2Id = jdbc.queryForObject(
                "SELECT id FROM warehouse WHERE merchant_id=? AND warehouse_code='V52-WH2'",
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
        ConsumerAddressService addressService = new ConsumerAddressService(jdbc, "v52-test");
        var address = transaction.execute(status -> addressService.create(principal,
                new ConsumerAddressService.AddressCommand(
                        "李四", "13800138001", "浙江省", "杭州市", "西湖区",
                        "V52测试路1号", null, true)));
        ConsumerPriceQuoteService quotes = new ConsumerPriceQuoteService(
                jdbc, new SchemeEPricingService(jdbc), "v52-test");
        ConsumerOrderService orders = new ConsumerOrderService(
                jdbc, quotes, addressService, "v52-test");
        var order = transaction.execute(status ->
                orders.createOrder(principal, address.id(), "v52-order-key-001", ""));

        String outTradeNo = "52345678901234567890123456789012";
        jdbc.update("""
                INSERT INTO payment_transaction
                    (merchant_id,order_id,customer_id,payment_channel,attempt_no,
                     out_trade_no,amount,currency,status)
                VALUES(?, ?, ?, 'WECHAT', 1, ?, 100.00, 'CNY', 'PREPAY')
                """, merchantId, order.orderId(), customerId, outTradeNo);

        var remoteQuery = new AtomicReference<Supplier<Transaction>>(() -> null);
        var closeHook = new AtomicReference<Runnable>();
        var closeCalls = new AtomicInteger();
        WechatPayGateway gateway = new WechatPayGateway() {
            @Override public boolean isEnabled() { return true; }
            @Override public String appId() { return "wx-v52-test"; }
            @Override public String merchantId() { return "1900000001"; }
            @Override public WechatPayGateway.PaymentInvocation createPrepay(
                    String no, int fen, String openid, String description, String timeExpire) {
                throw new UnsupportedOperationException();
            }
            @Override public Transaction query(String no) { return remoteQuery.get().get(); }
            @Override public void close(String no) {
                closeCalls.incrementAndGet();
                Runnable hook = closeHook.get();
                if (hook != null) hook.run();
            }
            @Override public Transaction parseNotification(
                    String serial, String nonce, String signature, String timestamp,
                    String signatureType, String rawBody) {
                throw new UnsupportedOperationException();
            }
        };
        ConsumerPaymentService payments = new ConsumerPaymentService(
                jdbc, gateway, orders, new ObjectMapper(),
                new DataSourceTransactionManager(jdbc.getDataSource()), "v52-test");
        return new Fixture(jdbc, merchantId, customerId, warehouseId, warehouse2Id, skuId,
                order, payments, remoteQuery, closeHook, closeCalls,
                outTradeNo, "4200000000000000000000000000000052");
    }

    private Transaction remote(Fixture f, Transaction.TradeStateEnum state, String successTime) {
        TransactionAmount amount = new TransactionAmount();
        amount.setCurrency("CNY");
        amount.setTotal(10000);
        TransactionPayer payer = new TransactionPayer();
        payer.setOpenid("v52-test-openid");
        Transaction txn = new Transaction();
        txn.setAppid("wx-v52-test");
        txn.setMchid("1900000001");
        txn.setOutTradeNo(f.outTradeNo());
        txn.setTransactionId(f.transactionId());
        txn.setTradeState(state);
        txn.setTradeType(Transaction.TradeTypeEnum.JSAPI);
        txn.setAmount(amount);
        txn.setPayer(payer);
        txn.setSuccessTime(successTime);
        return txn;
    }

    /** SUCCESS whose success_time is 30s before the stored payment deadline. */
    private Transaction paidBeforeDeadline(Fixture f) {
        LocalDateTime deadline = f.jdbc().queryForObject(
                "SELECT payment_deadline_at FROM sales_order WHERE id=?",
                (rs, n) -> rs.getTimestamp(1).toLocalDateTime(), f.order().orderId());
        Integer offset = f.jdbc().queryForObject(
                "SELECT TIMESTAMPDIFF(SECOND, UTC_TIMESTAMP(3), NOW(3))", Integer.class);
        ZoneOffset dbOffset = ZoneOffset.ofTotalSeconds(offset == null ? 8 * 3600 : offset);
        String successTime = OffsetDateTime.of(deadline.minusSeconds(30), dbOffset).toString();
        return remote(f, Transaction.TradeStateEnum.SUCCESS, successTime);
    }

    private Transaction paidNow(Fixture f) {
        return remote(f, Transaction.TradeStateEnum.SUCCESS,
                OffsetDateTime.now(ZoneOffset.ofHours(8)).toString());
    }

    private void expire(Fixture f) {
        // ck_sales_order_payment_deadline requires payment_deadline_at >
        // created_at, so backdate both, preserving the 15-minute window:
        // the order was created 16 minutes ago and expired 1 minute ago.
        f.jdbc().update("""
                UPDATE sales_order
                SET created_at=DATE_SUB(NOW(3), INTERVAL 16 MINUTE),
                    payment_deadline_at=DATE_SUB(NOW(3), INTERVAL 1 MINUTE)
                WHERE id=?
                """, f.order().orderId());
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

    private int txnCount(Fixture f, String txnType) {
        return f.jdbc().queryForObject("""
                SELECT COUNT(*) FROM inventory_txn
                WHERE merchant_id=? AND reference_type='SALES_ORDER' AND reference_id=? AND txn_type=?
                """, Integer.class, f.merchantId(), f.order().orderId(), txnType);
    }

    @Test
    void callbackVersusExpiryCloseRaceEndsInSinglePaidTerminalState() throws Exception {
        Fixture f = fixture();
        expire(f);
        Transaction paid = paidBeforeDeadline(f);
        // The sweep's pre-close query still sees NOTPAY; the remote close is
        // slowed down so the verified callback lands in the same window.
        f.remoteQuery().set(() -> remote(f, Transaction.TradeStateEnum.NOTPAY, null));
        f.closeHook().set(() -> {
            try { Thread.sleep(300); } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        CountDownLatch start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            Future<Integer> sweep = pool.submit(() -> {
                start.await();
                return f.payments().closeExpiredOrders();
            });
            Future<?> callback = pool.submit(() -> {
                start.await();
                f.payments().handleVerifiedNotification(paid);
                return null;
            });
            start.countDown();
            int closed = sweep.get(60, TimeUnit.SECONDS);
            callback.get(60, TimeUnit.SECONDS);
            assertTrue(closed == 0 || closed == 1, "sweep closed at most this order");
        }
        // Whichever side won the order lock, money was taken before the
        // deadline, so the only terminal state is PAID: never CLOSED, never
        // PAYMENT_REVIEW, and the reservation is deducted exactly once.
        assertEquals("PAID", orderStatus(f));
        assertEquals("PAID", f.jdbc().queryForObject(
                "SELECT payment_status FROM sales_order WHERE id=?",
                String.class, f.order().orderId()));
        assertEquals(new BigDecimal("100.00"), f.jdbc().queryForObject(
                "SELECT paid_amount FROM sales_order WHERE id=?",
                BigDecimal.class, f.order().orderId()));
        assertEquals("SUCCESS", f.jdbc().queryForObject(
                "SELECT status FROM payment_transaction WHERE merchant_id=? AND out_trade_no=?",
                String.class, f.merchantId(), f.outTradeNo()));
        assertEquals("DEDUCTED", f.jdbc().queryForObject(
                "SELECT status FROM sales_order_item_reservation WHERE merchant_id=? AND order_id=?",
                String.class, f.merchantId(), f.order().orderId()));
        assertArrayEquals(new long[]{8L, 0L}, stock(f, f.warehouseId()));
        assertEquals(1, txnCount(f, "DEDUCT"));
        assertTrue(txnCount(f, "RELEASE") <= 1, "released at most once before repair");
    }

    @Test
    void paidOrderIsNotClosedByExpirySweep() {
        Fixture f = fixture();
        f.payments().handleVerifiedNotification(paidNow(f));
        assertEquals("PAID", orderStatus(f));
        expire(f);
        f.remoteQuery().set(() -> remote(f, Transaction.TradeStateEnum.NOTPAY, null));
        assertEquals(0, f.payments().closeExpiredOrders());
        assertEquals("PAID", orderStatus(f));
        assertEquals(0, f.closeCalls().get(), "no remote close for a paid order");
        assertArrayEquals(new long[]{8L, 0L}, stock(f, f.warehouseId()));
        assertEquals(1, txnCount(f, "DEDUCT"));
        assertEquals(0, txnCount(f, "RELEASE"));
    }

    @Test
    void latePaymentAfterCloseWithoutStockGoesToPaymentReview() {
        Fixture f = fixture();
        expire(f);
        f.remoteQuery().set(() -> remote(f, Transaction.TradeStateEnum.NOTPAY, null));
        assertEquals(1, f.payments().closeExpiredOrders());
        assertEquals("CLOSED", orderStatus(f));
        assertArrayEquals(new long[]{10L, 0L}, stock(f, f.warehouseId()));
        assertEquals(1, txnCount(f, "RELEASE"));
        // Stock is gone by the time the money arrives, so V46 repair cannot
        // re-reserve and the order must park in PAYMENT_REVIEW, not reopen.
        f.jdbc().update("UPDATE inventory SET on_hand_qty=1 WHERE merchant_id=? AND warehouse_id=? AND sku_id=?",
                f.merchantId(), f.warehouseId(), f.skuId());
        f.jdbc().update("UPDATE inventory SET on_hand_qty=0 WHERE merchant_id=? AND warehouse_id=? AND sku_id=?",
                f.merchantId(), f.warehouse2Id(), f.skuId());
        Transaction paid = paidNow(f);
        f.payments().handleVerifiedNotification(paid);
        assertEquals("PAYMENT_REVIEW", orderStatus(f));
        assertEquals("PAID", f.jdbc().queryForObject(
                "SELECT payment_status FROM sales_order WHERE id=?",
                String.class, f.order().orderId()));
        assertEquals(new BigDecimal("100.00"), f.jdbc().queryForObject(
                "SELECT paid_amount FROM sales_order WHERE id=?",
                BigDecimal.class, f.order().orderId()));
        assertEquals("SUCCESS", f.jdbc().queryForObject(
                "SELECT status FROM payment_transaction WHERE merchant_id=? AND out_trade_no=?",
                String.class, f.merchantId(), f.outTradeNo()));
        assertEquals(0, txnCount(f, "DEDUCT"));
        assertArrayEquals(new long[]{1L, 0L}, stock(f, f.warehouseId()));
        // The scheduled review sweep re-queries WeChat and still cannot
        // repair without stock; the order stays in review for refund/manual.
        f.remoteQuery().set(() -> paid);
        assertEquals(0, f.payments().resolvePaymentReviews());
        assertEquals("PAYMENT_REVIEW", orderStatus(f));
    }

    @Test
    void duplicateCallbackIsIdempotentAndDeductsOnce() {
        Fixture f = fixture();
        Transaction paid = paidNow(f);
        f.payments().handleVerifiedNotification(paid);
        f.payments().handleVerifiedNotification(paid);
        f.remoteQuery().set(() -> paid);
        assertEquals("SUCCESS:PAID",
                f.payments().verifyExceptionPayment(f.merchantId(), f.outTradeNo()));
        assertEquals("PAID", orderStatus(f));
        assertEquals(new BigDecimal("100.00"), f.jdbc().queryForObject(
                "SELECT paid_amount FROM sales_order WHERE id=?",
                BigDecimal.class, f.order().orderId()));
        assertArrayEquals(new long[]{8L, 0L}, stock(f, f.warehouseId()));
        assertEquals(1, txnCount(f, "DEDUCT"));
        assertEquals(0, txnCount(f, "RELEASE"));
    }

    @Test
    void expiryCloseReleasesReservationExactlyOnce() {
        Fixture f = fixture();
        expire(f);
        f.remoteQuery().set(() -> remote(f, Transaction.TradeStateEnum.NOTPAY, null));
        assertEquals(1, f.payments().closeExpiredOrders());
        assertEquals(0, f.payments().closeExpiredOrders());
        assertEquals("CLOSED", orderStatus(f));
        assertEquals("UNPAID", f.jdbc().queryForObject(
                "SELECT payment_status FROM sales_order WHERE id=?",
                String.class, f.order().orderId()));
        assertEquals("CLOSED", f.jdbc().queryForObject(
                "SELECT status FROM payment_transaction WHERE merchant_id=? AND out_trade_no=?",
                String.class, f.merchantId(), f.outTradeNo()));
        assertEquals("RELEASED", f.jdbc().queryForObject(
                "SELECT status FROM sales_order_item_reservation WHERE merchant_id=? AND order_id=?",
                String.class, f.merchantId(), f.order().orderId()));
        assertArrayEquals(new long[]{10L, 0L}, stock(f, f.warehouseId()));
        assertEquals(1, txnCount(f, "RELEASE"));
        assertEquals(0, txnCount(f, "DEDUCT"));
    }

    @Test
    void wechatCloseReportingOrderPaidSettlesInsteadOfClosing() {
        Fixture f = fixture();
        expire(f);
        Transaction paid = paidBeforeDeadline(f);
        AtomicInteger queries = new AtomicInteger();
        // First query (pre-close) sees NOTPAY; after the remote close refuses
        // with ORDERPAID, the reconciliation query sees SUCCESS.
        f.remoteQuery().set(() -> queries.incrementAndGet() == 1
                ? remote(f, Transaction.TradeStateEnum.NOTPAY, null) : paid);
        f.closeHook().set(() -> {
            throw new ServiceException(null, 400,
                    "{\"code\":\"ORDERPAID\",\"message\":\"order paid\"}");
        });
        assertEquals(0, f.payments().closeExpiredOrders());
        assertEquals("PAID", orderStatus(f));
        assertEquals("SUCCESS", f.jdbc().queryForObject(
                "SELECT status FROM payment_transaction WHERE merchant_id=? AND out_trade_no=?",
                String.class, f.merchantId(), f.outTradeNo()));
        assertArrayEquals(new long[]{8L, 0L}, stock(f, f.warehouseId()));
        assertEquals(1, txnCount(f, "DEDUCT"));
        assertEquals(0, txnCount(f, "RELEASE"));
    }

    @Test
    void userPayingRemoteStateDefersCloseUntilCallbackSettles() {
        Fixture f = fixture();
        expire(f);
        f.remoteQuery().set(() -> remote(f, Transaction.TradeStateEnum.USERPAYING, null));
        assertEquals(0, f.payments().closeExpiredOrders());
        assertEquals("PENDING_PAYMENT", orderStatus(f));
        assertEquals(0, f.closeCalls().get(), "no remote close while user is paying");
        assertArrayEquals(new long[]{10L, 2L}, stock(f, f.warehouseId()));
        assertEquals(0, txnCount(f, "RELEASE"));
        f.payments().handleVerifiedNotification(paidBeforeDeadline(f));
        assertEquals("PAID", orderStatus(f));
        assertArrayEquals(new long[]{8L, 0L}, stock(f, f.warehouseId()));
        assertEquals(1, txnCount(f, "DEDUCT"));
    }

    @Test
    void orderNotExistOnExpiryClosesOrderAndReleasesReservation() {
        Fixture f = fixture();
        expire(f);
        f.remoteQuery().set(() -> {
            throw new ServiceException(null, 404,
                    "{\"code\":\"ORDER_NOT_EXIST\",\"message\":\"order not exist\"}");
        });
        assertEquals(1, f.payments().closeExpiredOrders());
        assertEquals("CLOSED", orderStatus(f));
        assertEquals("CLOSED", f.jdbc().queryForObject(
                "SELECT status FROM payment_transaction WHERE merchant_id=? AND out_trade_no=?",
                String.class, f.merchantId(), f.outTradeNo()));
        assertEquals("RELEASED", f.jdbc().queryForObject(
                "SELECT status FROM sales_order_item_reservation WHERE merchant_id=? AND order_id=?",
                String.class, f.merchantId(), f.order().orderId()));
        assertArrayEquals(new long[]{10L, 0L}, stock(f, f.warehouseId()));
        assertEquals(1, txnCount(f, "RELEASE"));
    }
}
