package com.jiejie.fahuo.app.integration;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jiejie.fahuo.app.service.AdminRefundRestockService;
import com.jiejie.fahuo.app.service.AdminWarehouseService;
import com.jiejie.fahuo.app.service.ConsumerAddressService;
import com.jiejie.fahuo.app.service.ConsumerOrderService;
import com.jiejie.fahuo.app.service.ConsumerPaymentService;
import com.jiejie.fahuo.app.service.Kuaidi100InterceptService;
import com.jiejie.fahuo.app.wechat.WechatPayGateway;
import com.jiejie.fahuo.auth.model.ConsumerPrincipal;
import com.jiejie.fahuo.product.ConsumerPriceQuoteService;
import com.jiejie.fahuo.product.SchemeEPricingService;
import com.jiejie.fahuo.system.service.OperationLogService;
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

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;

/**
 * DevEco Code audit fixes (2026-12-13 verification):
 * P1-1 ORDER_NOT_EXIST must close the local attempt instead of waiting
 * forever; H-1 intercept callback must fail closed without a salt;
 * M-2 restock validation must ignore superseded refund rows.
 * Docker is mandatory so CI cannot silently skip these.
 */
@Testcontainers
class DevEcoAuditFixTest {

    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.4")
            .withDatabaseName("fahuo_deveco_it")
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
                           long warehouseId, long skuId, ConsumerPrincipal principal,
                           ConsumerOrderService.OrderView order,
                           ConsumerPaymentService payments,
                           AtomicReference<Supplier<Transaction>> remoteQuery,
                           String outTradeNo) {}

    private Fixture fixture(String attemptStatus) {
        JdbcTemplate jdbc = freshDatabase();
        jdbc.update("INSERT INTO sys_merchant(merchant_code,merchant_name) VALUES('deveco-test','DevEco测试商家')");
        Long merchantId = jdbc.queryForObject(
                "SELECT id FROM sys_merchant WHERE merchant_code='deveco-test'", Long.class);
        jdbc.update("""
                INSERT INTO customer(merchant_id,customer_no,wx_openid,display_name,status)
                VALUES(?, 'KHDE0001', 'deveco-test-openid', 'DevEco测试客户', 1)
                """, merchantId);
        Long customerId = jdbc.queryForObject(
                "SELECT id FROM customer WHERE merchant_id=? AND wx_openid='deveco-test-openid'",
                Long.class, merchantId);
        ConsumerPrincipal principal = new ConsumerPrincipal(customerId, merchantId, "DevEco测试客户");
        jdbc.update("""
                INSERT INTO product(merchant_id,style_code,product_name,status,deleted,base_price)
                VALUES(?, 'DE-STYLE', 'DevEco测试商品', 1, 0, 50.00)
                """, merchantId);
        Long productId = jdbc.queryForObject(
                "SELECT id FROM product WHERE merchant_id=? AND style_code='DE-STYLE'",
                Long.class, merchantId);
        jdbc.update("""
                INSERT INTO product_sku
                    (merchant_id,product_id,sku_code,color_name,size_name,status)
                VALUES(?, ?, 'DE-SKU', '黑色', 'M', 1)
                """, merchantId, productId);
        Long skuId = jdbc.queryForObject(
                "SELECT id FROM product_sku WHERE merchant_id=? AND sku_code='DE-SKU'",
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
                VALUES(?, 'DE-WH', 'DevEco测试仓', 1, 1, 0)
                """, merchantId);
        Long warehouseId = jdbc.queryForObject(
                "SELECT id FROM warehouse WHERE merchant_id=? AND warehouse_code='DE-WH'",
                Long.class, merchantId);
        jdbc.update("""
                INSERT INTO inventory(merchant_id,warehouse_id,sku_id,on_hand_qty,reserved_qty)
                VALUES(?, ?, ?, 10, 0)
                """, merchantId, warehouseId, skuId);
        jdbc.update("""
                INSERT INTO merchant_shipping_config(merchant_id,flat_shipping_fee,status)
                VALUES(?, 0.00, 1)
                """, merchantId);

        var txManager = new DataSourceTransactionManager(jdbc.getDataSource());
        TransactionTemplate transaction = new TransactionTemplate(txManager);
        ConsumerAddressService addressService = new ConsumerAddressService(jdbc, "deveco-test");
        var address = transaction.execute(status -> addressService.create(principal,
                new ConsumerAddressService.AddressCommand(
                        "李四", "13800138001", "浙江省", "杭州市", "西湖区",
                        "DevEco测试路1号", null, true)));
        ConsumerPriceQuoteService quotes = new ConsumerPriceQuoteService(
                jdbc, new SchemeEPricingService(jdbc), "deveco-test");
        ConsumerOrderService orders = new ConsumerOrderService(
                jdbc, quotes, addressService, "deveco-test");
        var order = transaction.execute(status ->
                orders.createOrder(principal, address.id(), "deveco-order-key-001", ""));

        String outTradeNo = "DE345678901234567890123456789012";
        jdbc.update("""
                INSERT INTO payment_transaction
                    (merchant_id,order_id,customer_id,payment_channel,attempt_no,
                     out_trade_no,amount,currency,status)
                VALUES(?, ?, ?, 'WECHAT', 1, ?, 100.00, 'CNY', ?)
                """, merchantId, order.orderId(), customerId, outTradeNo, attemptStatus);

        var remoteQuery = new AtomicReference<Supplier<Transaction>>(() -> null);
        WechatPayGateway gateway = new WechatPayGateway() {
            @Override public boolean isEnabled() { return true; }
            @Override public String appId() { return "wx-deveco-test"; }
            @Override public String merchantId() { return "1900000001"; }
            @Override public WechatPayGateway.PaymentInvocation createPrepay(
                    String no, int fen, String openid, String description, String timeExpire) {
                return new WechatPayGateway.PaymentInvocation(
                        "wx-deveco-test", "1700000000", "nonce-deveco",
                        "prepay_id=wx-deveco-prepay", "RSA", "fake-sign");
            }
            @Override public Transaction query(String no) { return remoteQuery.get().get(); }
            @Override public void close(String no) { }
            @Override public Transaction parseNotification(
                    String serial, String nonce, String signature, String timestamp,
                    String signatureType, String rawBody) {
                throw new UnsupportedOperationException();
            }
        };
        ConsumerPaymentService payments = new ConsumerPaymentService(
                jdbc, gateway, orders, new ObjectMapper(), txManager, "deveco-test");
        return new Fixture(jdbc, merchantId, customerId, warehouseId, skuId, principal,
                order, payments, remoteQuery, outTradeNo);
    }

    private ServiceException orderNotExist() {
        return new ServiceException(null, 404,
                "{\"code\":\"ORDER_NOT_EXIST\",\"message\":\"order not exist\"}");
    }

    private String attemptStatus(Fixture f, String outTradeNo) {
        return f.jdbc().queryForObject(
                "SELECT status FROM payment_transaction WHERE merchant_id=? AND out_trade_no=?",
                String.class, f.merchantId(), outTradeNo);
    }

    @Test
    void orderNotExistClosesAttemptAndNewPaymentCanStart() {
        Fixture f = fixture("UNKNOWN");
        f.remoteQuery().set(() -> { throw orderNotExist(); });
        var launch = f.payments().startWechatPayment(f.principal(), f.order().orderNo());
        assertEquals("CLOSED", attemptStatus(f, f.outTradeNo()),
                "attempt that does not exist at WeChat must be closed locally");
        assertTrue(launch.paymentReady(), "a fresh attempt must be created and ready to pay");
        assertEquals("prepay_id=wx-deveco-prepay", launch.packageValue());
        Integer attempts = f.jdbc().queryForObject(
                "SELECT COUNT(*) FROM payment_transaction WHERE merchant_id=? AND order_id=?",
                Integer.class, f.merchantId(), f.order().orderId());
        assertEquals(2, attempts);
        assertEquals("PREPAY", f.jdbc().queryForObject("""
                SELECT status FROM payment_transaction
                WHERE merchant_id=? AND order_id=? ORDER BY attempt_no DESC LIMIT 1
                """, String.class, f.merchantId(), f.order().orderId()));
    }

    @Test
    void expiryCloseWithOrderNotExistReleasesReservation() {
        Fixture f = fixture("UNKNOWN");
        f.jdbc().update("""
                UPDATE sales_order
                SET created_at=DATE_SUB(NOW(3), INTERVAL 16 MINUTE),
                    payment_deadline_at=DATE_SUB(NOW(3), INTERVAL 1 MINUTE)
                WHERE id=?
                """, f.order().orderId());
        f.remoteQuery().set(() -> { throw orderNotExist(); });
        assertEquals(1, f.payments().closeExpiredOrders());
        assertEquals("CLOSED", attemptStatus(f, f.outTradeNo()));
        assertEquals("CLOSED", f.jdbc().queryForObject(
                "SELECT order_status FROM sales_order WHERE id=?",
                String.class, f.order().orderId()));
        assertEquals("RELEASED", f.jdbc().queryForObject(
                "SELECT status FROM sales_order_item_reservation WHERE merchant_id=? AND order_id=?",
                String.class, f.merchantId(), f.order().orderId()));
        assertEquals(0L, f.jdbc().queryForObject(
                "SELECT reserved_qty FROM inventory WHERE merchant_id=? AND warehouse_id=? AND sku_id=?",
                Long.class, f.merchantId(), f.warehouseId(), f.skuId()));
    }

    @Test
    void interceptCallbackRejectedWhenSaltNotConfigured() {
        Fixture f = fixture("CLOSED");
        var txManager = new DataSourceTransactionManager(f.jdbc().getDataSource());
        var noSalt = new Kuaidi100InterceptService(f.jdbc(), txManager, null, null,
                new ObjectMapper(), "deveco-test", "https://test.example/intercept", "");
        // A pending intercept row the forged callback would flip to SUCCESS
        // if it were trusted (waybill FK bypassed: callback matching only
        // reads carrier_code + tracking_no).
        f.jdbc().execute((org.springframework.jdbc.core.ConnectionCallback<Void>) con -> {
            try (var st = con.createStatement()) {
                st.execute("SET FOREIGN_KEY_CHECKS=0");
                try (var ps = con.prepareStatement("""
                        INSERT INTO kuaidi100_intercept_order(merchant_id,waybill_id,order_no,
                            carrier_code,tracking_no,intercept_type,status,created_by)
                        VALUES(?,999999,?,'zhongtong','ZT123','RETURN_SEND_ADDR','INTERCEPTING',1)
                        """)) {
                    ps.setLong(1, f.merchantId());
                    ps.setString(2, f.order().orderNo());
                    ps.executeUpdate();
                }
                st.execute("SET FOREIGN_KEY_CHECKS=1");
            }
            return null;
        });
        String param = "{\"kuaidicom\":\"zhongtong\",\"kuaidinum\":\"ZT123\",\"interceptResult\":1}";
        assertFalse(noSalt.applyInterceptCallback(param, null),
                "without a configured salt the callback must be rejected, not trusted");
        assertFalse(noSalt.applyInterceptCallback(param, "DEADBEEF"));
        assertEquals("INTERCEPTING", f.jdbc().queryForObject(
                "SELECT status FROM kuaidi100_intercept_order WHERE merchant_id=? AND tracking_no='ZT123'",
                String.class, f.merchantId()),
                "forged callback must not change intercept state");
        var withSalt = new Kuaidi100InterceptService(f.jdbc(), txManager, null, null,
                new ObjectMapper(), "deveco-test", "https://test.example/intercept", "test-salt");
        assertFalse(withSalt.applyInterceptCallback(param, "DEADBEEF"),
                "wrong signature must still be rejected when salt is configured");
    }

    @Test
    void restockSubmitIgnoresSupersededRefundRows() {
        Fixture f = fixture("PREPAY");
        // Settle the payment so stock is deducted and the order is PAID.
        TransactionAmount amount = new TransactionAmount();
        amount.setCurrency("CNY");
        amount.setTotal(10000);
        TransactionPayer payer = new TransactionPayer();
        payer.setOpenid("deveco-test-openid");
        Transaction paid = new Transaction();
        paid.setAppid("wx-deveco-test");
        paid.setMchid("1900000001");
        paid.setOutTradeNo(f.outTradeNo());
        paid.setTransactionId("42000000000000000000000000000000DE");
        paid.setTradeState(Transaction.TradeStateEnum.SUCCESS);
        paid.setTradeType(Transaction.TradeTypeEnum.JSAPI);
        paid.setAmount(amount);
        paid.setPayer(payer);
        paid.setSuccessTime(OffsetDateTime.now(ZoneOffset.ofHours(8)).toString());
        f.payments().handleVerifiedNotification(paid);
        assertEquals("PAID", f.jdbc().queryForObject(
                "SELECT order_status FROM sales_order WHERE id=?",
                String.class, f.order().orderId()));
        Long paymentId = f.jdbc().queryForObject(
                "SELECT id FROM payment_transaction WHERE merchant_id=? AND out_trade_no=?",
                Long.class, f.merchantId(), f.outTradeNo());
        // Rebuilt refund: old ABNORMAL row superseded, live row SUCCESS.
        f.jdbc().update("""
                INSERT INTO payment_refund(merchant_id,payment_id,operator_id,idempotency_key,
                    out_refund_no,amount,reason,status,superseded)
                VALUES(?,?,1,'deveco-refund-old','DEVECORFOLD0000000000000000001',100.00,'退款','ABNORMAL',1)
                """, f.merchantId(), paymentId);
        f.jdbc().update("""
                INSERT INTO payment_refund(merchant_id,payment_id,operator_id,idempotency_key,
                    out_refund_no,amount,reason,status,superseded)
                VALUES(?,?,1,'deveco-refund-new','DEVECORFNEW0000000000000000002',100.00,'退款','SUCCESS',0)
                """, f.merchantId(), paymentId);
        f.jdbc().update("""
                INSERT INTO sys_staff(merchant_id,username,password_hash,display_name,status,failed_login_count,password_changed_at)
                VALUES(?, 'deveco-staff', 'x', 'DevEco员工', 1, 0, NOW(3))
                """, f.merchantId());
        Long staffId = f.jdbc().queryForObject(
                "SELECT id FROM sys_staff WHERE merchant_id=? AND username='deveco-staff'",
                Long.class, f.merchantId());
        var txManager = new DataSourceTransactionManager(f.jdbc().getDataSource());
        var restock = new AdminRefundRestockService(f.jdbc(), txManager,
                new AdminWarehouseService(f.jdbc(), txManager, new OperationLogService(f.jdbc())),
                new OperationLogService(f.jdbc()));
        var submitted = restock.submit(f.merchantId(), staffId,
                new AdminRefundRestockService.Command(
                        f.order().orderNo(), "deveco-restock-key-001", "实物核实可售", true));
        assertEquals("PENDING", submitted.status(),
                "superseded refund rows must not block restock validation");
    }
}
