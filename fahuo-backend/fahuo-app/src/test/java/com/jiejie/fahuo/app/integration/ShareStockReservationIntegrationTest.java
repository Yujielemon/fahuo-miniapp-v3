package com.jiejie.fahuo.app.integration;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jiejie.fahuo.app.service.ConsumerAddressService;
import com.jiejie.fahuo.app.service.ConsumerOrderService;
import com.jiejie.fahuo.app.service.ShareOrderService;
import com.jiejie.fahuo.app.service.SharePaymentService;
import com.jiejie.fahuo.app.service.WechatSubscribeMessageService;
import com.jiejie.fahuo.app.wechat.WechatPayGateway;
import com.jiejie.fahuo.app.wechat.WechatRefundGateway;
import com.jiejie.fahuo.auth.model.ConsumerPrincipal;
import com.jiejie.fahuo.common.exception.BusinessException;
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
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * V54 share-order stock reservation: submission holds real stock in the
 * same inventory.reserved_qty pool as normal orders, payment/review keep
 * the hold, conversion deducts exactly once, and cancel/reject/expiry
 * release it exactly once. Docker is mandatory, same as the other
 * share-order integration tests.
 */
@Testcontainers
class ShareStockReservationIntegrationTest {
    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.4")
            .withDatabaseName("fahuo_test").withUsername("test").withPassword("test")
            .withEnv("MYSQL_ROOT_HOST", "%");

    private record Fixture(JdbcTemplate jdbc, long merchantId, long actorId, long productId,
                           long skuId, long warehouseId, ShareOrderService share,
                           SharePaymentService sharePayments, String shareCode) {}

    private Fixture fixture(long stock) {
        return fixture(stock, false);
    }

    private Fixture fixture(long stock, boolean wechatEnabled) {
        JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(
                MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword()));
        Flyway.configure().dataSource(jdbc.getDataSource())
                .locations("classpath:db/migration").cleanDisabled(false).load().clean();
        Flyway.configure().dataSource(jdbc.getDataSource())
                .locations("classpath:db/migration").load().migrate();

        jdbc.update("INSERT INTO sys_merchant(merchant_code,merchant_name) VALUES('share-stock','预占测试商家')");
        long merchantId = jdbc.queryForObject(
                "SELECT id FROM sys_merchant WHERE merchant_code='share-stock'", Long.class);
        jdbc.update("""
                INSERT INTO sys_staff
                (merchant_id,username,password_hash,display_name,status,failed_login_count,password_changed_at)
                VALUES(?,'actor','test-only-hash','actor',1,0,NOW(3))
                """, merchantId);
        long actorId = jdbc.queryForObject(
                "SELECT id FROM sys_staff WHERE merchant_id=? AND username='actor'",
                Long.class, merchantId);
        jdbc.update("""
                INSERT INTO product(merchant_id,style_code,product_name,cover_image_url,status,deleted,base_price,visibility)
                VALUES(?, 'STOCK-STYLE', '预占测试商品', 'https://img.example/cover.png', 1, 0, 0.00, 'SHARE_ONLY')
                """, merchantId);
        long productId = jdbc.queryForObject(
                "SELECT id FROM product WHERE merchant_id=? AND style_code='STOCK-STYLE'",
                Long.class, merchantId);
        jdbc.update("""
                INSERT INTO product_sku(merchant_id,product_id,sku_code,color_name,size_name,status)
                VALUES(?, ?, 'STOCK-SKU', '黑色', 'M', 1)
                """, merchantId, productId);
        long skuId = jdbc.queryForObject(
                "SELECT id FROM product_sku WHERE merchant_id=? AND sku_code='STOCK-SKU'",
                Long.class, merchantId);
        jdbc.update("""
                INSERT INTO warehouse(merchant_id,warehouse_code,warehouse_name,status,is_default,sort_order)
                VALUES(?, 'STOCK-WH', '预占测试仓', 1, 1, 0)
                """, merchantId);
        long warehouseId = jdbc.queryForObject(
                "SELECT id FROM warehouse WHERE merchant_id=? AND warehouse_code='STOCK-WH'",
                Long.class, merchantId);
        jdbc.update("INSERT INTO inventory(merchant_id,warehouse_id,sku_id,on_hand_qty,reserved_qty) VALUES(?,?,?,?,0)",
                merchantId, warehouseId, skuId, stock);
        jdbc.update("INSERT INTO merchant_shipping_config(merchant_id,flat_shipping_fee,status) VALUES(?,0.00,1)",
                merchantId);

        var manager = new DataSourceTransactionManager(jdbc.getDataSource());
        ConsumerOrderService orders = new ConsumerOrderService(jdbc,
                new ConsumerPriceQuoteService(jdbc, new SchemeEPricingService(jdbc), "share-stock"),
                new ConsumerAddressService(jdbc, "share-stock"), "share-stock");
        ShareOrderService share = new ShareOrderService(jdbc, manager, orders,
                new OperationLogService(jdbc),
                new WechatSubscribeMessageService(jdbc, "", "", java.util.Map.of()));
        SharePaymentService sharePayments = new SharePaymentService(jdbc,
                new WechatPayGateway() {
                    @Override public boolean isEnabled() { return wechatEnabled; }
                    @Override public boolean newPaymentsEnabled() { return wechatEnabled; }
                    @Override public String appId() { return "wx-share-test"; }
                    @Override public String merchantId() { return "1900000001"; }
                    @Override public PaymentInvocation createPrepay(String n, int v, String o, String d, String t) {
                        throw new UnsupportedOperationException();
                    }
                    @Override public Transaction query(String n) { throw new UnsupportedOperationException(); }
                    @Override public void close(String n) { throw new UnsupportedOperationException(); }
                    @Override public Transaction parseNotification(String a, String b, String c, String d, String e, String body) {
                        throw new UnsupportedOperationException();
                    }
                },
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
                share, new WechatSubscribeMessageService(jdbc, "", "", java.util.Map.of()),
                new ObjectMapper(), manager, "share-stock", true);
        var link = share.createLink(merchantId, actorId,
                new ShareOrderService.LinkCommand(productId, null, null, null, null, false));
        return new Fixture(jdbc, merchantId, actorId, productId, skuId, warehouseId,
                share, sharePayments, link.shareCode());
    }

    private ConsumerPrincipal customer(Fixture f, int n) {
        f.jdbc().update("""
                INSERT INTO customer(merchant_id,customer_no,wx_openid,display_name,status)
                VALUES(?, ?, ?, ?, 1)
                """, f.merchantId(), "KH91" + String.format("%04d", n),
                "stock-openid-" + n, "预占客户" + n);
        long id = f.jdbc().queryForObject(
                "SELECT id FROM customer WHERE merchant_id=? AND wx_openid=?",
                Long.class, f.merchantId(), "stock-openid-" + n);
        return new ConsumerPrincipal(id, f.merchantId(), "预占客户" + n);
    }

    private ShareOrderService.SubmitResult submit(Fixture f, ConsumerPrincipal p, String key) {
        return f.share().submit(p, new ShareOrderService.SubmitCommand(
                f.shareCode(), new BigDecimal("12.00"), f.skuId(), null, key, null, "MANUAL",
                "张三", "13800138000", "浙江省", "杭州市", "西湖区", "测试路1号", null));
    }

    private long onHand(Fixture f) {
        return f.jdbc().queryForObject("SELECT on_hand_qty FROM inventory WHERE sku_id=?",
                Long.class, f.skuId());
    }

    private long reserved(Fixture f) {
        return f.jdbc().queryForObject("SELECT reserved_qty FROM inventory WHERE sku_id=?",
                Long.class, f.skuId());
    }

    private String reservationStatus(Fixture f, long shareOrderId) {
        return f.jdbc().queryForObject(
                "SELECT status FROM share_order_reservation WHERE share_order_id=?",
                String.class, shareOrderId);
    }

    private String shareStatus(Fixture f, long shareOrderId) {
        return f.jdbc().queryForObject("SELECT status FROM share_order WHERE id=?",
                String.class, shareOrderId);
    }

    @Test
    void concurrentSubmissionsForLastUnitOnlyOneReserves() throws Exception {
        Fixture f = fixture(1);
        int contenders = 10;
        List<ConsumerPrincipal> customers = new ArrayList<>();
        for (int i = 1; i <= contenders; i++) customers.add(customer(f, i));
        var pool = Executors.newFixedThreadPool(contenders);
        var ready = new CountDownLatch(contenders);
        var go = new CountDownLatch(1);
        List<Future<String>> futures = new ArrayList<>();
        for (int i = 0; i < contenders; i++) {
            ConsumerPrincipal p = customers.get(i);
            String key = "race-key-" + i;
            Callable<String> task = () -> {
                ready.countDown();
                go.await(10, TimeUnit.SECONDS);
                try {
                    submit(f, p, key);
                    return "OK";
                } catch (BusinessException e) {
                    return e.getCode();
                }
            };
            futures.add(pool.submit(task));
        }
        assertTrue(ready.await(10, TimeUnit.SECONDS));
        go.countDown();
        List<String> results = new ArrayList<>();
        for (Future<String> future : futures) results.add(future.get(30, TimeUnit.SECONDS));
        pool.shutdownNow();

        assertEquals(1, results.stream().filter("OK"::equals).count(), results.toString());
        assertEquals(contenders - 1,
                results.stream().filter("ORDER_STOCK_NOT_ENOUGH"::equals).count(),
                results.toString());
        assertEquals(1L, onHand(f));
        assertEquals(1L, reserved(f));
        assertEquals(1, f.jdbc().queryForObject(
                "SELECT COUNT(*) FROM share_order", Integer.class));
        assertEquals(1, f.jdbc().queryForObject(
                "SELECT COUNT(*) FROM share_order_reservation WHERE status='RESERVED'",
                Integer.class));
        assertEquals(1, f.jdbc().queryForObject("""
                SELECT COUNT(*) FROM inventory_txn
                WHERE reference_type='SHARE_ORDER' AND txn_type='RESERVE'
                """, Integer.class));
    }

    @Test
    void multipleUnitsReserveReplayAndConvertAtTheAgreedTotal() {
        Fixture f = fixture(4);
        ConsumerPrincipal p = customer(f, 1);
        java.util.function.IntFunction<ShareOrderService.SubmitCommand> request = qty ->
                new ShareOrderService.SubmitCommand(f.shareCode(), new BigDecimal("12.00"),
                        f.skuId(), null, "multi-key-01", null, "MANUAL", "张三", "13800138000",
                        "浙江省", "杭州市", "西湖区", "测试路1号", null, qty);
        for (int bad : new int[]{0, 1000, 5})
            assertThrows(BusinessException.class, () -> f.share().submit(p, request.apply(bad)));
        assertEquals(0L, reserved(f));
        var order = f.share().submit(p, request.apply(3)).order();
        assertEquals(3, order.quantity());
        assertTrue(f.share().submit(p, request.apply(3)).duplicate());
        assertEquals("SHARE_ORDER_REQUEST_CONFLICT", assertThrows(BusinessException.class,
                () -> f.share().submit(p, request.apply(2))).getCode());
        assertEquals(3L, reserved(f));
        f.sharePayments().mockPaySuccess(p, order.id());
        assertThrows(BusinessException.class, () -> f.share().review(f.merchantId(), f.actorId(),
                order.id(), new ShareOrderService.ReviewCommand("APPROVE", f.skuId(),
                new BigDecimal("11.99"), BigDecimal.ZERO, null)));
        var reviewed = f.share().review(f.merchantId(), f.actorId(), order.id(),
                new ShareOrderService.ReviewCommand("APPROVE", f.skuId(),
                        new BigDecimal("12.00"), BigDecimal.ZERO, null));
        assertEquals(1L, onHand(f));
        assertEquals(0L, reserved(f));
        assertEquals(1L, f.jdbc().queryForObject(
                "SELECT COUNT(*) FROM sales_order_item WHERE order_id=? AND quantity=3 AND unit_price=4 AND line_amount=12",
                Long.class, reviewed.salesOrderId()).longValue());
    }

    @Test
    void savedAddressMustMatchWhatWasConfirmedAndReplayUsesOrderSnapshot() {
        Fixture f = fixture(4);
        ConsumerPrincipal p = customer(f, 1);
        long first = submit(f, p, "address-seed").order().id();
        Long addressId = f.jdbc().queryForObject("SELECT address_id FROM share_order WHERE id=?", Long.class, first);
        java.util.function.Function<String, ShareOrderService.SubmitCommand> request = key ->
                new ShareOrderService.SubmitCommand(f.shareCode(), new BigDecimal("12.00"),
                        f.skuId(), null, key, addressId, null, "张三", "13800138000",
                        "浙江省", "杭州市", "西湖区", "测试路1号", null, 1);
        f.share().submit(p, request.apply("address-first"));
        f.jdbc().update("UPDATE customer_address SET detail_address='新地址' WHERE id=?", addressId);
        assertTrue(f.share().submit(p, request.apply("address-first")).duplicate());
        assertEquals("SHARE_ADDRESS_CHANGED", assertThrows(BusinessException.class,
                () -> f.share().submit(p, request.apply("address-second"))).getCode());
        assertEquals(2L, reserved(f));
    }

    @Test
    void submitPayReviewConvertDeductsExactlyOnce() {
        Fixture f = fixture(2);
        ConsumerPrincipal p = customer(f, 1);
        long id = submit(f, p, "convert-key-1").order().id();
        assertEquals(2L, onHand(f));
        assertEquals(1L, reserved(f));
        assertEquals("RESERVED", reservationStatus(f, id));

        // Idempotent replay does not reserve a second unit.
        assertTrue(submit(f, p, "convert-key-1").duplicate());
        assertEquals(1L, reserved(f));

        f.sharePayments().mockPaySuccess(p, id);
        assertEquals("PENDING_REVIEW", shareStatus(f, id));
        assertEquals(1L, reserved(f));

        var reviewed = f.share().review(f.merchantId(), f.actorId(), id,
                new ShareOrderService.ReviewCommand("APPROVE", f.skuId(),
                        new BigDecimal("12.00"), BigDecimal.ZERO, null));
        assertEquals("PAID", reviewed.status());
        assertEquals(1L, onHand(f));
        assertEquals(0L, reserved(f));
        assertEquals("DEDUCTED", reservationStatus(f, id));
        assertEquals(reviewed.salesOrderId(), f.jdbc().queryForObject(
                "SELECT sales_order_id FROM share_order_reservation WHERE share_order_id=?",
                Long.class, id));
        assertEquals("DEDUCTED", f.jdbc().queryForObject(
                "SELECT status FROM sales_order_item_reservation WHERE order_id=?",
                String.class, reviewed.salesOrderId()));
        // Ledger: RESERVE +1 reserved, DEDUCT -1 on hand and -1 reserved.
        assertEquals(1L, f.jdbc().queryForObject("""
                SELECT reserved_delta FROM inventory_txn
                WHERE reference_type='SHARE_ORDER' AND reference_id=? AND txn_type='RESERVE'
                """, Long.class, id));
        assertEquals(-1L, f.jdbc().queryForObject("""
                SELECT on_hand_delta FROM inventory_txn
                WHERE reference_type='SALES_ORDER' AND reference_id=? AND txn_type='DEDUCT'
                """, Long.class, reviewed.salesOrderId()));
        assertEquals(-1L, f.jdbc().queryForObject("""
                SELECT reserved_delta FROM inventory_txn
                WHERE reference_type='SALES_ORDER' AND reference_id=? AND txn_type='DEDUCT'
                """, Long.class, reviewed.salesOrderId()));

        // Replays cannot deduct again.
        assertThrows(BusinessException.class, () -> f.share().review(
                f.merchantId(), f.actorId(), id,
                new ShareOrderService.ReviewCommand("APPROVE", f.skuId(),
                        new BigDecimal("12.00"), BigDecimal.ZERO, null)));
        f.share().convertAfterPriceDiff(f.merchantId(), id);
        assertEquals(1L, onHand(f));
        assertEquals(0L, reserved(f));
    }

    @Test
    void cancelReleasesHoldForNextCustomer() {
        Fixture f = fixture(1);
        ConsumerPrincipal first = customer(f, 1);
        ConsumerPrincipal second = customer(f, 2);
        long id = submit(f, first, "cancel-key-1").order().id();
        BusinessException e = assertThrows(BusinessException.class,
                () -> submit(f, second, "cancel-key-2"));
        assertEquals("ORDER_STOCK_NOT_ENOUGH", e.getCode());

        f.share().cancel(first, id);
        assertEquals("CANCELLED", shareStatus(f, id));
        assertEquals(0L, reserved(f));
        assertEquals("RELEASED", reservationStatus(f, id));
        assertThrows(BusinessException.class, () -> f.share().cancel(first, id));
        assertEquals(0L, reserved(f));

        long next = submit(f, second, "cancel-key-3").order().id();
        assertEquals(1L, reserved(f));
        assertEquals("RESERVED", reservationStatus(f, next));
    }

    @Test
    void rejectReleasesHoldAndRefunds() {
        Fixture f = fixture(1);
        ConsumerPrincipal p = customer(f, 1);
        long id = submit(f, p, "reject-key-1").order().id();
        f.sharePayments().mockPaySuccess(p, id);
        assertEquals(1L, reserved(f));
        f.share().review(f.merchantId(), f.actorId(), id,
                new ShareOrderService.ReviewCommand("REJECT", null, null, null, "金额不符"));
        assertEquals("REJECTED", shareStatus(f, id));
        assertEquals(0L, reserved(f));
        assertEquals(1L, onHand(f));
        assertEquals("RELEASED", reservationStatus(f, id));
        assertEquals(1, f.sharePayments().executePendingRefunds());
        assertEquals("SUCCESS", f.jdbc().queryForObject(
                "SELECT status FROM share_payment_refund WHERE share_order_id=?",
                String.class, id));
    }

    @Test
    void unpaidExpiryReleasesHoldOnce() {
        Fixture f = fixture(1);
        ConsumerPrincipal p = customer(f, 1);
        long id = submit(f, p, "expiry-key-1").order().id();
        assertEquals(1L, reserved(f));
        f.jdbc().update("""
                UPDATE share_order SET payment_deadline_at=DATE_SUB(NOW(3),INTERVAL 1 MINUTE)
                WHERE id=?
                """, id);
        assertEquals(1, f.sharePayments().expireOverdueSharePayments());
        assertEquals("EXPIRED", shareStatus(f, id));
        assertEquals(0L, reserved(f));
        assertEquals("RELEASED", reservationStatus(f, id));
        assertEquals(0, f.sharePayments().expireOverdueSharePayments());
        assertEquals(0L, reserved(f));
        assertEquals(1, f.jdbc().queryForObject("""
                SELECT COUNT(*) FROM inventory_txn
                WHERE reference_type='SHARE_ORDER' AND reference_id=? AND txn_type='RELEASE'
                """, Integer.class, id));
    }

    @Test
    void priceRaiseHoldsThroughDiffExpiryAndRejectPriceReleases() {
        Fixture f = fixture(1);
        ConsumerPrincipal p = customer(f, 1);
        long id = submit(f, p, "raise-key-1").order().id();
        f.sharePayments().mockPaySuccess(p, id);
        f.share().review(f.merchantId(), f.actorId(), id,
                new ShareOrderService.ReviewCommand("APPROVE", f.skuId(),
                        new BigDecimal("15.00"), BigDecimal.ZERO, "核价补差"));
        assertEquals("PRICE_CONFIRMING", shareStatus(f, id));
        assertEquals(1L, reserved(f));

        f.share().confirmPrice(p, id);
        assertEquals(1L, reserved(f));
        // Difference window lapses: back to awaiting confirmation, hold kept.
        f.jdbc().update("""
                UPDATE share_order SET payment_deadline_at=DATE_SUB(NOW(3),INTERVAL 1 MINUTE)
                WHERE id=?
                """, id);
        assertEquals(1, f.sharePayments().expireOverdueSharePayments());
        assertEquals("PRICE_CONFIRMING", shareStatus(f, id));
        assertEquals(1L, reserved(f));
        assertEquals("RESERVED", reservationStatus(f, id));

        // Rejecting the raised price releases and refunds what was paid.
        f.share().cancel(p, id);
        assertEquals("CANCELLED", shareStatus(f, id));
        assertEquals(0L, reserved(f));
        assertEquals("RELEASED", reservationStatus(f, id));
        assertEquals(new BigDecimal("12.00"), f.jdbc().queryForObject(
                "SELECT amount FROM share_payment_refund WHERE share_order_id=?",
                BigDecimal.class, id));
    }

    @Test
    void priceDiffPaymentConvertsHeldUnit() {
        Fixture f = fixture(1);
        ConsumerPrincipal p = customer(f, 1);
        long id = submit(f, p, "diff-key-1").order().id();
        f.sharePayments().mockPaySuccess(p, id);
        f.share().review(f.merchantId(), f.actorId(), id,
                new ShareOrderService.ReviewCommand("APPROVE", f.skuId(),
                        new BigDecimal("15.00"), BigDecimal.ZERO, "核价补差"));
        f.share().confirmPrice(p, id);
        var paid = f.sharePayments().mockPaySuccess(p, id);
        assertEquals("PAID", paid.status());
        assertEquals(0L, onHand(f));
        assertEquals(0L, reserved(f));
        assertEquals("DEDUCTED", reservationStatus(f, id));
    }

    @Test
    void historicalOrderWithoutReservationReservesAtPayment() {
        Fixture f = fixture(1);
        ConsumerPrincipal p = customer(f, 1);
        long id = submit(f, p, "legacy-key-1").order().id();
        // Simulate a pre-V54 in-flight order: no detail, nothing held.
        f.jdbc().update("DELETE FROM share_order_reservation WHERE share_order_id=?", id);
        f.jdbc().update("UPDATE inventory SET reserved_qty=0 WHERE sku_id=?", f.skuId());
        f.jdbc().update("DELETE FROM inventory_txn WHERE reference_type='SHARE_ORDER' AND reference_id=?", id);

        f.sharePayments().mockPaySuccess(p, id);
        assertEquals("PENDING_REVIEW", shareStatus(f, id));
        assertEquals(1L, reserved(f));
        assertEquals("RESERVED", reservationStatus(f, id));

        f.share().review(f.merchantId(), f.actorId(), id,
                new ShareOrderService.ReviewCommand("APPROVE", f.skuId(),
                        new BigDecimal("12.00"), BigDecimal.ZERO, null));
        assertEquals(0L, onHand(f));
        assertEquals(0L, reserved(f));
        assertEquals("DEDUCTED", reservationStatus(f, id));
    }

    @Test
    void reconcileReleasesOrphanedHoldOnTerminalOrder() {
        Fixture f = fixture(1);
        ConsumerPrincipal p = customer(f, 1);
        long id = submit(f, p, "orphan-key-1").order().id();
        // Simulate an interrupted/manual terminal transition.
        f.jdbc().update("UPDATE share_order SET status='EXPIRED' WHERE id=?", id);
        assertEquals(1L, reserved(f));
        assertEquals(1, f.share().reconcileShareReservations());
        assertEquals(0L, reserved(f));
        assertEquals("RELEASED", reservationStatus(f, id));
        assertEquals(0, f.share().reconcileShareReservations());
    }

    @Test
    void duplicateAndLateCallbacksDoNotMoveStockTwice() {
        Fixture f = fixture(1, true);
        ConsumerPrincipal p = customer(f, 1);
        long id = submit(f, p, "callback-key-1").order().id();
        f.jdbc().update("""
                INSERT INTO share_payment_transaction
                (merchant_id,share_order_id,customer_id,purpose,attempt_no,out_trade_no,amount,status)
                VALUES(?,?,?,'INITIAL',1,'SH-CALLBACK-1',12.00,'PREPAY')
                """, f.merchantId(), id, p.customerId());
        Transaction paid = notification(p, "SH-CALLBACK-1", "TXN-1");
        assertTrue(f.sharePayments().handleVerifiedNotification(paid));
        assertEquals("PENDING_REVIEW", shareStatus(f, id));
        assertEquals(1L, reserved(f));
        // Duplicate callback: no second settlement, no refund, stock held once.
        assertTrue(f.sharePayments().handleVerifiedNotification(paid));
        assertEquals(new BigDecimal("12.00"), f.jdbc().queryForObject(
                "SELECT paid_amount FROM share_order WHERE id=?", BigDecimal.class, id));
        assertEquals(0, f.jdbc().queryForObject(
                "SELECT COUNT(*) FROM share_payment_refund WHERE share_order_id=?",
                Integer.class, id));
        assertEquals(1L, reserved(f));

        // Late receipt on a cancelled order refunds without re-reserving.
        ConsumerPrincipal other = customer(f, 2);
        f.jdbc().update("UPDATE inventory SET on_hand_qty=2 WHERE sku_id=?", f.skuId());
        long cancelled = submit(f, other, "callback-key-2").order().id();
        assertEquals(2L, reserved(f));
        f.share().cancel(other, cancelled);
        assertEquals(1L, reserved(f));
        f.jdbc().update("""
                INSERT INTO share_payment_transaction
                (merchant_id,share_order_id,customer_id,purpose,attempt_no,out_trade_no,amount,status)
                VALUES(?,?,?,'INITIAL',1,'SH-CALLBACK-2',12.00,'PREPAY')
                """, f.merchantId(), cancelled, other.customerId());
        assertTrue(f.sharePayments().handleVerifiedNotification(
                notification(other, "SH-CALLBACK-2", "TXN-2")));
        assertEquals("CANCELLED", shareStatus(f, cancelled));
        assertEquals(1L, reserved(f));
        assertEquals("RELEASED", reservationStatus(f, cancelled));
        assertEquals(1, f.jdbc().queryForObject(
                "SELECT COUNT(*) FROM share_payment_refund WHERE share_order_id=?",
                Integer.class, cancelled));
    }

    private Transaction notification(ConsumerPrincipal p, String outTradeNo, String txnId) {
        Transaction t = new Transaction();
        t.setAppid("wx-share-test");
        t.setMchid("1900000001");
        t.setOutTradeNo(outTradeNo);
        t.setTransactionId(txnId);
        t.setTradeType(Transaction.TradeTypeEnum.JSAPI);
        t.setTradeState(Transaction.TradeStateEnum.SUCCESS);
        t.setSuccessTime("2026-12-29T16:00:00+08:00");
        TransactionAmount amount = new TransactionAmount();
        amount.setTotal(1200);
        amount.setCurrency("CNY");
        t.setAmount(amount);
        TransactionPayer payer = new TransactionPayer();
        payer.setOpenid(openidOf(p));
        t.setPayer(payer);
        return t;
    }

    private String openidOf(ConsumerPrincipal p) {
        // The fixture customers are inserted in order; recover via display name.
        return "stock-openid-" + p.displayName().substring("预占客户".length());
    }
}
