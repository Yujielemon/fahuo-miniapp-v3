package com.jiejie.fahuo.app.integration;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jiejie.fahuo.app.service.AdminOrderService;
import com.jiejie.fahuo.app.service.ConsumerAddressService;
import com.jiejie.fahuo.app.service.ConsumerOrderService;
import com.jiejie.fahuo.app.service.ConsumerPaymentService;
import com.jiejie.fahuo.app.wechat.WechatPayGateway;
import com.jiejie.fahuo.auth.model.ConsumerPrincipal;
import com.jiejie.fahuo.common.exception.BusinessException;
import com.jiejie.fahuo.product.ConsumerPriceQuoteService;
import com.jiejie.fahuo.product.SchemeEPricingService;
import com.jiejie.fahuo.system.service.OperationLogService;
import com.wechat.pay.java.service.payments.model.Transaction;
import com.wechat.pay.java.service.payments.model.TransactionAmount;
import com.wechat.pay.java.service.payments.model.TransactionPayer;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.*;

/**
 * V47: admin assigns one warehouse to an unpaid order.
 *
 * Runs against a scratch MySQL given by -Dv47.test.jdbc.url (user/password
 * default "test"/"test", overridable with -Dv47.test.jdbc.user/password).
 * Skipped when the property is absent, so CI without that database is
 * unaffected. Never point it at the live fahuo_v3_test database.
 */
class V47AssignWarehouseTest {

    private JdbcTemplate freshDatabase() {
        String url = System.getProperty("v47.test.jdbc.url");
        Assumptions.assumeTrue(url != null && !url.isBlank(), "V47 scratch MySQL not configured");
        JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(url,
                System.getProperty("v47.test.jdbc.user", "test"),
                System.getProperty("v47.test.jdbc.password", "test")));
        Flyway.configure().dataSource(jdbc.getDataSource()).locations("classpath:db/migration")
                .cleanDisabled(false).load().clean();
        Flyway.configure().dataSource(jdbc.getDataSource()).locations("classpath:db/migration")
                .load().migrate();
        return jdbc;
    }

    private record Fixture(JdbcTemplate jdbc, long merchantId, long actorId, long warehouseId, long warehouse2Id,
                           long skuId, ConsumerPrincipal principal,
                           ConsumerOrderService.OrderView order, AdminOrderService adminOrders) {}

    private Fixture fixture() {
        JdbcTemplate jdbc = freshDatabase();
        jdbc.update("INSERT INTO sys_merchant(merchant_code,merchant_name) VALUES('v47-test','V47测试商家')");
        Long merchantId = jdbc.queryForObject(
                "SELECT id FROM sys_merchant WHERE merchant_code='v47-test'", Long.class);
        jdbc.update("""
                INSERT INTO sys_staff
                (merchant_id,username,password_hash,display_name,status,failed_login_count,password_changed_at)
                VALUES(?,?,'test-only-hash',?,1,0,NOW(3))
                """, merchantId, "actor", "actor");
        Long actorId = jdbc.queryForObject(
                "SELECT id FROM sys_staff WHERE merchant_id=? AND username='actor'",
                Long.class, merchantId);
        jdbc.update("""
                INSERT INTO customer(merchant_id,customer_no,wx_openid,display_name,status)
                VALUES(?, 'KHV47001', 'v47-test-openid', 'V47测试客户', 1)
                """, merchantId);
        Long customerId = jdbc.queryForObject(
                "SELECT id FROM customer WHERE merchant_id=? AND wx_openid='v47-test-openid'",
                Long.class, merchantId);
        ConsumerPrincipal principal = new ConsumerPrincipal(customerId, merchantId, "V47测试客户");
        jdbc.update("""
                INSERT INTO product(merchant_id,style_code,product_name,status,deleted,base_price)
                VALUES(?, 'V47-STYLE', 'V47测试商品', 1, 0, 50.00)
                """, merchantId);
        Long productId = jdbc.queryForObject(
                "SELECT id FROM product WHERE merchant_id=? AND style_code='V47-STYLE'",
                Long.class, merchantId);
        jdbc.update("""
                INSERT INTO product_sku
                    (merchant_id,product_id,sku_code,color_name,size_name,status)
                VALUES(?, ?, 'V47-SKU', '黑色', 'M', 1)
                """, merchantId, productId);
        Long skuId = jdbc.queryForObject(
                "SELECT id FROM product_sku WHERE merchant_id=? AND sku_code='V47-SKU'",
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
                VALUES(?, 'V47-WH', 'V47测试仓', 1, 1, 0)
                """, merchantId);
        Long warehouseId = jdbc.queryForObject(
                "SELECT id FROM warehouse WHERE merchant_id=? AND warehouse_code='V47-WH'",
                Long.class, merchantId);
        jdbc.update("""
                INSERT INTO warehouse
                    (merchant_id,warehouse_code,warehouse_name,status,is_default,sort_order)
                VALUES(?, 'V47-WH2', 'V47第二仓', 1, 0, 1)
                """, merchantId);
        Long warehouse2Id = jdbc.queryForObject(
                "SELECT id FROM warehouse WHERE merchant_id=? AND warehouse_code='V47-WH2'",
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
        ConsumerAddressService addressService = new ConsumerAddressService(jdbc, "v47-test");
        var address = transaction.execute(status -> addressService.create(principal,
                new ConsumerAddressService.AddressCommand(
                        "李四", "13800138001", "浙江省", "杭州市", "西湖区",
                        "V47测试路1号", null, true)));
        ConsumerPriceQuoteService quotes = new ConsumerPriceQuoteService(
                jdbc, new SchemeEPricingService(jdbc), "v47-test");
        ConsumerOrderService orders = new ConsumerOrderService(
                jdbc, quotes, addressService, "v47-test");
        var order = transaction.execute(status ->
                orders.createOrder(principal, address.id(), "v47-order-key-001", ""));
        AdminOrderService adminOrders = new AdminOrderService(jdbc,
                new DataSourceTransactionManager(jdbc.getDataSource()), orders,
                new OperationLogService(jdbc));
        return new Fixture(jdbc, merchantId, actorId, warehouseId, warehouse2Id, skuId,
                principal, order, adminOrders);
    }

    private void payOrder(Fixture f) {
        String tradeNo = String.format(Locale.ROOT, "%032d", f.order().orderId());
        f.jdbc().update("""
                INSERT INTO payment_transaction
                    (merchant_id,order_id,customer_id,payment_channel,attempt_no,
                     out_trade_no,amount,currency,status)
                VALUES(?, ?, ?, 'WECHAT', 1, ?, ?, 'CNY', 'PREPAY')
                """, f.merchantId(), f.order().orderId(), f.principal().customerId(),
                tradeNo, f.order().payableAmount());
        TransactionAmount amount = new TransactionAmount();
        amount.setCurrency("CNY");
        amount.setTotal(f.order().payableAmount().movePointRight(2).intValueExact());
        TransactionPayer payer = new TransactionPayer();
        payer.setOpenid("v47-test-openid");
        Transaction transaction = new Transaction();
        transaction.setAppid("wx-v47-test");
        transaction.setMchid("1900000001");
        transaction.setOutTradeNo(tradeNo);
        transaction.setTransactionId(String.format(Locale.ROOT, "42%030d", f.order().orderId()));
        transaction.setTradeState(Transaction.TradeStateEnum.SUCCESS);
        transaction.setTradeType(Transaction.TradeTypeEnum.JSAPI);
        transaction.setAmount(amount);
        transaction.setPayer(payer);
        transaction.setSuccessTime(OffsetDateTime.now(ZoneOffset.ofHours(8)).toString());
        ConsumerPaymentService payments = new ConsumerPaymentService(f.jdbc(),
                new WechatPayGateway() {
                    @Override public boolean isEnabled() { return true; }
                    @Override public String appId() { return "wx-v47-test"; }
                    @Override public String merchantId() { return "1900000001"; }
                    @Override public PaymentInvocation createPrepay(String n, int v, String o, String d, String t) {
                        throw new UnsupportedOperationException();
                    }
                    @Override public Transaction query(String n) { return transaction; }
                    @Override public void close(String n) { throw new UnsupportedOperationException(); }
                    @Override public Transaction parseNotification(String s, String n, String sig, String t, String typ, String body) {
                        throw new UnsupportedOperationException();
                    }
                },
                new ConsumerOrderService(f.jdbc(),
                        new ConsumerPriceQuoteService(f.jdbc(), new SchemeEPricingService(f.jdbc()), "v47-test"),
                        new ConsumerAddressService(f.jdbc(), "v47-test"), "v47-test"),
                new ObjectMapper(),
                new DataSourceTransactionManager(f.jdbc().getDataSource()), "v47-test");
        payments.handleVerifiedNotification(transaction);
        assertEquals("PAID", f.jdbc().queryForObject(
                "SELECT order_status FROM sales_order WHERE id=?", String.class, f.order().orderId()));
    }

    private long[] stock(Fixture f, long warehouseId) {
        return new long[]{
                f.jdbc().queryForObject("SELECT on_hand_qty FROM inventory WHERE merchant_id=? AND warehouse_id=? AND sku_id=?",
                        Long.class, f.merchantId(), warehouseId, f.skuId()),
                f.jdbc().queryForObject("SELECT reserved_qty FROM inventory WHERE merchant_id=? AND warehouse_id=? AND sku_id=?",
                        Long.class, f.merchantId(), warehouseId, f.skuId())};
    }

    private long txnDeltaSum(Fixture f, long warehouseId, String txnType) {
        Long sum = f.jdbc().queryForObject("""
                SELECT COALESCE(SUM(reserved_delta),0) FROM inventory_txn
                WHERE merchant_id=? AND reference_type='SALES_ORDER' AND reference_id=?
                  AND warehouse_id=? AND txn_type=?
                """, Long.class, f.merchantId(), f.order().orderId(), warehouseId, txnType);
        return sum == null ? 0L : sum;
    }

    @Test
    void assignToWarehouseWithFullStockMovesReservation() {
        Fixture f = fixture();
        var summary = f.adminOrders().assignWarehouse(
                f.merchantId(), f.order().orderNo(), f.actorId(), f.warehouse2Id());
        assertEquals(f.warehouse2Id(), summary.warehouseId());
        assertEquals("SINGLE", f.jdbc().queryForObject(
                "SELECT fulfillment_mode FROM sales_order WHERE id=?", String.class, f.order().orderId()));
        assertEquals("PENDING_PAYMENT", f.jdbc().queryForObject(
                "SELECT order_status FROM sales_order WHERE id=?", String.class, f.order().orderId()));
        assertArrayEquals(new long[]{10L, 0L}, stock(f, f.warehouseId()));
        assertArrayEquals(new long[]{10L, 2L}, stock(f, f.warehouse2Id()));
        assertEquals(f.warehouse2Id(), f.jdbc().queryForObject(
                "SELECT warehouse_id FROM sales_order_item_reservation WHERE merchant_id=? AND order_id=?",
                Long.class, f.merchantId(), f.order().orderId()));
        assertEquals("RESERVED", f.jdbc().queryForObject(
                "SELECT status FROM sales_order_item_reservation WHERE merchant_id=? AND order_id=?",
                String.class, f.merchantId(), f.order().orderId()));
        assertEquals(-2L, txnDeltaSum(f, f.warehouseId(), "RELEASE"));
        assertEquals(2L, txnDeltaSum(f, f.warehouse2Id(), "RESERVE"));
    }

    @Test
    void assignToShortWarehouseIsRejectedAndKeepsOriginalReservation() {
        Fixture f = fixture();
        f.jdbc().update("UPDATE inventory SET on_hand_qty=1 WHERE merchant_id=? AND warehouse_id=? AND sku_id=?",
                f.merchantId(), f.warehouse2Id(), f.skuId());
        BusinessException blocked = assertThrows(BusinessException.class, () ->
                f.adminOrders().assignWarehouse(f.merchantId(), f.order().orderNo(), f.actorId(), f.warehouse2Id()));
        assertEquals("ORDER_WAREHOUSE_STOCK", blocked.getCode());
        assertEquals(f.warehouseId(), f.jdbc().queryForObject(
                "SELECT warehouse_id FROM sales_order WHERE id=?", Long.class, f.order().orderId()));
        assertArrayEquals(new long[]{10L, 2L}, stock(f, f.warehouseId()));
        assertArrayEquals(new long[]{1L, 0L}, stock(f, f.warehouse2Id()));
        assertEquals(f.warehouseId(), f.jdbc().queryForObject(
                "SELECT warehouse_id FROM sales_order_item_reservation WHERE merchant_id=? AND order_id=?",
                Long.class, f.merchantId(), f.order().orderId()));
        assertEquals(0, f.jdbc().queryForObject("""
                SELECT COUNT(*) FROM inventory_txn
                WHERE merchant_id=? AND reference_type='SALES_ORDER' AND reference_id=? AND txn_type='RELEASE'
                """, Integer.class, f.merchantId(), f.order().orderId()));
    }

    @Test
    void assignPaidOrderIsRejected() {
        Fixture f = fixture();
        payOrder(f);
        BusinessException blocked = assertThrows(BusinessException.class, () ->
                f.adminOrders().assignWarehouse(f.merchantId(), f.order().orderNo(), f.actorId(), f.warehouse2Id()));
        assertEquals("ORDER_ASSIGN_WAREHOUSE_BLOCKED", blocked.getCode());
        assertEquals(f.warehouseId(), f.jdbc().queryForObject(
                "SELECT warehouse_id FROM sales_order WHERE id=?", Long.class, f.order().orderId()));
        assertArrayEquals(new long[]{8L, 0L}, stock(f, f.warehouseId()));
    }

    @Test
    void assignToMissingOrDisabledWarehouseIsRejected() {
        Fixture f = fixture();
        BusinessException missing = assertThrows(BusinessException.class, () ->
                f.adminOrders().assignWarehouse(f.merchantId(), f.order().orderNo(), f.actorId(), 999999L));
        assertEquals("ORDER_WAREHOUSE_INVALID", missing.getCode());
        f.jdbc().update("UPDATE warehouse SET status=0 WHERE merchant_id=? AND id=?",
                f.merchantId(), f.warehouse2Id());
        BusinessException disabled = assertThrows(BusinessException.class, () ->
                f.adminOrders().assignWarehouse(f.merchantId(), f.order().orderNo(), f.actorId(), f.warehouse2Id()));
        assertEquals("ORDER_WAREHOUSE_INVALID", disabled.getCode());
        assertEquals(f.warehouseId(), f.jdbc().queryForObject(
                "SELECT warehouse_id FROM sales_order WHERE id=?", Long.class, f.order().orderId()));
        assertArrayEquals(new long[]{10L, 2L}, stock(f, f.warehouseId()));
    }

    @Test
    void assignTwiceBackToOriginalWarehouseDoesNotViolateTxnUniqueKey() {
        Fixture f = fixture();
        f.adminOrders().assignWarehouse(f.merchantId(), f.order().orderNo(), f.actorId(), f.warehouse2Id());
        var summary = f.adminOrders().assignWarehouse(f.merchantId(), f.order().orderNo(), f.actorId(), f.warehouseId());
        assertEquals(f.warehouseId(), summary.warehouseId());
        assertArrayEquals(new long[]{10L, 2L}, stock(f, f.warehouseId()));
        assertArrayEquals(new long[]{10L, 0L}, stock(f, f.warehouse2Id()));
        // One RESERVE row per (order, warehouse, SKU): checkout +2, re-assign +2 accumulate.
        assertEquals(4L, txnDeltaSum(f, f.warehouseId(), "RESERVE"));
        assertEquals(1, f.jdbc().queryForObject("""
                SELECT COUNT(*) FROM inventory_txn
                WHERE merchant_id=? AND reference_type='SALES_ORDER' AND reference_id=?
                  AND warehouse_id=? AND txn_type='RESERVE'
                """, Integer.class, f.merchantId(), f.order().orderId(), f.warehouseId()));
        assertEquals(-2L, txnDeltaSum(f, f.warehouseId(), "RELEASE"));
        assertEquals(-2L, txnDeltaSum(f, f.warehouse2Id(), "RELEASE"));
        assertEquals(2L, txnDeltaSum(f, f.warehouse2Id(), "RESERVE"));
    }
}
