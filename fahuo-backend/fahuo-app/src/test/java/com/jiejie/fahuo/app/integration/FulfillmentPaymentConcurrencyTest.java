package com.jiejie.fahuo.app.integration;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jiejie.fahuo.app.service.ConsumerAddressService;
import com.jiejie.fahuo.app.service.ConsumerOrderService;
import com.jiejie.fahuo.app.service.ConsumerPaymentService;
import com.jiejie.fahuo.product.ConsumerPriceQuoteService;
import com.jiejie.fahuo.product.SchemeEPricingService;
import com.jiejie.fahuo.app.wechat.WechatPayGateway;
import com.jiejie.fahuo.auth.model.ConsumerPrincipal;
import com.wechat.pay.java.service.payments.model.Transaction;
import com.wechat.pay.java.service.payments.model.TransactionAmount;
import com.wechat.pay.java.service.payments.model.TransactionPayer;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

@Testcontainers(disabledWithoutDocker = true)
class FulfillmentPaymentConcurrencyTest {
    private static final String TEST_MERCHANT_CODE = "concurrency-test";
    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.4")
            .withDatabaseName("fahuo_payment_concurrency")
            .withUsername("test")
            .withPassword("test");

    @Test
    void twoConcurrentVerifiedPaymentCallbacksDeductAndCreateMultiWarehouseTasksExactlyOnce()
            throws Exception {
        JdbcTemplate jdbc = freshDatabase();
        long merchantId = insertMerchant(jdbc);
        long customerId = insertCustomer(jdbc, merchantId);
        long skuId = insertSellableSku(jdbc, merchantId);
        long cartId = insertCart(jdbc, merchantId, customerId, skuId);
        long warehouseA = insertWarehouseAndStock(jdbc, merchantId, "CONC-WH-A", skuId);
        long warehouseB = insertWarehouseAndStock(jdbc, merchantId, "CONC-WH-B", skuId);
        insertShippingConfig(jdbc, merchantId);

        ConsumerPrincipal principal = new ConsumerPrincipal(customerId, merchantId, "并发支付测试客户");
        TransactionTemplate tx = new TransactionTemplate(
                new DataSourceTransactionManager(jdbc.getDataSource()));
        ConsumerAddressService addresses = new ConsumerAddressService(jdbc, TEST_MERCHANT_CODE);
        var address = tx.execute(status -> addresses.create(principal,
                new ConsumerAddressService.AddressCommand(
                        "测试收件人", "13800138000", "浙江省", "杭州市", "西湖区",
                        "并发测试路 1 号", null, true)));
        ConsumerPriceQuoteService quotes = new ConsumerPriceQuoteService(
                jdbc, new SchemeEPricingService(jdbc), "concurrency-test");
        ConsumerOrderService orders = new ConsumerOrderService(jdbc, quotes, addresses, TEST_MERCHANT_CODE);
        // Cross-warehouse checkout is deliberately enabled only in this test fixture.
        ReflectionTestUtils.setField(orders, "multiWarehouseCheckoutEnabled", true);
        var order = tx.execute(status ->
                orders.createOrder(principal, address.id(), "multi-pay-concurrency-001", ""));

        assertEquals("MULTI", jdbc.queryForObject(
                "SELECT fulfillment_mode FROM sales_order WHERE merchant_id=? AND id=?",
                String.class, merchantId, order.orderId()));
        assertEquals(2, jdbc.queryForObject("""
                SELECT COUNT(DISTINCT warehouse_id) FROM sales_order_item_reservation
                WHERE merchant_id=? AND order_id=?
                """, Integer.class, merchantId, order.orderId()));
        assertEquals(1L, warehouseA > 0 && warehouseB > 0 ? 1L : 0L);

        String outTradeNo = "62345678901234567890123456789012";
        jdbc.update("""
                INSERT INTO payment_transaction
                    (merchant_id,order_id,customer_id,payment_channel,attempt_no,
                     out_trade_no,amount,currency,status)
                VALUES(?, ?, ?, 'WECHAT', 1, ?, 100.00, 'CNY', 'PREPAY')
                """, merchantId, order.orderId(), customerId, outTradeNo);

        TransactionAmount amount = new TransactionAmount();
        amount.setCurrency("CNY");
        amount.setTotal(10000);
        TransactionPayer payer = new TransactionPayer();
        payer.setOpenid("concurrency-test-openid");
        Transaction paid = new Transaction();
        paid.setAppid("wx-concurrency-test");
        paid.setMchid("1900000001");
        paid.setOutTradeNo(outTradeNo);
        paid.setTransactionId("4200000000000000000000000000000061");
        paid.setTradeState(Transaction.TradeStateEnum.SUCCESS);
        paid.setTradeType(Transaction.TradeTypeEnum.JSAPI);
        paid.setAmount(amount);
        paid.setPayer(payer);
        paid.setSuccessTime(OffsetDateTime.now(ZoneOffset.ofHours(8)).toString());

        WechatPayGateway gateway = new WechatPayGateway() {
            @Override public boolean isEnabled() { return true; }
            @Override public String appId() { return "wx-concurrency-test"; }
            @Override public String merchantId() { return "1900000001"; }
            @Override public PaymentInvocation createPrepay(
                    String no, int fen, String openid, String description, String timeExpire) {
                throw new UnsupportedOperationException();
            }
            @Override public Transaction query(String no) { throw new UnsupportedOperationException(); }
            @Override public void close(String no) { throw new UnsupportedOperationException(); }
            @Override public Transaction parseNotification(
                    String serial, String nonce, String signature, String timestamp,
                    String signatureType, String rawBody) {
                throw new UnsupportedOperationException();
            }
        };
        ConsumerPaymentService payments = new ConsumerPaymentService(
                jdbc, gateway, orders, new ObjectMapper(),
                new DataSourceTransactionManager(jdbc.getDataSource()), TEST_MERCHANT_CODE);

        // Negative callback cases must be rejected before any inventory/order mutation.
        Transaction wrongAmount = copyTransaction(paid);
        wrongAmount.getAmount().setTotal(9999);
        assertThrows(org.springframework.web.server.ResponseStatusException.class,
                () -> payments.handleVerifiedNotification(wrongAmount));
        Transaction wrongApp = copyTransaction(paid);
        wrongApp.setAppid("wx-untrusted-app");
        assertThrows(org.springframework.web.server.ResponseStatusException.class,
                () -> payments.handleVerifiedNotification(wrongApp));
        assertEquals("UNPAID", jdbc.queryForObject(
                "SELECT payment_status FROM sales_order WHERE merchant_id=? AND id=?",
                String.class, merchantId, order.orderId()));
        assertEquals(0, jdbc.queryForObject("""
                SELECT COUNT(*) FROM inventory_txn
                WHERE merchant_id=? AND reference_type='SALES_ORDER'
                  AND reference_id=? AND txn_type='DEDUCT'
                """, Integer.class, merchantId, order.orderId()));

        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var first = executor.submit((java.util.concurrent.Callable<Void>) () -> {
                deliver(payments, paid, ready, start);
                return null;
            });
            var second = executor.submit((java.util.concurrent.Callable<Void>) () -> {
                deliver(payments, paid, ready, start);
                return null;
            });
            assertTrue(ready.await(10, TimeUnit.SECONDS), "两个支付回调线程未能就绪");
            start.countDown();
            first.get(20, TimeUnit.SECONDS);
            second.get(20, TimeUnit.SECONDS);
        }

        assertEquals("PAID", jdbc.queryForObject(
                "SELECT payment_status FROM sales_order WHERE merchant_id=? AND id=?",
                String.class, merchantId, order.orderId()));
        assertEquals("SUCCESS", jdbc.queryForObject("""
                SELECT status FROM payment_transaction
                WHERE merchant_id=? AND out_trade_no=?
                """, String.class, merchantId, outTradeNo));
        assertEquals(2, jdbc.queryForObject("""
                SELECT COUNT(*) FROM inventory_txn
                WHERE merchant_id=? AND reference_type='SALES_ORDER'
                  AND reference_id=? AND txn_type='DEDUCT'
                """, Integer.class, merchantId, order.orderId()));
        assertEquals(2, jdbc.queryForObject("""
                SELECT COUNT(*) FROM order_fulfillment
                WHERE merchant_id=? AND order_id=?
                """, Integer.class, merchantId, order.orderId()));
        assertEquals(2, jdbc.queryForObject("""
                SELECT COUNT(*) FROM order_fulfillment_event
                WHERE merchant_id=? AND order_id=? AND action='AUTO_CREATE'
                """, Integer.class, merchantId, order.orderId()));
        assertEquals(0, jdbc.queryForObject("""
                SELECT COALESCE(SUM(reserved_qty),0) FROM inventory
                WHERE merchant_id=? AND sku_id=?
                """, Integer.class, merchantId, skuId));
        assertEquals(0, jdbc.queryForObject("""
                SELECT COUNT(*) FROM sales_order_item_reservation
                WHERE merchant_id=? AND order_id=? AND status<>'DEDUCTED'
                """, Integer.class, merchantId, order.orderId()));
        assertEquals(2, jdbc.queryForObject("""
                SELECT COUNT(*) FROM inventory
                WHERE merchant_id=? AND sku_id=? AND on_hand_qty=0
                """, Integer.class, merchantId, skuId));

        // A replay carrying a different WeChat transaction ID is a conflict,
        // not an idempotent duplicate; it must not change the settled state.
        Transaction conflictingReplay = copyTransaction(paid);
        conflictingReplay.setTransactionId("4200000000000000000000000000000099");
        assertThrows(org.springframework.web.server.ResponseStatusException.class,
                () -> payments.handleVerifiedNotification(conflictingReplay));
        assertEquals(2, jdbc.queryForObject("""
                SELECT COUNT(*) FROM inventory_txn
                WHERE merchant_id=? AND reference_type='SALES_ORDER'
                  AND reference_id=? AND txn_type='DEDUCT'
                """, Integer.class, merchantId, order.orderId()));
        assertEquals(2, jdbc.queryForObject("""
                SELECT COUNT(*) FROM order_fulfillment
                WHERE merchant_id=? AND order_id=?
                """, Integer.class, merchantId, order.orderId()));
    }

    private static Transaction copyTransaction(Transaction source) {
        Transaction copy = new Transaction();
        copy.setAppid(source.getAppid());
        copy.setMchid(source.getMchid());
        copy.setOutTradeNo(source.getOutTradeNo());
        copy.setTransactionId(source.getTransactionId());
        copy.setTradeState(source.getTradeState());
        copy.setTradeType(source.getTradeType());
        TransactionAmount amount = new TransactionAmount();
        amount.setCurrency(source.getAmount().getCurrency());
        amount.setTotal(source.getAmount().getTotal());
        copy.setAmount(amount);
        TransactionPayer payer = new TransactionPayer();
        payer.setOpenid(source.getPayer().getOpenid());
        copy.setPayer(payer);
        copy.setSuccessTime(source.getSuccessTime());
        return copy;
    }

    private static void deliver(ConsumerPaymentService payments, Transaction paid,
                                CountDownLatch ready, CountDownLatch start) throws Exception {
        ready.countDown();
        if (!start.await(10, TimeUnit.SECONDS)) {
            throw new IllegalStateException("并发支付启动屏障超时");
        }
        payments.handleVerifiedNotification(paid);
    }

    private static JdbcTemplate freshDatabase() {
        JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(
                MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword()));
        Flyway.configure().dataSource(jdbc.getDataSource())
                .locations("classpath:db/migration")
                .cleanDisabled(false).load().clean();
        Flyway.configure().dataSource(jdbc.getDataSource())
                .locations("classpath:db/migration").load().migrate();
        return jdbc;
    }

    private static long insertMerchant(JdbcTemplate jdbc) {
        jdbc.update("INSERT INTO sys_merchant(merchant_code,merchant_name) VALUES(?,?)",
                TEST_MERCHANT_CODE, "并发支付测试商家");
        return jdbc.queryForObject(
                "SELECT id FROM sys_merchant WHERE merchant_code=?", Long.class, TEST_MERCHANT_CODE);
    }

    private static long insertCustomer(JdbcTemplate jdbc, long merchantId) {
        jdbc.update("""
                INSERT INTO customer(merchant_id,customer_no,wx_openid,display_name,status)
                VALUES(?, 'KHPAYCONC001', 'concurrency-test-openid', '并发支付测试客户', 1)
                """, merchantId);
        return jdbc.queryForObject("""
                SELECT id FROM customer WHERE merchant_id=? AND wx_openid='concurrency-test-openid'
                """, Long.class, merchantId);
    }

    private static long insertSellableSku(JdbcTemplate jdbc, long merchantId) {
        jdbc.update("""
                INSERT INTO product(merchant_id,style_code,product_name,status,deleted,base_price)
                VALUES(?, 'PAY-CONC-STYLE', '并发支付测试商品', 1, 0, 50.00)
                """, merchantId);
        long productId = jdbc.queryForObject("""
                SELECT id FROM product WHERE merchant_id=? AND style_code='PAY-CONC-STYLE'
                """, Long.class, merchantId);
        jdbc.update("""
                INSERT INTO product_sku(merchant_id,product_id,sku_code,color_name,size_name,status)
                VALUES(?, ?, 'PAY-CONC-SKU', '黑色', 'M', 1)
                """, merchantId, productId);
        return jdbc.queryForObject("""
                SELECT id FROM product_sku WHERE merchant_id=? AND sku_code='PAY-CONC-SKU'
                """, Long.class, merchantId);
    }

    private static long insertCart(JdbcTemplate jdbc, long merchantId, long customerId, long skuId) {
        jdbc.update("INSERT INTO consumer_cart(merchant_id,customer_id) VALUES(?,?)", merchantId, customerId);
        long cartId = jdbc.queryForObject("""
                SELECT id FROM consumer_cart WHERE merchant_id=? AND customer_id=?
                """, Long.class, merchantId, customerId);
        jdbc.update("""
                INSERT INTO consumer_cart_item(merchant_id,cart_id,sku_id,quantity,is_selected)
                VALUES(?,?,?,2,1)
                """, merchantId, cartId, skuId);
        return cartId;
    }

    private static long insertWarehouseAndStock(
            JdbcTemplate jdbc, long merchantId, String code, long skuId) {
        jdbc.update("""
                INSERT INTO warehouse
                    (merchant_id,warehouse_code,warehouse_name,status,is_default,sort_order)
                VALUES(?,?,?,1,0,0)
                """, merchantId, code, code);
        long warehouseId = jdbc.queryForObject("""
                SELECT id FROM warehouse WHERE merchant_id=? AND warehouse_code=?
                """, Long.class, merchantId, code);
        jdbc.update("""
                INSERT INTO inventory(merchant_id,warehouse_id,sku_id,on_hand_qty,reserved_qty)
                VALUES(?,?,?,1,0)
                """, merchantId, warehouseId, skuId);
        return warehouseId;
    }

    private static void insertShippingConfig(JdbcTemplate jdbc, long merchantId) {
        jdbc.update("""
                INSERT INTO merchant_shipping_config(merchant_id,flat_shipping_fee,status)
                VALUES(?,0.00,1)
                """, merchantId);
    }
}
