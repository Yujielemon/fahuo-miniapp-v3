package com.jiejie.fahuo.app.integration;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jiejie.fahuo.app.service.AdminOrderService;
import com.jiejie.fahuo.app.service.AdminShippingService;
import com.jiejie.fahuo.app.service.ConsumerAddressService;
import com.jiejie.fahuo.app.service.ConsumerOrderService;
import com.jiejie.fahuo.app.service.ConsumerPaymentService;
import com.jiejie.fahuo.app.service.OrderExportService;
import com.jiejie.fahuo.app.service.ShareOrderService;
import com.jiejie.fahuo.app.service.SharePaymentService;
import com.jiejie.fahuo.app.service.WechatSubscribeMessageService;
import com.jiejie.fahuo.app.wechat.WechatPayGateway;
import com.jiejie.fahuo.app.wechat.WechatRefundGateway;
import com.jiejie.fahuo.auth.model.ConsumerPrincipal;
import com.jiejie.fahuo.product.ConsumerPriceQuoteService;
import com.jiejie.fahuo.product.SchemeEPricingService;
import com.jiejie.fahuo.system.service.OperationLogService;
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
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * P0 F12: duplicate collection must never be cleared by reservation repair.
 *
 * Payable 100, first success cannot deduct (reservation short), a second
 * distinct transaction also succeeds (collected 200). After the reservation
 * is corrected, replaying the first notification / active query / scheduled
 * sweep must keep PAYMENT_REVIEW with the real collected amount and reason,
 * without deducting stock, generating fulfillment tasks or re-entering the
 * Qianniu export pool. A single clean payment still repairs, and a legal
 * share prepay + price-difference split is not a duplicate. Split normal
 * successes are anomalous (a normal attempt is always for the full
 * payable; the fulfilment guard accepts exactly one successful normal
 * payment of exactly the payable), so even a 60 + 40 split summing to
 * payable stays in manual review: no deduction, no tasks, no export.
 *
 * Directly inserted payment attempts are constructed state: the sequential
 * preparePayment flow never creates a second attempt once one is SUCCESS
 * (see report for the delayed-notification / reconcile-close race that can
 * still produce two distinct successes). Synthetic data, mock gateway,
 * isolated MySQL 8.4 only.
 */
@Testcontainers
class P0F12DuplicateCollectionGuardTest {

    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.4")
            .withDatabaseName("fahuo_f12_it")
            .withUsername("test")
            .withPassword("test")
            .withEnv("MYSQL_ROOT_HOST", "%");

    private record Fixture(JdbcTemplate jdbc, long merchantId, long actorId, long customerId,
                           long productId, long skuId, long sku2Id,
                           long warehouseId, long warehouse2Id,
                           ConsumerPrincipal principal, long addressId, long cartId,
                           ConsumerOrderService orders, ConsumerPaymentService payments,
                           OrderExportService exports, ShareOrderService share,
                           SharePaymentService sharePayments, String shareCode,
                           TransactionTemplate tx, AtomicReference<Transaction> remote) {}

    private Fixture fixture() {
        JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(
                MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword()));
        Flyway.configure().dataSource(jdbc.getDataSource()).locations("classpath:db/migration")
                .cleanDisabled(false).load().clean();
        Flyway.configure().dataSource(jdbc.getDataSource()).locations("classpath:db/migration")
                .load().migrate();

        jdbc.update("INSERT INTO sys_merchant(merchant_code,merchant_name) VALUES('f12-test','F12测试商家')");
        long merchantId = jdbc.queryForObject(
                "SELECT id FROM sys_merchant WHERE merchant_code='f12-test'", Long.class);
        jdbc.update("""
                INSERT INTO sys_staff(merchant_id,username,password_hash,display_name,status,failed_login_count,password_changed_at)
                VALUES(?,'actor','test-only-hash','actor',1,0,NOW(3))""", merchantId);
        long actorId = jdbc.queryForObject(
                "SELECT id FROM sys_staff WHERE merchant_id=? AND username='actor'", Long.class, merchantId);
        jdbc.update("""
                INSERT INTO customer(merchant_id,customer_no,wx_openid,display_name,status)
                VALUES(?,'KHF12001','f12-test-openid','F12测试客户',1)""", merchantId);
        long customerId = jdbc.queryForObject(
                "SELECT id FROM customer WHERE merchant_id=? AND wx_openid='f12-test-openid'",
                Long.class, merchantId);
        ConsumerPrincipal principal = new ConsumerPrincipal(customerId, merchantId, "F12测试客户");
        jdbc.update("""
                INSERT INTO product(merchant_id,style_code,product_name,status,deleted,base_price,visibility)
                VALUES(?,'F12-STYLE','F12测试商品',1,0,50.00,'PUBLIC')""", merchantId);
        long productId = jdbc.queryForObject(
                "SELECT id FROM product WHERE merchant_id=? AND style_code='F12-STYLE'", Long.class, merchantId);
        jdbc.update("INSERT INTO product_sku(merchant_id,product_id,sku_code,color_name,size_name,status) VALUES(?,?,'F12-SKU','黑色','M',1)",
                merchantId, productId);
        long skuId = jdbc.queryForObject(
                "SELECT id FROM product_sku WHERE merchant_id=? AND sku_code='F12-SKU'", Long.class, merchantId);
        jdbc.update("INSERT INTO product_sku(merchant_id,product_id,sku_code,color_name,size_name,status) VALUES(?,?,'F12-SKU2','白色','L',1)",
                merchantId, productId);
        long sku2Id = jdbc.queryForObject(
                "SELECT id FROM product_sku WHERE merchant_id=? AND sku_code='F12-SKU2'", Long.class, merchantId);
        jdbc.update("INSERT INTO warehouse(merchant_id,warehouse_code,warehouse_name,status,is_default,sort_order) VALUES(?,'F12-WH','F12一仓',1,1,0)",
                merchantId);
        long warehouseId = jdbc.queryForObject(
                "SELECT id FROM warehouse WHERE merchant_id=? AND warehouse_code='F12-WH'", Long.class, merchantId);
        jdbc.update("INSERT INTO warehouse(merchant_id,warehouse_code,warehouse_name,status,is_default,sort_order) VALUES(?,'F12-WH2','F12二仓',1,0,1)",
                merchantId);
        long warehouse2Id = jdbc.queryForObject(
                "SELECT id FROM warehouse WHERE merchant_id=? AND warehouse_code='F12-WH2'", Long.class, merchantId);
        // SKU only in warehouse 1, SKU2 only in warehouse 2 (MULTI-capable).
        jdbc.update("INSERT INTO inventory(merchant_id,warehouse_id,sku_id,on_hand_qty,reserved_qty) VALUES(?,?,?,?,0)",
                merchantId, warehouseId, skuId, 10);
        jdbc.update("INSERT INTO inventory(merchant_id,warehouse_id,sku_id,on_hand_qty,reserved_qty) VALUES(?,?,?,?,0)",
                merchantId, warehouse2Id, skuId, 0);
        jdbc.update("INSERT INTO inventory(merchant_id,warehouse_id,sku_id,on_hand_qty,reserved_qty) VALUES(?,?,?,?,0)",
                merchantId, warehouseId, sku2Id, 0);
        jdbc.update("INSERT INTO inventory(merchant_id,warehouse_id,sku_id,on_hand_qty,reserved_qty) VALUES(?,?,?,?,0)",
                merchantId, warehouse2Id, sku2Id, 10);
        jdbc.update("INSERT INTO merchant_shipping_config(merchant_id,flat_shipping_fee,status) VALUES(?,0.00,1)",
                merchantId);
        jdbc.update("INSERT INTO consumer_cart(merchant_id,customer_id) VALUES(?,?)", merchantId, customerId);
        long cartId = jdbc.queryForObject(
                "SELECT id FROM consumer_cart WHERE merchant_id=? AND customer_id=?", Long.class, merchantId, customerId);

        var manager = new DataSourceTransactionManager(jdbc.getDataSource());
        TransactionTemplate tx = new TransactionTemplate(manager);
        ConsumerAddressService addresses = new ConsumerAddressService(jdbc, "f12-test");
        var address = tx.execute(s -> addresses.create(principal,
                new ConsumerAddressService.AddressCommand(
                        "李四", "13800138001", "浙江省", "杭州市", "西湖区", "F12路1号", null, true)));
        ConsumerOrderService orders = new ConsumerOrderService(jdbc,
                new ConsumerPriceQuoteService(jdbc, new SchemeEPricingService(jdbc), "f12-test"),
                addresses, "f12-test");
        OperationLogService logs = new OperationLogService(jdbc);
        AdminOrderService adminOrders = new AdminOrderService(jdbc, manager, orders, logs);
        OrderExportService exports = new OrderExportService(jdbc, manager,
                new AdminShippingService(jdbc, manager, adminOrders), logs);

        var remote = new AtomicReference<Transaction>();
        WechatPayGateway gateway = new WechatPayGateway() {
            @Override public boolean isEnabled() { return true; }
            @Override public String appId() { return "wx-f12-test"; }
            @Override public String merchantId() { return "1900000001"; }
            @Override public PaymentInvocation createPrepay(String n, int v, String o, String d, String t) {
                throw new UnsupportedOperationException();
            }
            @Override public Transaction query(String n) { return remote.get(); }
            @Override public void close(String n) { throw new UnsupportedOperationException(); }
            @Override public Transaction parseNotification(String a, String b, String c, String d, String e, String body) {
                throw new UnsupportedOperationException();
            }
        };
        ConsumerPaymentService payments = new ConsumerPaymentService(
                jdbc, gateway, orders, new ObjectMapper(), manager, "f12-test");
        ShareOrderService share = new ShareOrderService(jdbc, manager, orders, logs,
                new WechatSubscribeMessageService(jdbc, "", "", Map.of()));
        // Mock share payment requires WeChat disabled; the normal-chain
        // gateway above stays enabled for ConsumerPaymentService.
        WechatPayGateway shareGateway = new WechatPayGateway() {
            @Override public boolean isEnabled() { return false; }
            @Override public String appId() { return "wx-f12-test"; }
            @Override public String merchantId() { return "1900000001"; }
            @Override public PaymentInvocation createPrepay(String n, int v, String o, String d, String t) {
                throw new UnsupportedOperationException();
            }
            @Override public Transaction query(String n) { throw new UnsupportedOperationException(); }
            @Override public void close(String n) { throw new UnsupportedOperationException(); }
            @Override public Transaction parseNotification(String a, String b, String c, String d, String e, String body) {
                throw new UnsupportedOperationException();
            }
        };
        SharePaymentService sharePayments = new SharePaymentService(jdbc, shareGateway,
                new WechatRefundGateway() {
                    @Override public boolean refundCreationEnabled() { return false; }
                    @Override public boolean isEnabled() { return false; }
                    @Override public RefundResult createRefund(String t, String o, long r, long total, String reason) {
                        throw new UnsupportedOperationException();
                    }
                    @Override public RefundResult queryRefund(String o) { throw new UnsupportedOperationException(); }
                    @Override public String parseRefundNotification(String a, String b, String c, String d, String e, String body) {
                        throw new UnsupportedOperationException();
                    }
                },
                share, new WechatSubscribeMessageService(jdbc, "", "", Map.of()),
                new ObjectMapper(), manager, "f12-test", true);
        var link = share.createLink(merchantId, actorId,
                new ShareOrderService.LinkCommand(productId, null, null, null, null, false));
        return new Fixture(jdbc, merchantId, actorId, customerId, productId, skuId, sku2Id,
                warehouseId, warehouse2Id, principal, address.id(), cartId,
                orders, payments, exports, share, sharePayments, link.shareCode(), tx, remote);
    }

    /** Pending SINGLE order: qty 2 @50 = payable 100.00, reserved in warehouse 1. */
    private ConsumerOrderService.OrderView createOrder(Fixture f, String key) {
        f.jdbc().update("DELETE FROM consumer_cart_item WHERE merchant_id=? AND cart_id=?",
                f.merchantId(), f.cartId());
        f.jdbc().update("INSERT INTO consumer_cart_item(merchant_id,cart_id,sku_id,quantity,is_selected) VALUES(?,?,?,?,1)",
                f.merchantId(), f.cartId(), f.skuId(), 2);
        return f.tx().execute(s -> f.orders().createOrder(f.principal(), f.addressId(), key, ""));
    }

    private void insertAttempt(Fixture f, long orderId, int attemptNo, String outTradeNo, String amount) {
        f.jdbc().update("""
                INSERT INTO payment_transaction(merchant_id,order_id,customer_id,payment_channel,attempt_no,out_trade_no,amount,currency,status)
                VALUES(?,?,?,'WECHAT',?,?,?,'CNY','PREPAY')""",
                f.merchantId(), orderId, f.customerId(), attemptNo, outTradeNo, new BigDecimal(amount));
    }

    private Transaction paidTxn(String outTradeNo, String txnId, int fen) {
        TransactionAmount amount = new TransactionAmount();
        amount.setCurrency("CNY");
        amount.setTotal(fen);
        TransactionPayer payer = new TransactionPayer();
        payer.setOpenid("f12-test-openid");
        Transaction t = new Transaction();
        t.setAppid("wx-f12-test");
        t.setMchid("1900000001");
        t.setOutTradeNo(outTradeNo);
        t.setTransactionId(txnId);
        t.setTradeState(Transaction.TradeStateEnum.SUCCESS);
        t.setTradeType(Transaction.TradeTypeEnum.JSAPI);
        t.setAmount(amount);
        t.setPayer(payer);
        t.setSuccessTime(OffsetDateTime.now(ZoneOffset.ofHours(8)).toString());
        return t;
    }

    private String orderStatus(Fixture f, long orderId) {
        return f.jdbc().queryForObject("SELECT order_status FROM sales_order WHERE id=?",
                String.class, orderId);
    }

    private BigDecimal paidAmount(Fixture f, long orderId) {
        return f.jdbc().queryForObject("SELECT paid_amount FROM sales_order WHERE id=?",
                BigDecimal.class, orderId);
    }

    private String reviewReason(Fixture f, long orderId) {
        return f.jdbc().queryForObject("SELECT payment_review_reason FROM sales_order WHERE id=?",
                String.class, orderId);
    }

    private long[] stock(Fixture f, long warehouseId, long skuId) {
        return f.jdbc().queryForObject("""
                SELECT on_hand_qty,reserved_qty FROM inventory
                WHERE merchant_id=? AND warehouse_id=? AND sku_id=?""",
                (rs, n) -> new long[]{rs.getLong(1), rs.getLong(2)},
                f.merchantId(), warehouseId, skuId);
    }

    private long taskCount(Fixture f, long orderId) {
        return f.jdbc().queryForObject(
                "SELECT COUNT(*) FROM order_fulfillment WHERE merchant_id=? AND order_id=?",
                Long.class, f.merchantId(), orderId);
    }

    private long poolTotal(Fixture f) {
        return f.exports().pool(f.merchantId(), null, null, false, 1, 20).total();
    }

    private void assertDuplicateHeld(Fixture f, long orderId) {
        assertEquals("PAYMENT_REVIEW", orderStatus(f, orderId));
        assertEquals(new BigDecimal("200.00"), paidAmount(f, orderId));
        String reason = reviewReason(f, orderId);
        assertNotNull(reason, "duplicate-collection reason must be kept");
        assertTrue(reason.contains("重复收款"), reason);
        assertEquals(new BigDecimal("200.00"), f.jdbc().queryForObject("""
                SELECT COALESCE(SUM(amount),0) FROM payment_transaction
                WHERE order_id=? AND status='SUCCESS'""", BigDecimal.class, orderId));
        assertEquals(2L, f.jdbc().queryForObject("""
                SELECT COUNT(*) FROM payment_transaction
                WHERE order_id=? AND status='SUCCESS'""", Long.class, orderId));
        assertEquals(0L, taskCount(f, orderId));
        assertEquals(0L, poolTotal(f), "duplicate-paid order must not re-enter export pool");
    }

    /** F12 core: 100 payable, two distinct successes (200), repair must not clear. */
    @Test
    void duplicateCollectionRepairDoesNotClearReview() {
        Fixture f = fixture();
        var order = createOrder(f, "f12-order-00000001");
        insertAttempt(f, order.orderId(), 1, "F120000000000000000000000000001", "100.00");
        // First success cannot deduct: reservation row short (1 of 2).
        f.jdbc().update("UPDATE sales_order_item_reservation SET quantity=1 WHERE order_id=?", order.orderId());
        f.payments().handleVerifiedNotification(paidTxn("F120000000000000000000000000001",
                "4200000000000000000000000000000201", 10000));
        assertEquals("PAYMENT_REVIEW", orderStatus(f, order.orderId()));
        // Second, distinct transaction also succeeds (constructed attempt).
        insertAttempt(f, order.orderId(), 2, "F120000000000000000000000000002", "100.00");
        f.payments().handleVerifiedNotification(paidTxn("F120000000000000000000000000002",
                "4200000000000000000000000000000202", 10000));
        assertDuplicateHeld(f, order.orderId());

        // Reservation corrected; replay first notification, active query and
        // scheduled sweep all share the settlement path and must stay held.
        f.jdbc().update("UPDATE sales_order_item_reservation SET quantity=2 WHERE order_id=?", order.orderId());
        Transaction first = paidTxn("F120000000000000000000000000001",
                "4200000000000000000000000000000201", 10000);
        f.payments().handleVerifiedNotification(first);
        assertDuplicateHeld(f, order.orderId());
        f.remote().set(first);
        assertEquals("SUCCESS:PAYMENT_REVIEW",
                f.payments().verifyExceptionPayment(f.merchantId(), "F120000000000000000000000000001"));
        assertEquals(0, f.payments().resolvePaymentReviews());
        assertDuplicateHeld(f, order.orderId());
        // Nothing deducted, reservation still held, no refund auto-created.
        assertArrayEquals(new long[]{10L, 2L}, stock(f, f.warehouseId(), f.skuId()));
        assertEquals("RESERVED", f.jdbc().queryForObject(
                "SELECT status FROM sales_order_item_reservation WHERE order_id=?",
                String.class, order.orderId()));
        assertEquals(0L, f.jdbc().queryForObject(
                "SELECT COUNT(*) FROM payment_refund WHERE merchant_id=?", Long.class, f.merchantId()));
    }

    /** Reverse order: attempt 2 settles first, attempt 1 is the duplicate. */
    @Test
    void reverseOrderDuplicateAlsoHeld() {
        Fixture f = fixture();
        var order = createOrder(f, "f12-order-00000002");
        insertAttempt(f, order.orderId(), 1, "F120000000000000000000000000011", "100.00");
        insertAttempt(f, order.orderId(), 2, "F120000000000000000000000000012", "100.00");
        f.jdbc().update("UPDATE sales_order_item_reservation SET quantity=1 WHERE order_id=?", order.orderId());
        f.payments().handleVerifiedNotification(paidTxn("F120000000000000000000000000012",
                "4200000000000000000000000000000212", 10000));
        assertEquals("PAYMENT_REVIEW", orderStatus(f, order.orderId()));
        f.payments().handleVerifiedNotification(paidTxn("F120000000000000000000000000011",
                "4200000000000000000000000000000211", 10000));
        assertDuplicateHeld(f, order.orderId());
        f.jdbc().update("UPDATE sales_order_item_reservation SET quantity=2 WHERE order_id=?", order.orderId());
        f.payments().handleVerifiedNotification(paidTxn("F120000000000000000000000000012",
                "4200000000000000000000000000000212", 10000));
        f.payments().handleVerifiedNotification(paidTxn("F120000000000000000000000000011",
                "4200000000000000000000000000000211", 10000));
        assertDuplicateHeld(f, order.orderId());
        assertArrayEquals(new long[]{10L, 2L}, stock(f, f.warehouseId(), f.skuId()));
    }

    /**
     * Concurrent distinct notifications: the first settler sees the other
     * attempt still unresolved and holds without deducting; the second is
     * the duplicate. Neither auto-deducts, generates tasks or exports --
     * manual handling decides refund/shipment. (Sequential duplicate
     * after deduction is covered separately and never re-deducts.)
     */
    @Test
    void concurrentDistinctNotificationsHeldWithoutDeduction() throws Exception {
        Fixture f = fixture();
        var order = createOrder(f, "f12-order-00000003");
        insertAttempt(f, order.orderId(), 1, "F120000000000000000000000000021", "100.00");
        insertAttempt(f, order.orderId(), 2, "F120000000000000000000000000022", "100.00");
        CountDownLatch start = new CountDownLatch(1);
        Callable<Void> first = () -> {
            start.await(5, TimeUnit.SECONDS);
            f.payments().handleVerifiedNotification(paidTxn("F120000000000000000000000000021",
                    "4200000000000000000000000000000221", 10000));
            return null;
        };
        Callable<Void> second = () -> {
            start.await(5, TimeUnit.SECONDS);
            f.payments().handleVerifiedNotification(paidTxn("F120000000000000000000000000022",
                    "4200000000000000000000000000000222", 10000));
            return null;
        };
        try (var pool = Executors.newFixedThreadPool(2)) {
            Future<Void> a = pool.submit(first);
            Future<Void> b = pool.submit(second);
            start.countDown();
            a.get(30, TimeUnit.SECONDS);
            b.get(30, TimeUnit.SECONDS);
            // Concurrent replays of both must not clear or re-deduct.
            Future<Void> c = pool.submit(first);
            Future<Void> d = pool.submit(second);
            c.get(30, TimeUnit.SECONDS);
            d.get(30, TimeUnit.SECONDS);
        }
        assertDuplicateHeld(f, order.orderId());
        assertArrayEquals(new long[]{10L, 2L}, stock(f, f.warehouseId(), f.skuId()));
        assertEquals("RESERVED", f.jdbc().queryForObject(
                "SELECT status FROM sales_order_item_reservation WHERE order_id=?",
                String.class, order.orderId()));
    }

    /** Same-transaction replay of a single clean payment still repairs once. */
    @Test
    void singlePaymentReplayRepairsAndIsIdempotent() {
        Fixture f = fixture();
        var order = createOrder(f, "f12-order-00000004");
        insertAttempt(f, order.orderId(), 1, "F120000000000000000000000000031", "100.00");
        f.jdbc().update("UPDATE sales_order_item_reservation SET quantity=1 WHERE order_id=?", order.orderId());
        Transaction txn = paidTxn("F120000000000000000000000000031",
                "4200000000000000000000000000000231", 10000);
        f.payments().handleVerifiedNotification(txn);
        assertEquals("PAYMENT_REVIEW", orderStatus(f, order.orderId()));
        f.jdbc().update("UPDATE sales_order_item_reservation SET quantity=2 WHERE order_id=?", order.orderId());
        f.payments().handleVerifiedNotification(txn);
        assertEquals("PAID", orderStatus(f, order.orderId()));
        assertEquals(new BigDecimal("100.00"), paidAmount(f, order.orderId()));
        assertNull(reviewReason(f, order.orderId()));
        assertArrayEquals(new long[]{8L, 0L}, stock(f, f.warehouseId(), f.skuId()));
        assertEquals(1L, poolTotal(f));
        f.payments().handleVerifiedNotification(txn);
        assertEquals("PAID", orderStatus(f, order.orderId()));
        assertArrayEquals(new long[]{8L, 0L}, stock(f, f.warehouseId(), f.skuId()));
    }

    /** Already deducted, then duplicate: held, never re-deducted or rolled back. */
    @Test
    void duplicateAfterDeductedHeldWithoutDoubleDeduction() {
        Fixture f = fixture();
        var order = createOrder(f, "f12-order-00000005");
        insertAttempt(f, order.orderId(), 1, "F120000000000000000000000000041", "100.00");
        Transaction first = paidTxn("F120000000000000000000000000041",
                "4200000000000000000000000000000241", 10000);
        f.payments().handleVerifiedNotification(first);
        assertEquals("PAID", orderStatus(f, order.orderId()));
        assertEquals(1L, poolTotal(f));
        insertAttempt(f, order.orderId(), 2, "F120000000000000000000000000042", "100.00");
        f.payments().handleVerifiedNotification(paidTxn("F120000000000000000000000000042",
                "4200000000000000000000000000000242", 10000));
        assertDuplicateHeld(f, order.orderId());
        f.payments().handleVerifiedNotification(first);
        assertDuplicateHeld(f, order.orderId());
        assertArrayEquals(new long[]{8L, 0L}, stock(f, f.warehouseId(), f.skuId()));
    }

    /**
     * Duplicate with a refund already in flight (constructed refund row):
     * repair must not clear, deduct, or create another refund. The
     * single-payment refund block itself is #92 / PR #93, not reimplemented.
     */
    @Test
    void duplicateWithRefundInFlightHeldAndNoAutoRefund() {
        Fixture f = fixture();
        var order = createOrder(f, "f12-order-00000006");
        insertAttempt(f, order.orderId(), 1, "F120000000000000000000000000051", "100.00");
        f.jdbc().update("UPDATE sales_order_item_reservation SET quantity=1 WHERE order_id=?", order.orderId());
        f.payments().handleVerifiedNotification(paidTxn("F120000000000000000000000000051",
                "4200000000000000000000000000000251", 10000));
        insertAttempt(f, order.orderId(), 2, "F120000000000000000000000000052", "100.00");
        f.payments().handleVerifiedNotification(paidTxn("F120000000000000000000000000052",
                "4200000000000000000000000000000252", 10000));
        long paymentId = f.jdbc().queryForObject(
                "SELECT id FROM payment_transaction WHERE out_trade_no='F120000000000000000000000000052'",
                Long.class);
        f.jdbc().update("""
                INSERT INTO payment_refund(merchant_id,payment_id,operator_id,idempotency_key,out_refund_no,amount,reason,status)
                VALUES(?,?,?,?,?,?,?,?)""",
                f.merchantId(), paymentId, f.actorId(), "f12-refund-1", "F12REFUND0000000000000000000001",
                new BigDecimal("100.00"), "重复收款退款", "PROCESSING");
        f.jdbc().update("UPDATE sales_order_item_reservation SET quantity=2 WHERE order_id=?", order.orderId());
        f.payments().handleVerifiedNotification(paidTxn("F120000000000000000000000000051",
                "4200000000000000000000000000000251", 10000));
        assertDuplicateHeld(f, order.orderId());
        assertArrayEquals(new long[]{10L, 2L}, stock(f, f.warehouseId(), f.skuId()));
        assertEquals(1L, f.jdbc().queryForObject(
                "SELECT COUNT(*) FROM payment_refund WHERE merchant_id=?", Long.class, f.merchantId()));
        assertEquals("PROCESSING", f.jdbc().queryForObject(
                "SELECT status FROM payment_refund WHERE merchant_id=?", String.class, f.merchantId()));
    }

    /**
     * Legal share split: INITIAL 80 + PRICE_DIFF 20 = payable 100 converts
     * PAID and enters the pool; a later normal 100 success is the duplicate.
     */
    @Test
    void sharePrepayPlusPriceDiffIsNotDuplicate() {
        Fixture f = fixture();
        var submitted = f.share().submit(f.principal(), new ShareOrderService.SubmitCommand(
                f.shareCode(), new BigDecimal("80.00"), f.skuId(), null, "f12-share-1", null, "MANUAL",
                "张三", "13800138000", "浙江省", "杭州市", "西湖区", "测试路1号", null));
        long shareOrderId = submitted.order().id();
        f.sharePayments().mockPaySuccess(f.principal(), shareOrderId);
        f.share().review(f.merchantId(), f.actorId(), shareOrderId,
                new ShareOrderService.ReviewCommand("APPROVE", f.skuId(),
                        new BigDecimal("100.00"), BigDecimal.ZERO, "核价补差"));
        f.share().confirmPrice(f.principal(), shareOrderId);
        var paid = f.sharePayments().mockPaySuccess(f.principal(), shareOrderId);
        assertEquals("PAID", paid.status());
        long orderId = f.jdbc().queryForObject(
                "SELECT sales_order_id FROM share_order WHERE id=?", Long.class, shareOrderId);
        assertEquals("PAID", orderStatus(f, orderId));
        assertEquals(new BigDecimal("100.00"), paidAmount(f, orderId));
        assertEquals(new BigDecimal("100.00"), f.jdbc().queryForObject("""
                SELECT COALESCE(SUM(amount),0) FROM share_payment_transaction
                WHERE share_order_id=? AND status='SUCCESS'""", BigDecimal.class, shareOrderId));
        assertEquals(List.of("INITIAL", "PRICE_DIFF"), f.jdbc().queryForList("""
                SELECT purpose FROM share_payment_transaction
                WHERE share_order_id=? AND status='SUCCESS' ORDER BY id""", String.class, shareOrderId));
        assertArrayEquals(new long[]{9L, 0L}, stock(f, f.warehouseId(), f.skuId()));
        assertEquals(1L, poolTotal(f), "legal share split must stay exportable");

        // A normal-chain 100 success on top is duplicate collection.
        insertAttempt(f, orderId, 1, "F120000000000000000000000000061", "100.00");
        Transaction dup = paidTxn("F120000000000000000000000000061",
                "4200000000000000000000000000000261", 10000);
        f.payments().handleVerifiedNotification(dup);
        assertEquals("PAYMENT_REVIEW", orderStatus(f, orderId));
        assertEquals(new BigDecimal("200.00"), paidAmount(f, orderId));
        f.payments().handleVerifiedNotification(dup);
        assertEquals("PAYMENT_REVIEW", orderStatus(f, orderId));
        assertEquals(new BigDecimal("200.00"), paidAmount(f, orderId));
        assertTrue(reviewReason(f, orderId).contains("重复收款"), reviewReason(f, orderId));
        assertArrayEquals(new long[]{9L, 0L}, stock(f, f.warehouseId(), f.skuId()));
        assertEquals(0L, poolTotal(f));
        assertEquals(0L, taskCount(f, orderId));
    }

    /**
     * Constructed split normal payments (attempt amounts are always the full
     * payable in production): under-collection is held, and even after
     * distinct successes sum exactly to payable the order stays in manual
     * review -- the fulfilment guard accepts only a single full-payable
     * normal success, so auto-deducting/exporting a split would strand it.
     * Replay, active query and scheduled sweep must all keep it held.
     */
    @Test
    void underCollectedHeldUntilAmountsReconcile() {
        Fixture f = fixture();
        var order = createOrder(f, "f12-order-00000007");
        insertAttempt(f, order.orderId(), 1, "F120000000000000000000000000071", "60.00");
        Transaction sixty = paidTxn("F120000000000000000000000000071",
                "4200000000000000000000000000000271", 6000);
        f.payments().handleVerifiedNotification(sixty);
        assertEquals("PAYMENT_REVIEW", orderStatus(f, order.orderId()));
        assertEquals(new BigDecimal("60.00"), paidAmount(f, order.orderId()));
        assertArrayEquals(new long[]{10L, 2L}, stock(f, f.warehouseId(), f.skuId()));
        f.payments().handleVerifiedNotification(sixty);
        assertEquals("PAYMENT_REVIEW", orderStatus(f, order.orderId()));
        assertArrayEquals(new long[]{10L, 2L}, stock(f, f.warehouseId(), f.skuId()));

        insertAttempt(f, order.orderId(), 2, "F120000000000000000000000000072", "40.00");
        Transaction forty = paidTxn("F120000000000000000000000000072",
                "4200000000000000000000000000000272", 4000);
        f.payments().handleVerifiedNotification(forty);
        assertEquals("PAYMENT_REVIEW", orderStatus(f, order.orderId()));
        assertEquals(new BigDecimal("100.00"), paidAmount(f, order.orderId()));
        assertTrue(reviewReason(f, order.orderId()).contains("分笔"), reviewReason(f, order.orderId()));

        // Reservation is intact and amounts reconcile, yet no entry point
        // may auto-clear a split normal collection.
        f.payments().handleVerifiedNotification(sixty);
        f.payments().handleVerifiedNotification(forty);
        f.remote().set(sixty);
        assertEquals("SUCCESS:PAYMENT_REVIEW",
                f.payments().verifyExceptionPayment(f.merchantId(), "F120000000000000000000000000071"));
        assertEquals(0, f.payments().resolvePaymentReviews());
        assertEquals("PAYMENT_REVIEW", orderStatus(f, order.orderId()));
        assertEquals(new BigDecimal("100.00"), paidAmount(f, order.orderId()));
        assertTrue(reviewReason(f, order.orderId()).contains("分笔"), reviewReason(f, order.orderId()));
        assertArrayEquals(new long[]{10L, 2L}, stock(f, f.warehouseId(), f.skuId()));
        assertEquals("RESERVED", f.jdbc().queryForObject(
                "SELECT status FROM sales_order_item_reservation WHERE order_id=?",
                String.class, order.orderId()));
        assertEquals(0L, taskCount(f, order.orderId()));
        assertEquals(0L, poolTotal(f), "split-paid order must not enter export pool");
        assertEquals(0L, f.jdbc().queryForObject(
                "SELECT COUNT(*) FROM payment_refund WHERE merchant_id=?", Long.class, f.merchantId()));
    }

    /**
     * Cross-channel split (constructed share link): recognised share prepay
     * 80 plus a normal success of 20 sums to payable but is not a legal
     * funding shape on either chain, so it stays in manual review. The
     * legal share split is INITIAL + PRICE_DIFF on the share chain alone
     * (see sharePrepayPlusPriceDiffIsNotDuplicate).
     */
    @Test
    void sharePrepayPlusNormalPartialHeld() {
        Fixture f = fixture();
        var order = createOrder(f, "f12-order-00000010");
        long linkId = f.jdbc().queryForObject(
                "SELECT id FROM share_link WHERE merchant_id=? AND share_code=?",
                Long.class, f.merchantId(), f.shareCode());
        f.jdbc().update("""
                INSERT INTO share_order(merchant_id,share_link_id,customer_id,product_id,sku_id,quantity,
                    amount_input,amount_approved,address_snapshot,status,idempotency_key,
                    sales_order_id,paid_amount)
                VALUES(?,?,?,?,?,1,80.00,100.00,'{}','PAID','f12-cross-1',?,80.00)""",
                f.merchantId(), linkId, f.customerId(), f.productId(), f.skuId(), order.orderId());
        long shareOrderId = f.jdbc().queryForObject(
                "SELECT id FROM share_order WHERE merchant_id=? AND sales_order_id=?",
                Long.class, f.merchantId(), order.orderId());
        f.jdbc().update("""
                INSERT INTO share_payment_transaction(merchant_id,share_order_id,customer_id,purpose,
                    attempt_no,out_trade_no,transaction_id,amount,status,success_time)
                VALUES(?,?,?,'INITIAL',1,'F12SHARE0000000000000000000001',
                    '4200000000000000000000000000000301',80.00,'SUCCESS',NOW(3))""",
                f.merchantId(), shareOrderId, f.customerId());
        insertAttempt(f, order.orderId(), 1, "F120000000000000000000000000101", "20.00");
        Transaction twenty = paidTxn("F120000000000000000000000000101",
                "4200000000000000000000000000000302", 2000);
        f.payments().handleVerifiedNotification(twenty);
        assertEquals("PAYMENT_REVIEW", orderStatus(f, order.orderId()));
        assertEquals(new BigDecimal("100.00"), paidAmount(f, order.orderId()));
        assertTrue(reviewReason(f, order.orderId()).contains("混合"), reviewReason(f, order.orderId()));
        f.payments().handleVerifiedNotification(twenty);
        assertEquals(0, f.payments().resolvePaymentReviews());
        assertEquals("PAYMENT_REVIEW", orderStatus(f, order.orderId()));
        assertArrayEquals(new long[]{10L, 2L}, stock(f, f.warehouseId(), f.skuId()));
        assertEquals(0L, taskCount(f, order.orderId()));
        assertEquals(0L, poolTotal(f));
    }

    /**
     * A single full success with another normal attempt still unresolved
     * (constructed PREPAY row, which may yet succeed as a duplicate) is
     * held; once that attempt is closed, replay repair proceeds normally.
     */
    @Test
    void unresolvedOtherAttemptHeldUntilClosed() {
        Fixture f = fixture();
        var order = createOrder(f, "f12-order-00000011");
        insertAttempt(f, order.orderId(), 1, "F120000000000000000000000000111", "100.00");
        f.jdbc().update("UPDATE sales_order_item_reservation SET quantity=1 WHERE order_id=?", order.orderId());
        Transaction txn = paidTxn("F120000000000000000000000000111",
                "4200000000000000000000000000000311", 10000);
        f.payments().handleVerifiedNotification(txn);
        assertEquals("PAYMENT_REVIEW", orderStatus(f, order.orderId()));
        insertAttempt(f, order.orderId(), 2, "F120000000000000000000000000112", "100.00");
        f.jdbc().update("UPDATE sales_order_item_reservation SET quantity=2 WHERE order_id=?", order.orderId());
        f.payments().handleVerifiedNotification(txn);
        assertEquals(0, f.payments().resolvePaymentReviews());
        assertEquals("PAYMENT_REVIEW", orderStatus(f, order.orderId()));
        assertTrue(reviewReason(f, order.orderId()).contains("未核实"), reviewReason(f, order.orderId()));
        assertArrayEquals(new long[]{10L, 2L}, stock(f, f.warehouseId(), f.skuId()));
        assertEquals(0L, poolTotal(f));

        f.jdbc().update("UPDATE payment_transaction SET status='CLOSED' WHERE out_trade_no='F120000000000000000000000000112'");
        f.payments().handleVerifiedNotification(txn);
        assertEquals("PAID", orderStatus(f, order.orderId()));
        assertNull(reviewReason(f, order.orderId()));
        assertArrayEquals(new long[]{8L, 0L}, stock(f, f.warehouseId(), f.skuId()));
        assertEquals(1L, poolTotal(f));
    }

    /**
     * Corrupted PAID state funded by split normal successes (constructed
     * 60 + 40, reason cleared): replay re-blocks it for manual handling
     * instead of generating tasks or leaving it exportable.
     *
     * The pre-replay fixture is confirmed from order/payment state only
     * (PAID, reason NULL, two distinct successes of 60 and 40 summing to
     * the 100 payable), deliberately not from the export pool: whether a
     * PAID split order is already excluded from the pool before replay is
     * the export-eligibility contract (#95, asserted there for an ordinary
     * 60 + 40 order: pool 0 and export by id / re-export empty), not this
     * guard's. Without #95 the same fixture sits in the pool until replay;
     * with #95 it never enters. Either way replay must re-block it, after
     * which PAYMENT_REVIEW keeps it out of the pool in both trees.
     */
    @Test
    void corruptedPaidSplitOrderReblocked() {
        Fixture f = fixture();
        var order = createOrder(f, "f12-order-00000012");
        insertAttempt(f, order.orderId(), 1, "F120000000000000000000000000121", "60.00");
        Transaction sixty = paidTxn("F120000000000000000000000000121",
                "4200000000000000000000000000000321", 6000);
        f.payments().handleVerifiedNotification(sixty);
        insertAttempt(f, order.orderId(), 2, "F120000000000000000000000000122", "40.00");
        f.payments().handleVerifiedNotification(paidTxn("F120000000000000000000000000122",
                "4200000000000000000000000000000322", 4000));
        assertEquals("PAYMENT_REVIEW", orderStatus(f, order.orderId()));
        f.jdbc().update("""
                UPDATE sales_order SET order_status='PAID', payment_review_reason=NULL
                WHERE id=?""", order.orderId());
        // Confirm the constructed corrupted fixture itself, independent of
        // export-pool eligibility (see javadoc): PAID with no review
        // reason, funded by two distinct split successes summing exactly
        // to the payable, nothing deducted and no tasks yet.
        assertEquals("PAID", orderStatus(f, order.orderId()));
        assertEquals("PAID", f.jdbc().queryForObject(
                "SELECT payment_status FROM sales_order WHERE id=?",
                String.class, order.orderId()));
        assertNull(reviewReason(f, order.orderId()));
        assertEquals(new BigDecimal("100.00"), f.jdbc().queryForObject(
                "SELECT payable_amount FROM sales_order WHERE id=?",
                BigDecimal.class, order.orderId()));
        assertEquals(new BigDecimal("100.00"), paidAmount(f, order.orderId()));
        assertEquals(List.of(new BigDecimal("40.00"), new BigDecimal("60.00")),
                f.jdbc().queryForList("""
                        SELECT amount FROM payment_transaction
                        WHERE order_id=? AND status='SUCCESS' ORDER BY amount""",
                        BigDecimal.class, order.orderId()));
        assertEquals(2L, f.jdbc().queryForObject("""
                SELECT COUNT(DISTINCT transaction_id) FROM payment_transaction
                WHERE order_id=? AND status='SUCCESS'""", Long.class, order.orderId()));
        assertArrayEquals(new long[]{10L, 2L}, stock(f, f.warehouseId(), f.skuId()));
        assertEquals(0L, taskCount(f, order.orderId()));

        f.payments().handleVerifiedNotification(sixty);
        assertEquals("PAYMENT_REVIEW", orderStatus(f, order.orderId()));
        assertTrue(reviewReason(f, order.orderId()).contains("分笔"), reviewReason(f, order.orderId()));
        assertEquals(new BigDecimal("100.00"), paidAmount(f, order.orderId()));
        assertArrayEquals(new long[]{10L, 2L}, stock(f, f.warehouseId(), f.skuId()));
        assertEquals(0L, taskCount(f, order.orderId()));
        assertEquals(0L, poolTotal(f),
                "re-blocked split order must not be exportable after replay");
        // A further replay stays held: no clearing, deduction or tasks.
        f.payments().handleVerifiedNotification(sixty);
        assertEquals("PAYMENT_REVIEW", orderStatus(f, order.orderId()));
        assertTrue(reviewReason(f, order.orderId()).contains("分笔"), reviewReason(f, order.orderId()));
        assertArrayEquals(new long[]{10L, 2L}, stock(f, f.warehouseId(), f.skuId()));
        assertEquals(0L, taskCount(f, order.orderId()));
        assertEquals(0L, poolTotal(f));
    }

    /** paid_amount ledger mismatch (constructed tamper) is never auto-cleared. */
    @Test
    void paidAmountLedgerMismatchHeld() {
        Fixture f = fixture();
        var order = createOrder(f, "f12-order-00000008");
        insertAttempt(f, order.orderId(), 1, "F120000000000000000000000000081", "100.00");
        f.jdbc().update("UPDATE sales_order_item_reservation SET quantity=1 WHERE order_id=?", order.orderId());
        Transaction txn = paidTxn("F120000000000000000000000000081",
                "4200000000000000000000000000000281", 10000);
        f.payments().handleVerifiedNotification(txn);
        assertEquals("PAYMENT_REVIEW", orderStatus(f, order.orderId()));
        f.jdbc().update("UPDATE sales_order SET paid_amount=50.00 WHERE id=?", order.orderId());
        f.jdbc().update("UPDATE sales_order_item_reservation SET quantity=2 WHERE order_id=?", order.orderId());
        f.payments().handleVerifiedNotification(txn);
        assertEquals("PAYMENT_REVIEW", orderStatus(f, order.orderId()));
        assertEquals(new BigDecimal("50.00"), paidAmount(f, order.orderId()));
        assertNotNull(reviewReason(f, order.orderId()));
        assertArrayEquals(new long[]{10L, 2L}, stock(f, f.warehouseId(), f.skuId()));
        assertEquals(0L, poolTotal(f));
    }

    /**
     * Corrupted PAID state left by the old bug (constructed): replay must
     * re-block it and the task-repair sweep must not generate new tasks.
     */
    @Test
    void corruptedPaidMultiOrderReblockedAndNoNewTasks() throws Exception {
        Fixture f = fixture();
        var field = ConsumerOrderService.class.getDeclaredField("multiWarehouseCheckoutEnabled");
        field.setAccessible(true);
        field.setBoolean(f.orders(), true);
        f.jdbc().update("DELETE FROM consumer_cart_item WHERE merchant_id=? AND cart_id=?",
                f.merchantId(), f.cartId());
        f.jdbc().update("INSERT INTO consumer_cart_item(merchant_id,cart_id,sku_id,quantity,is_selected) VALUES(?,?,?,?,1)",
                f.merchantId(), f.cartId(), f.skuId(), 1);
        f.jdbc().update("INSERT INTO consumer_cart_item(merchant_id,cart_id,sku_id,quantity,is_selected) VALUES(?,?,?,?,1)",
                f.merchantId(), f.cartId(), f.sku2Id(), 1);
        var order = f.tx().execute(s -> f.orders().createOrder(
                f.principal(), f.addressId(), "f12-order-00000009", ""));
        assertEquals("MULTI", f.jdbc().queryForObject(
                "SELECT fulfillment_mode FROM sales_order WHERE id=?", String.class, order.orderId()));
        insertAttempt(f, order.orderId(), 1, "F120000000000000000000000000091", "100.00");
        Transaction first = paidTxn("F120000000000000000000000000091",
                "4200000000000000000000000000000291", 10000);
        f.payments().handleVerifiedNotification(first);
        assertEquals("PAID", orderStatus(f, order.orderId()));
        assertEquals(2L, taskCount(f, order.orderId()));
        insertAttempt(f, order.orderId(), 2, "F120000000000000000000000000092", "100.00");
        f.payments().handleVerifiedNotification(paidTxn("F120000000000000000000000000092",
                "4200000000000000000000000000000292", 10000));
        assertEquals("PAYMENT_REVIEW", orderStatus(f, order.orderId()));

        // Construct the old-bug end state: PAID, reason cleared, tasks gone.
        f.jdbc().update("""
                DELETE e FROM order_fulfillment_event e
                JOIN order_fulfillment t ON t.merchant_id=e.merchant_id AND t.id=e.fulfillment_id
                WHERE e.merchant_id=? AND t.order_id=?""", f.merchantId(), order.orderId());
        f.jdbc().update("""
                DELETE i FROM order_fulfillment_item i
                JOIN order_fulfillment t ON t.merchant_id=i.merchant_id AND t.id=i.fulfillment_id
                WHERE i.merchant_id=? AND t.order_id=?""", f.merchantId(), order.orderId());
        f.jdbc().update("DELETE FROM order_fulfillment WHERE merchant_id=? AND order_id=?",
                f.merchantId(), order.orderId());
        f.jdbc().update("""
                UPDATE sales_order SET order_status='PAID', payment_review_reason=NULL
                WHERE id=?""", order.orderId());
        assertEquals(0, f.payments().repairMissingFulfillmentTasks(),
                "sweep must not generate tasks for a duplicate-paid order");
        assertEquals(0L, taskCount(f, order.orderId()));
        f.payments().handleVerifiedNotification(first);
        assertEquals("PAYMENT_REVIEW", orderStatus(f, order.orderId()));
        assertEquals(new BigDecimal("200.00"), paidAmount(f, order.orderId()));
        assertTrue(reviewReason(f, order.orderId()).contains("重复收款"), reviewReason(f, order.orderId()));
        assertEquals(0L, taskCount(f, order.orderId()));
        assertArrayEquals(new long[]{9L, 0L}, stock(f, f.warehouseId(), f.skuId()));
        assertArrayEquals(new long[]{9L, 0L}, stock(f, f.warehouse2Id(), f.sku2Id()));
    }
}
