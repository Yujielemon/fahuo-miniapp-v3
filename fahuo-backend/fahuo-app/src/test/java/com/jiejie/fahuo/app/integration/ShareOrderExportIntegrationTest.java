package com.jiejie.fahuo.app.integration;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jiejie.fahuo.app.service.AdminOrderService;
import com.jiejie.fahuo.app.service.AdminShippingService;
import com.jiejie.fahuo.app.service.ConsumerAddressService;
import com.jiejie.fahuo.app.service.ConsumerOrderService;
import com.jiejie.fahuo.app.service.ConsumerPaymentService;
import com.jiejie.fahuo.app.service.OrderExportService;
import com.jiejie.fahuo.app.service.ShareOrderService;
import com.jiejie.fahuo.app.wechat.WechatPayGateway;
import com.jiejie.fahuo.auth.model.ConsumerPrincipal;
import com.jiejie.fahuo.common.exception.BusinessException;
import com.jiejie.fahuo.product.ConsumerPriceQuoteService;
import com.jiejie.fahuo.product.ProductCatalogService;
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
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.*;

/**
 * V50 share-card ordering + Qianniu order export.
 * Docker is mandatory (no disabledWithoutDocker) so the CI gate can assert
 * these tests actually ran, same as PermissionSeedMigrationTest.
 */
@Testcontainers
class ShareOrderExportIntegrationTest {
    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.4")
            .withDatabaseName("fahuo_test").withUsername("test").withPassword("test")
            .withEnv("MYSQL_ROOT_HOST", "%");

    private record Fixture(JdbcTemplate jdbc, long merchantId, long actorId, long productId,
                           long skuId, long warehouseId, ConsumerPrincipal principal,
                           ShareOrderService share, OrderExportService exports,
                           ConsumerOrderService orders, String shareCode) {}

    private Fixture fixture() {
        JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(
                MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword()));
        Flyway.configure().dataSource(jdbc.getDataSource())
                .locations("classpath:db/migration").cleanDisabled(false).load().clean();
        Flyway.configure().dataSource(jdbc.getDataSource())
                .locations("classpath:db/migration").load().migrate();

        jdbc.update("INSERT INTO sys_merchant(merchant_code,merchant_name) VALUES('share-test','分享测试商家')");
        long merchantId = jdbc.queryForObject(
                "SELECT id FROM sys_merchant WHERE merchant_code='share-test'", Long.class);
        jdbc.update("""
                INSERT INTO sys_staff
                (merchant_id,username,password_hash,display_name,status,failed_login_count,password_changed_at)
                VALUES(?,'actor','test-only-hash','actor',1,0,NOW(3))
                """, merchantId);
        long actorId = jdbc.queryForObject(
                "SELECT id FROM sys_staff WHERE merchant_id=? AND username='actor'",
                Long.class, merchantId);
        jdbc.update("""
                INSERT INTO customer(merchant_id,customer_no,wx_openid,display_name,status)
                VALUES(?, 'KH900001', 'share-test-openid', '分享测试客户', 1)
                """, merchantId);
        long customerId = jdbc.queryForObject(
                "SELECT id FROM customer WHERE merchant_id=? AND wx_openid='share-test-openid'",
                Long.class, merchantId);
        jdbc.update("""
                INSERT INTO product(merchant_id,style_code,product_name,cover_image_url,status,deleted,base_price,visibility)
                VALUES(?, 'SHARE-STYLE', '未定价分享商品', 'https://img.example/cover.png', 1, 0, 0.00, 'SHARE_ONLY')
                """, merchantId);
        long productId = jdbc.queryForObject(
                "SELECT id FROM product WHERE merchant_id=? AND style_code='SHARE-STYLE'",
                Long.class, merchantId);
        jdbc.update("""
                INSERT INTO product_sku(merchant_id,product_id,sku_code,color_name,size_name,status)
                VALUES(?, ?, 'SHARE-SKU', '黑色', 'M', 1)
                """, merchantId, productId);
        long skuId = jdbc.queryForObject(
                "SELECT id FROM product_sku WHERE merchant_id=? AND sku_code='SHARE-SKU'",
                Long.class, merchantId);
        jdbc.update("""
                INSERT INTO warehouse(merchant_id,warehouse_code,warehouse_name,status,is_default,sort_order)
                VALUES(?, 'SHARE-WH', '分享测试仓', 1, 1, 0)
                """, merchantId);
        long warehouseId = jdbc.queryForObject(
                "SELECT id FROM warehouse WHERE merchant_id=? AND warehouse_code='SHARE-WH'",
                Long.class, merchantId);
        jdbc.update("INSERT INTO inventory(merchant_id,warehouse_id,sku_id,on_hand_qty,reserved_qty) VALUES(?,?,?,10,0)",
                merchantId, warehouseId, skuId);
        jdbc.update("INSERT INTO merchant_shipping_config(merchant_id,flat_shipping_fee,status) VALUES(?,0.00,1)",
                merchantId);

        var manager = new DataSourceTransactionManager(jdbc.getDataSource());
        ConsumerAddressService addresses = new ConsumerAddressService(jdbc, "share-test");
        ConsumerOrderService orders = new ConsumerOrderService(jdbc,
                new ConsumerPriceQuoteService(jdbc, new SchemeEPricingService(jdbc), "share-test"),
                addresses, "share-test");
        OperationLogService logs = new OperationLogService(jdbc);
        ShareOrderService share = new ShareOrderService(jdbc, manager, orders, logs);
        AdminOrderService adminOrders = new AdminOrderService(jdbc, manager, orders, logs);
        AdminShippingService shipping = new AdminShippingService(jdbc, manager, adminOrders);
        OrderExportService exports = new OrderExportService(jdbc, manager, shipping, logs);
        ConsumerPrincipal principal = new ConsumerPrincipal(customerId, merchantId, "分享测试客户");
        var link = share.createLink(merchantId, actorId,
                new ShareOrderService.LinkCommand(productId, null, null, null, null, false));
        assertEquals(12, link.shareCode().length());
        return new Fixture(jdbc, merchantId, actorId, productId, skuId, warehouseId,
                principal, share, exports, orders, link.shareCode());
    }

    private ShareOrderService.SubmitResult submit(Fixture f, String amount, String key) {
        return f.share().submit(f.principal(), new ShareOrderService.SubmitCommand(
                f.shareCode(), new BigDecimal(amount), "请尽快发货", key, null, "MANUAL",
                "张三", "13800138000", "浙江省", "杭州市", "西湖区", "测试路1号", null));
    }

    private void paySalesOrder(Fixture f, long salesOrderId, BigDecimal payable) {
        String tradeNo = String.format(Locale.ROOT, "%032d", salesOrderId);
        f.jdbc().update("""
                INSERT INTO payment_transaction
                    (merchant_id,order_id,customer_id,payment_channel,attempt_no,
                     out_trade_no,amount,currency,status)
                VALUES(?, ?, ?, 'WECHAT', 1, ?, ?, 'CNY', 'PREPAY')
                """, f.merchantId(), salesOrderId, f.principal().customerId(), tradeNo, payable);
        TransactionAmount amount = new TransactionAmount();
        amount.setCurrency("CNY");
        amount.setTotal(payable.movePointRight(2).intValueExact());
        TransactionPayer payer = new TransactionPayer();
        payer.setOpenid("share-test-openid");
        Transaction transaction = new Transaction();
        transaction.setAppid("wx-share-test");
        transaction.setMchid("1900000001");
        transaction.setOutTradeNo(tradeNo);
        transaction.setTransactionId(String.format(Locale.ROOT, "42%030d", salesOrderId));
        transaction.setTradeState(Transaction.TradeStateEnum.SUCCESS);
        transaction.setTradeType(Transaction.TradeTypeEnum.JSAPI);
        transaction.setAmount(amount);
        transaction.setPayer(payer);
        transaction.setSuccessTime(OffsetDateTime.now(ZoneOffset.ofHours(8)).toString());
        ConsumerPaymentService payments = new ConsumerPaymentService(f.jdbc(),
                new WechatPayGateway() {
                    @Override public boolean isEnabled() { return true; }
                    @Override public String appId() { return "wx-share-test"; }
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
                f.orders(), new ObjectMapper(),
                new DataSourceTransactionManager(f.jdbc().getDataSource()), "share-test");
        payments.handleVerifiedNotification(transaction);
        assertEquals("PAID", f.jdbc().queryForObject(
                "SELECT order_status FROM sales_order WHERE id=?", String.class, salesOrderId));
    }

    private String shareStatus(Fixture f, long shareOrderId) {
        return f.jdbc().queryForObject("SELECT status FROM share_order WHERE id=?",
                String.class, shareOrderId);
    }

    private String codeStatus(Fixture f) {
        return f.jdbc().queryForObject("SELECT code_status FROM customer WHERE id=?",
                String.class, f.principal().customerId());
    }

    @Test
    void migrationSeedsPermissionsAndTables() {
        Fixture f = fixture();
        assertEquals(50, f.jdbc().queryForObject(
                "SELECT COUNT(*) FROM flyway_schema_history WHERE success=1", Integer.class));
        assertEquals(3, f.jdbc().queryForObject("""
                SELECT COUNT(*) FROM sys_permission
                WHERE permission_code IN ('SHARE_LINK_MANAGE','SHARE_ORDER_REVIEW','ORDER_EXPORT')
                  AND status=1
                """, Integer.class));
        assertEquals(4, f.jdbc().queryForObject("""
                SELECT COUNT(*) FROM information_schema.tables
                WHERE table_schema=DATABASE()
                  AND table_name IN ('share_link','share_order','order_export_batch','order_export_item')
                """, Integer.class));
    }

    @Test
    void shareOnlyProductHiddenFromCatalogSearchAndDetail() {
        Fixture f = fixture();
        ProductCatalogService catalog = new ProductCatalogService(f.jdbc(), "share-test");
        assertTrue(catalog.search("SHARE-STYLE").isEmpty());
        assertTrue(catalog.search("SHARE-SKU").isEmpty());
        assertTrue(catalog.catalog(null, null, 12).items().isEmpty());
        assertThrows(BusinessException.class, () -> catalog.getProduct(f.productId()));
        assertThrows(BusinessException.class, () -> catalog.getSku(f.skuId()));
        // The card landing page still shows name + image, nothing else.
        var landing = f.share().landing(f.principal(), f.shareCode());
        assertEquals("ENABLED", landing.status());
        assertEquals("未定价分享商品", landing.productName());
        assertEquals("https://img.example/cover.png", landing.imageUrl());
    }

    @Test
    void submitIsIdempotentAndDuplicateReturnsOriginal() {
        Fixture f = fixture();
        var first = submit(f, "88.50", "share-submit-key-1");
        assertFalse(first.duplicate());
        assertEquals("PENDING_REVIEW", first.order().status());
        assertEquals("TEMPORARY", first.order().codeStatus());
        var replay = submit(f, "88.50", "share-submit-key-1");
        assertTrue(replay.duplicate());
        assertEquals(first.order().id(), replay.order().id());
        var second = submit(f, "99.00", "share-submit-key-2");
        assertTrue(second.duplicate());
        assertEquals(first.order().id(), second.order().id());
        assertEquals(1, f.jdbc().queryForObject("SELECT COUNT(*) FROM share_order", Integer.class));
        // Amount format: no bound, but >0 and two decimals only.
        assertThrows(BusinessException.class, () -> submit(f, "0", "share-submit-key-3"));
        assertThrows(BusinessException.class, () -> submit(f, "1.234", "share-submit-key-4"));
    }

    @Test
    void raisedPriceNeedsConsumerConfirmationThenConvertsOnce() {
        Fixture f = fixture();
        long id = submit(f, "100.00", "share-raise-key-1").order().id();
        var reviewed = f.share().review(f.merchantId(), f.actorId(), id,
                new ShareOrderService.ReviewCommand("APPROVE", f.skuId(),
                        new BigDecimal("120.00"), new BigDecimal("10.00"), null));
        assertEquals("PRICE_CONFIRMING", reviewed.status());
        assertNull(reviewed.salesOrderId());
        var confirmed = f.share().confirmPrice(f.principal(), id);
        assertEquals("APPROVED", confirmed.status());
        assertNotNull(confirmed.salesOrderNo());
        assertEquals(new BigDecimal("130.00"), confirmed.payableAmount());
        // Converting again is impossible: state has moved on, one sales order.
        assertThrows(BusinessException.class, () -> f.share().confirmPrice(f.principal(), id));
        assertEquals(1, f.jdbc().queryForObject(
                "SELECT COUNT(*) FROM sales_order WHERE source='SHARE'", Integer.class));
        assertEquals(1L, f.jdbc().queryForObject(
                "SELECT reserved_qty FROM inventory WHERE merchant_id=? AND sku_id=?",
                Long.class, f.merchantId(), f.skuId()));
    }

    @Test
    void loweredPriceConvertsDirectlyAndPaymentFormalisesCode() {
        Fixture f = fixture();
        long id = submit(f, "100.00", "share-lower-key-1").order().id();
        var reviewed = f.share().review(f.merchantId(), f.actorId(), id,
                new ShareOrderService.ReviewCommand("APPROVE", f.skuId(),
                        new BigDecimal("90.00"), new BigDecimal("10.00"), "老客户优惠"));
        assertEquals("APPROVED", reviewed.status());
        assertEquals(new BigDecimal("100.00"), reviewed.payableAmount());
        paySalesOrder(f, reviewed.salesOrderId(), new BigDecimal("100.00"));
        assertEquals("PAID", shareStatus(f, id));
        assertEquals("FORMAL", codeStatus(f));
        assertEquals("KH900001", f.jdbc().queryForObject(
                "SELECT customer_no FROM customer WHERE id=?", String.class,
                f.principal().customerId()));
    }

    @Test
    void rejectVoidsTemporaryCodeAndResubmissionAllocatesFreshNumber() {
        Fixture f = fixture();
        long id = submit(f, "50.00", "share-reject-key-1").order().id();
        assertThrows(BusinessException.class, () -> f.share().review(
                f.merchantId(), f.actorId(), id,
                new ShareOrderService.ReviewCommand("REJECT", null, null, null, " ")));
        f.share().review(f.merchantId(), f.actorId(), id,
                new ShareOrderService.ReviewCommand("REJECT", null, null, null, "金额与商品不符"));
        assertEquals("REJECTED", shareStatus(f, id));
        assertEquals("VOIDED", codeStatus(f));
        var again = submit(f, "60.00", "share-reject-key-2");
        assertFalse(again.duplicate());
        assertEquals("TEMPORARY", again.order().codeStatus());
        assertNotEquals("KH900001", again.order().customerNo());
        assertEquals("KH900001", f.jdbc().queryForObject(
                "SELECT previous_customer_no FROM customer WHERE id=?", String.class,
                f.principal().customerId()));
    }

    @Test
    void unpaidExpiryExpiresShareOrderVoidsCodeAndReleasesStock() {
        Fixture f = fixture();
        long id = submit(f, "100.00", "share-expiry-key-1").order().id();
        var reviewed = f.share().review(f.merchantId(), f.actorId(), id,
                new ShareOrderService.ReviewCommand("APPROVE", f.skuId(),
                        new BigDecimal("100.00"), BigDecimal.ZERO, null));
        assertEquals("APPROVED", reviewed.status());
        // ck_sales_order_payment_deadline requires deadline > created_at,
        // so backdate both (same pattern as V40R4BusinessPressureTest).
        f.jdbc().update("""
                UPDATE sales_order
                SET created_at=DATE_SUB(NOW(3),INTERVAL 16 MINUTE),
                    payment_deadline_at=DATE_SUB(NOW(3),INTERVAL 1 MINUTE)
                WHERE id=?
                """, reviewed.salesOrderId());
        var tx = new TransactionTemplate(
                new DataSourceTransactionManager(f.jdbc().getDataSource()));
        Integer closed = tx.execute(s -> f.orders().closeExpiredOrders());
        assertEquals(1, closed);
        assertEquals("EXPIRED", shareStatus(f, id));
        assertEquals("VOIDED", codeStatus(f));
        assertEquals(0L, f.jdbc().queryForObject(
                "SELECT reserved_qty FROM inventory WHERE merchant_id=? AND sku_id=?",
                Long.class, f.merchantId(), f.skuId()));
    }

    @Test
    void approveRequiresSkuAndStockShortageRollsBackToPendingReview() {
        Fixture f = fixture();
        long id = submit(f, "100.00", "share-stock-key-1").order().id();
        assertThrows(BusinessException.class, () -> f.share().review(
                f.merchantId(), f.actorId(), id,
                new ShareOrderService.ReviewCommand("APPROVE", null,
                        new BigDecimal("100.00"), BigDecimal.ZERO, null)));
        f.jdbc().update("UPDATE inventory SET on_hand_qty=0 WHERE merchant_id=? AND sku_id=?",
                f.merchantId(), f.skuId());
        BusinessException e = assertThrows(BusinessException.class, () -> f.share().review(
                f.merchantId(), f.actorId(), id,
                new ShareOrderService.ReviewCommand("APPROVE", f.skuId(),
                        new BigDecimal("100.00"), BigDecimal.ZERO, null)));
        assertEquals("ORDER_STOCK_NOT_ENOUGH", e.getCode());
        assertEquals("PENDING_REVIEW", shareStatus(f, id));
        assertEquals(1, f.jdbc().queryForObject("""
                SELECT COUNT(*) FROM share_order_log
                WHERE share_order_id=? AND action='STOCK_SHORTAGE'
                """, Integer.class, id));
    }

    @Test
    void exportDedupReexportAndTrackingBackfill() {
        Fixture f = fixture();
        // Submitted 110 = approved 100 + freight 10, so the total is not
        // raised and review converts directly (a raised total would park
        // in PRICE_CONFIRMING with salesOrderId null).
        long id = submit(f, "110.00", "share-export-key-1").order().id();
        var reviewed = f.share().review(f.merchantId(), f.actorId(), id,
                new ShareOrderService.ReviewCommand("APPROVE", f.skuId(),
                        new BigDecimal("100.00"), new BigDecimal("10.00"), null));
        assertEquals("APPROVED", reviewed.status());
        assertNotNull(reviewed.salesOrderId());
        paySalesOrder(f, reviewed.salesOrderId(), new BigDecimal("110.00"));

        var pool = f.exports().pool(f.merchantId(), LocalDate.now(), "SHARE", false, 1, 20);
        assertEquals(1, pool.total());
        assertEquals(reviewed.salesOrderNo(), pool.items().get(0).orderNo());

        var xlsx = f.exports().export(f.merchantId(), f.actorId(),
                new OrderExportService.ExportCommand(LocalDate.now(), "SHARE", "XLSX", null, false));
        assertEquals(1, xlsx.orderCount());
        assertEquals('P', (char) xlsx.content()[0]);
        assertEquals('K', (char) xlsx.content()[1]);
        // Exported orders leave the pool; a plain re-export finds nothing.
        assertEquals(0, f.exports().pool(f.merchantId(), LocalDate.now(), "SHARE", false, 1, 20).total());
        assertThrows(BusinessException.class, () -> f.exports().export(
                f.merchantId(), f.actorId(),
                new OrderExportService.ExportCommand(LocalDate.now(), "SHARE", "CSV", null, false)));
        var csv = f.exports().export(f.merchantId(), f.actorId(),
                new OrderExportService.ExportCommand(LocalDate.now(), "SHARE", "CSV", null, true));
        String csvText = new String(csv.content(), StandardCharsets.UTF_8);
        assertTrue(csvText.contains("订单编号"));
        assertTrue(csvText.contains(reviewed.salesOrderNo()));
        assertTrue(csvText.contains("张三"));
        assertTrue(csvText.contains("13800138000"));
        assertEquals(2, f.exports().batches(f.merchantId(), 1, 20).total());

        // Backfill: one bad row does not roll back the good one; the carrier
        // is given by its Chinese Qianniu name.
        var result = f.exports().importTracking(f.merchantId(), f.actorId(), List.of(
                new OrderExportService.ImportRow("FH-NOT-EXIST", "中通快递", "ZT123456789"),
                new OrderExportService.ImportRow(reviewed.salesOrderNo(), "中通快递", "ZT987654321")));
        assertEquals(2, result.total());
        assertEquals(1, result.succeeded());
        assertEquals(1, result.failed());
        assertEquals("SHIPPED", f.jdbc().queryForObject(
                "SELECT order_status FROM sales_order WHERE id=?", String.class,
                reviewed.salesOrderId()));
        assertEquals("ZT987654321", f.jdbc().queryForObject(
                "SELECT tracking_no FROM shipping_task WHERE merchant_id=? AND order_id=?",
                String.class, f.merchantId(), reviewed.salesOrderId()));
        // Re-importing the same number is idempotent.
        var again = f.exports().importTracking(f.merchantId(), f.actorId(), List.of(
                new OrderExportService.ImportRow(reviewed.salesOrderNo(), "zhongtong", "ZT987654321")));
        assertEquals(1, again.succeeded());
    }
}
