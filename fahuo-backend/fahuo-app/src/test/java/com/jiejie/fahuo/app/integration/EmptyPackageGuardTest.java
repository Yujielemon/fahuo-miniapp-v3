package com.jiejie.fahuo.app.integration;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jiejie.fahuo.app.service.AdminFulfillmentService;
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
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Empty package guard: AdminFulfillmentService.normalizePackageItems rejects an
 * empty items array the same way it rejects null, so updatePackage can no
 * longer silently clear a packed draft and createPackage can no longer create
 * an empty draft. packPackage still refuses an empty package.
 *
 * <p>The fixture is a two-SKU multi-warehouse order (SKU A only in WH1, SKU B
 * only in WH2) because only MULTI orders get auto-generated fulfillment tasks
 * at payment settlement; SINGLE orders have no task to split or pack.
 *
 * <p>Runs against a scratch MySQL given by -DemptyPackage.test.jdbc.url
 * (user/password default "test"/"test"). Skipped when the property is absent,
 * so CI without that database is unaffected. Never point it at the live
 * fahuo_v3_test database.
 */
class EmptyPackageGuardTest {

    private JdbcTemplate freshDatabase() {
        String url = System.getProperty("emptyPackage.test.jdbc.url");
        Assumptions.assumeTrue(url != null && !url.isBlank(), "Empty-package scratch MySQL not configured");
        JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(url,
                System.getProperty("emptyPackage.test.jdbc.user", "test"),
                System.getProperty("emptyPackage.test.jdbc.password", "test")));
        Flyway.configure().dataSource(jdbc.getDataSource()).locations("classpath:db/migration")
                .cleanDisabled(false).load().clean();
        Flyway.configure().dataSource(jdbc.getDataSource()).locations("classpath:db/migration")
                .load().migrate();
        return jdbc;
    }

    private record Fixture(JdbcTemplate jdbc, long merchantId, long actorId,
                           long warehouseId, long warehouse2Id, long skuId, long sku2Id,
                           ConsumerAddressService addresses, ConsumerOrderService orders,
                           AdminOrderService adminOrders) {}

    private record Buyer(ConsumerPrincipal principal, long addressId, String openid) {}

    private record PickingFixture(Fixture f, ConsumerOrderService.OrderView order,
                                  long fulfillmentId, long orderItemId) {}

    private Fixture fixture() {
        JdbcTemplate jdbc = freshDatabase();
        jdbc.update("INSERT INTO sys_merchant(merchant_code,merchant_name) VALUES('empty-pkg-test','空包守卫测试商家')");
        Long merchantId = jdbc.queryForObject(
                "SELECT id FROM sys_merchant WHERE merchant_code='empty-pkg-test'", Long.class);
        jdbc.update("""
                INSERT INTO sys_staff
                (merchant_id,username,password_hash,display_name,status,failed_login_count,password_changed_at)
                VALUES(?,'actor','test-only-hash','actor',1,0,NOW(3))
                """, merchantId);
        Long actorId = jdbc.queryForObject(
                "SELECT id FROM sys_staff WHERE merchant_id=? AND username='actor'",
                Long.class, merchantId);
        jdbc.update("""
                INSERT INTO product(merchant_id,style_code,product_name,status,deleted,base_price)
                VALUES(?, 'EMPTY-STYLE', '空包守卫测试商品', 1, 0, 50.00)
                """, merchantId);
        Long productId = jdbc.queryForObject(
                "SELECT id FROM product WHERE merchant_id=? AND style_code='EMPTY-STYLE'",
                Long.class, merchantId);
        jdbc.update("""
                INSERT INTO product_sku
                    (merchant_id,product_id,sku_code,color_name,size_name,status)
                VALUES(?, ?, 'EMPTY-SKU', '黑色', 'M', 1)
                """, merchantId, productId);
        Long skuId = jdbc.queryForObject(
                "SELECT id FROM product_sku WHERE merchant_id=? AND sku_code='EMPTY-SKU'",
                Long.class, merchantId);
        jdbc.update("""
                INSERT INTO product_sku
                    (merchant_id,product_id,sku_code,color_name,size_name,status)
                VALUES(?, ?, 'EMPTY-SKU2', '白色', 'L', 1)
                """, merchantId, productId);
        Long sku2Id = jdbc.queryForObject(
                "SELECT id FROM product_sku WHERE merchant_id=? AND sku_code='EMPTY-SKU2'",
                Long.class, merchantId);
        jdbc.update("""
                INSERT INTO warehouse
                    (merchant_id,warehouse_code,warehouse_name,status,is_default,sort_order)
                VALUES(?, 'EMPTY-WH', '空包守卫测试仓', 1, 1, 0)
                """, merchantId);
        Long warehouseId = jdbc.queryForObject(
                "SELECT id FROM warehouse WHERE merchant_id=? AND warehouse_code='EMPTY-WH'",
                Long.class, merchantId);
        jdbc.update("""
                INSERT INTO warehouse
                    (merchant_id,warehouse_code,warehouse_name,status,is_default,sort_order)
                VALUES(?, 'EMPTY-WH2', '空包守卫第二仓', 1, 0, 1)
                """, merchantId);
        Long warehouse2Id = jdbc.queryForObject(
                "SELECT id FROM warehouse WHERE merchant_id=? AND warehouse_code='EMPTY-WH2'",
                Long.class, merchantId);
        // SKU A lives only in WH1, SKU B only in WH2: any full order must split.
        jdbc.update("""
                INSERT INTO inventory(merchant_id,warehouse_id,sku_id,on_hand_qty,reserved_qty)
                VALUES(?, ?, ?, 10, 0)
                """, merchantId, warehouseId, skuId);
        jdbc.update("""
                INSERT INTO inventory(merchant_id,warehouse_id,sku_id,on_hand_qty,reserved_qty)
                VALUES(?, ?, ?, 10, 0)
                """, merchantId, warehouse2Id, sku2Id);
        jdbc.update("""
                INSERT INTO merchant_shipping_config(merchant_id,flat_shipping_fee,status)
                VALUES(?, 0.00, 1)
                """, merchantId);

        ConsumerAddressService addressService = new ConsumerAddressService(jdbc, "empty-pkg-test");
        ConsumerPriceQuoteService quotes = new ConsumerPriceQuoteService(
                jdbc, new SchemeEPricingService(jdbc), "empty-pkg-test");
        ConsumerOrderService orders = new ConsumerOrderService(
                jdbc, quotes, addressService, "empty-pkg-test");
        AdminOrderService adminOrders = new AdminOrderService(jdbc,
                new DataSourceTransactionManager(jdbc.getDataSource()), orders,
                new OperationLogService(jdbc));
        return new Fixture(jdbc, merchantId, actorId, warehouseId, warehouse2Id,
                skuId, sku2Id, addressService, orders, adminOrders);
    }

    private Buyer buyer(Fixture f, Map<Long, Integer> quantities) {
        String customerNo = "empty-pkg-buyer-001";
        f.jdbc().update("""
                INSERT INTO customer(merchant_id,customer_no,wx_openid,display_name,status)
                VALUES(?,?,?,?,1)
                """, f.merchantId(), customerNo, customerNo, customerNo);
        Long customerId = f.jdbc().queryForObject(
                "SELECT id FROM customer WHERE merchant_id=? AND wx_openid=?",
                Long.class, f.merchantId(), customerNo);
        ConsumerPrincipal principal = new ConsumerPrincipal(customerId, f.merchantId(), customerNo);
        f.jdbc().update("INSERT INTO consumer_cart(merchant_id,customer_id) VALUES(?, ?)",
                f.merchantId(), customerId);
        Long cartId = f.jdbc().queryForObject(
                "SELECT id FROM consumer_cart WHERE merchant_id=? AND customer_id=?",
                Long.class, f.merchantId(), customerId);
        for (var entry : quantities.entrySet()) {
            f.jdbc().update("""
                    INSERT INTO consumer_cart_item(merchant_id,cart_id,sku_id,quantity,is_selected)
                    VALUES(?,?,?,?,1)
                    """, f.merchantId(), cartId, entry.getKey(), entry.getValue());
        }
        TransactionTemplate transaction = new TransactionTemplate(
                new DataSourceTransactionManager(f.jdbc().getDataSource()));
        var address = transaction.execute(status -> f.addresses().create(principal,
                new ConsumerAddressService.AddressCommand(
                        "李四", "13800138001", "浙江省", "杭州市", "西湖区",
                        "空包守卫测试路1号", null, true)));
        return new Buyer(principal, address.id(), customerNo);
    }

    private ConsumerOrderService.OrderView checkout(Fixture f, Buyer buyer) {
        TransactionTemplate transaction = new TransactionTemplate(
                new DataSourceTransactionManager(f.jdbc().getDataSource()));
        return transaction.execute(status ->
                f.orders().createOrder(buyer.principal(), buyer.addressId(),
                        "empty-pkg-checkout-001", ""));
    }

    private void payOrder(Fixture f, Buyer buyer, ConsumerOrderService.OrderView order) {
        String tradeNo = String.format(Locale.ROOT, "%032d", order.orderId());
        f.jdbc().update("""
                INSERT INTO payment_transaction
                    (merchant_id,order_id,customer_id,payment_channel,attempt_no,
                     out_trade_no,amount,currency,status)
                VALUES(?, ?, ?, 'WECHAT', 1, ?, ?, 'CNY', 'PREPAY')
                """, f.merchantId(), order.orderId(), buyer.principal().customerId(),
                tradeNo, order.payableAmount());
        TransactionAmount amount = new TransactionAmount();
        amount.setCurrency("CNY");
        amount.setTotal(order.payableAmount().movePointRight(2).intValueExact());
        TransactionPayer payer = new TransactionPayer();
        payer.setOpenid(buyer.openid());
        Transaction transaction = new Transaction();
        transaction.setAppid("wx-empty-pkg-test");
        transaction.setMchid("1900000001");
        transaction.setOutTradeNo(tradeNo);
        transaction.setTransactionId(String.format(Locale.ROOT, "42%030d", order.orderId()));
        transaction.setTradeState(Transaction.TradeStateEnum.SUCCESS);
        transaction.setTradeType(Transaction.TradeTypeEnum.JSAPI);
        transaction.setAmount(amount);
        transaction.setPayer(payer);
        transaction.setSuccessTime(OffsetDateTime.now(ZoneOffset.ofHours(8)).toString());
        ConsumerPaymentService payments = new ConsumerPaymentService(f.jdbc(),
                new WechatPayGateway() {
                    @Override public boolean isEnabled() { return true; }
                    @Override public String appId() { return "wx-empty-pkg-test"; }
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
                        new ConsumerPriceQuoteService(f.jdbc(), new SchemeEPricingService(f.jdbc()), "empty-pkg-test"),
                        new ConsumerAddressService(f.jdbc(), "empty-pkg-test"), "empty-pkg-test"),
                new ObjectMapper(),
                new DataSourceTransactionManager(f.jdbc().getDataSource()), "empty-pkg-test");
        payments.handleVerifiedNotification(transaction);
        assertEquals("PAID", f.jdbc().queryForObject(
                "SELECT order_status FROM sales_order WHERE id=?", String.class, order.orderId()));
    }

    private static void enableMultiWarehouseCheckout(ConsumerOrderService orders) {
        try {
            var field = ConsumerOrderService.class.getDeclaredField("multiWarehouseCheckoutEnabled");
            field.setAccessible(true);
            field.setBoolean(orders, true);
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private AdminFulfillmentService fulfillment(Fixture f) {
        return new AdminFulfillmentService(f.jdbc(),
                new DataSourceTransactionManager(f.jdbc().getDataSource()),
                f.adminOrders(), new OperationLogService(f.jdbc()));
    }

    private PickingFixture pickingFixture() {
        Fixture f = fixture();
        enableMultiWarehouseCheckout(f.orders());
        Buyer b = buyer(f, Map.of(f.skuId(), 1, f.sku2Id(), 1));
        ConsumerOrderService.OrderView order = checkout(f, b);
        assertEquals("MULTI", f.jdbc().queryForObject(
                "SELECT fulfillment_mode FROM sales_order WHERE id=?", String.class, order.orderId()));
        payOrder(f, b, order);
        long fulfillmentId = f.jdbc().queryForObject("""
                SELECT id FROM order_fulfillment
                WHERE merchant_id=? AND order_id=? ORDER BY warehouse_id LIMIT 1
                """, Long.class, f.merchantId(), order.orderId());
        AdminFulfillmentService service = fulfillment(f);
        assertEquals("PICKING", service.startPicking(f.merchantId(), fulfillmentId, f.actorId()).status());
        long orderItemId = service.detail(f.merchantId(), fulfillmentId).items().get(0).orderItemId();
        return new PickingFixture(f, order, fulfillmentId, orderItemId);
    }

    private long createDraft(PickingFixture p) {
        Fixture f = p.f();
        var workspace = fulfillment(f).createPackage(f.merchantId(), p.fulfillmentId(), f.actorId(),
                new AdminFulfillmentService.CreatePackageCommand("empty-pkg-draft-001",
                        List.of(new AdminFulfillmentService.PackageItemCommand(p.orderItemId(), 1L)),
                        new BigDecimal("0.500")));
        assertEquals(1, workspace.packages().size());
        assertEquals("DRAFT", workspace.packages().get(0).status());
        return workspace.packages().get(0).packageId();
    }

    private AdminFulfillmentService.PackageRow readDraft(PickingFixture p, long packageId) {
        Fixture f = p.f();
        return fulfillment(f).packageWorkspace(f.merchantId(), p.fulfillmentId()).packages().stream()
                .filter(pkg -> pkg.packageId() == packageId).findFirst().orElseThrow();
    }

    @Test
    void createPackageWithEmptyItemsIsRejectedAndCreatesNothing() {
        PickingFixture p = pickingFixture();
        Fixture f = p.f();
        BusinessException blocked = assertThrows(BusinessException.class, () ->
                fulfillment(f).createPackage(f.merchantId(), p.fulfillmentId(), f.actorId(),
                        new AdminFulfillmentService.CreatePackageCommand(
                                "empty-pkg-create-001", List.of(), null)));
        assertEquals("FULFILLMENT_PACKAGE_ITEMS_INVALID", blocked.getCode());
        assertEquals(0, f.jdbc().queryForObject("""
                SELECT COUNT(*) FROM logistics_package
                WHERE merchant_id=? AND fulfillment_id=?
                """, Integer.class, f.merchantId(), p.fulfillmentId()));
    }

    @Test
    void updatePackageWithEmptyItemsIsRejectedAndKeepsDraft() {
        PickingFixture p = pickingFixture();
        Fixture f = p.f();
        long packageId = createDraft(p);
        BusinessException blocked = assertThrows(BusinessException.class, () ->
                fulfillment(f).updatePackage(f.merchantId(), p.fulfillmentId(), packageId, f.actorId(),
                        new AdminFulfillmentService.PackageCommand(List.of(), null)));
        assertEquals("FULFILLMENT_PACKAGE_ITEMS_INVALID", blocked.getCode());
        var kept = readDraft(p, packageId);
        assertEquals("DRAFT", kept.status());
        assertEquals(1, kept.items().size());
        assertEquals(1L, kept.items().get(0).quantity());
    }

    @Test
    void updatePackageWithNullItemsIsRejectedAndKeepsDraft() {
        PickingFixture p = pickingFixture();
        Fixture f = p.f();
        long packageId = createDraft(p);
        BusinessException blocked = assertThrows(BusinessException.class, () ->
                fulfillment(f).updatePackage(f.merchantId(), p.fulfillmentId(), packageId, f.actorId(),
                        new AdminFulfillmentService.PackageCommand(null, null)));
        assertEquals("FULFILLMENT_PACKAGE_ITEMS_INVALID", blocked.getCode());
        var kept = readDraft(p, packageId);
        assertEquals("DRAFT", kept.status());
        assertEquals(1, kept.items().size());
        assertEquals(1L, kept.items().get(0).quantity());
    }

    @Test
    void packEmptyPackageIsRejected() {
        PickingFixture p = pickingFixture();
        Fixture f = p.f();
        f.jdbc().update("""
                INSERT INTO logistics_package
                    (merchant_id,fulfillment_id,order_id,warehouse_id,package_no,request_key,status,selection_mode,weight_kg)
                VALUES(?,?,?,?,'EMPTY-PACK-TEST-01','empty-pack-test-key-001','DRAFT','AUTO',NULL)
                """, f.merchantId(), p.fulfillmentId(), p.order().orderId(), f.warehouseId());
        long packageId = f.jdbc().queryForObject("""
                SELECT id FROM logistics_package
                WHERE merchant_id=? AND fulfillment_id=? AND package_no='EMPTY-PACK-TEST-01'
                """, Long.class, f.merchantId(), p.fulfillmentId());
        BusinessException blocked = assertThrows(BusinessException.class, () ->
                fulfillment(f).packPackage(f.merchantId(), p.fulfillmentId(), packageId, f.actorId()));
        assertEquals("FULFILLMENT_PACKAGE_EMPTY", blocked.getCode());
        fulfillment(f).cancelPackage(f.merchantId(), p.fulfillmentId(), packageId, f.actorId());
        assertEquals("CANCELLED", f.jdbc().queryForObject(
                "SELECT status FROM logistics_package WHERE id=?", String.class, packageId));
    }
}
