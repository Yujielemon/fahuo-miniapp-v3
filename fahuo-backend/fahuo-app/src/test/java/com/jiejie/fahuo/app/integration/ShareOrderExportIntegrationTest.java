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
import com.jiejie.fahuo.app.wechat.WechatRefundGateway;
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
                           ShareOrderService share, SharePaymentService sharePayments,
                           OrderExportService exports,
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
        ShareOrderService share = new ShareOrderService(jdbc, manager, orders, logs,
                new WechatSubscribeMessageService(jdbc, "", "", java.util.Map.<String, String>of()));
        // V52 pay-first with mock payment (WeChat gateway disabled).
        SharePaymentService sharePayments = new SharePaymentService(jdbc,
                new WechatPayGateway() {
                    @Override public boolean isEnabled() { return false; }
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
                share, new WechatSubscribeMessageService(jdbc, "", "", java.util.Map.<String, String>of()),
                new ObjectMapper(), manager, "share-test", true);
        AdminOrderService adminOrders = new AdminOrderService(jdbc, manager, orders, logs);
        AdminShippingService shipping = new AdminShippingService(jdbc, manager, adminOrders);
        OrderExportService exports = new OrderExportService(jdbc, manager, shipping, logs);
        ConsumerPrincipal principal = new ConsumerPrincipal(customerId, merchantId, "分享测试客户");
        var link = share.createLink(merchantId, actorId,
                new ShareOrderService.LinkCommand(productId, null, null, null, null, false));
        assertEquals(12, link.shareCode().length());
        return new Fixture(jdbc, merchantId, actorId, productId, skuId, warehouseId,
                principal, share, sharePayments, exports, orders, link.shareCode());
    }

    private ShareOrderService.SubmitResult submit(Fixture f, String amount, String key) {
        return f.share().submit(f.principal(), new ShareOrderService.SubmitCommand(
                f.shareCode(), new BigDecimal(amount), f.skuId(), "请尽快发货", key, null, "MANUAL",
                "张三", "13800138000", "浙江省", "杭州市", "西湖区", "测试路1号", null));
    }

    /** V52: consumer prepays the entered amount (mock), entering review. */
    private void payShare(Fixture f, long shareOrderId) {
        var status = f.sharePayments().mockPaySuccess(f.principal(), shareOrderId);
        assertEquals("PENDING_REVIEW", status.status());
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
        assertEquals(59, f.jdbc().queryForObject(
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
        // Share-only variants are selectable through the link.
        var landing = f.share().landing(f.principal(), f.shareCode());
        assertEquals("ENABLED", landing.status());
        assertEquals(f.skuId(), landing.variants().getFirst().skuId());
        assertTrue(landing.variants().getFirst().available());
        assertNull(landing.existingOrder());
        assertEquals("未定价分享商品", landing.productName());
        assertEquals("https://img.example/cover.png", landing.imageUrl());
    }

    @Test
    void sameLinkAllowsNewOrdersAndRetriesAreIdempotent() {
        Fixture f = fixture();
        var first = submit(f, "88.50", "share-submit-key-1");
        assertFalse(first.duplicate());
        assertEquals("PENDING_PAYMENT", first.order().status());
        // Unpaid orders cannot be reviewed.
        assertThrows(BusinessException.class, () -> f.share().review(
                f.merchantId(), f.actorId(), first.order().id(),
                new ShareOrderService.ReviewCommand("APPROVE", f.skuId(),
                        new BigDecimal("88.50"), BigDecimal.ZERO, null)));
        assertEquals("黑色", first.order().requestedColor());
        assertEquals("M", first.order().requestedSize());
        assertEquals("TEMPORARY", first.order().codeStatus());
        var replay = submit(f, "88.50", "share-submit-key-1");
        assertTrue(replay.duplicate());
        assertEquals(first.order().id(), replay.order().id());
        var second = submit(f, "99.00", "share-submit-key-2");
        assertFalse(second.duplicate());
        assertNotEquals(first.order().id(), second.order().id());
        assertEquals(2, f.jdbc().queryForObject("SELECT COUNT(*) FROM share_order", Integer.class));
        // Amount format: no bound, but >0 and two decimals only.
        assertThrows(BusinessException.class, () -> submit(f, "0", "share-submit-key-3"));
        assertThrows(BusinessException.class, () -> submit(f, "1.234", "share-submit-key-4"));
    }

    @Test
    void sameLinkSameVariantTwoOrdersReserveTwoAndCancelReleasesOne() {
        Fixture f = fixture();
        // Same customer, same link, same variant, same amount: only the
        // idempotency key differs, so these are two independent orders.
        var first = submit(f, "50.00", "repeat-order-key-1");
        var second = submit(f, "50.00", "repeat-order-key-2");
        assertFalse(first.duplicate());
        assertFalse(second.duplicate());
        assertNotEquals(first.order().id(), second.order().id());
        assertEquals(2L, f.jdbc().queryForObject(
                "SELECT reserved_qty FROM inventory WHERE sku_id=?", Long.class, f.skuId()));
        assertNull(f.share().landing(f.principal(), f.shareCode()).existingOrder());
        assertEquals(2, f.share().mine(f.principal()).size());

        // Cancelling one releases exactly its unit; the other still pays.
        f.share().cancel(f.principal(), first.order().id());
        assertEquals("CANCELLED", shareStatus(f, first.order().id()));
        assertEquals(1L, f.jdbc().queryForObject(
                "SELECT reserved_qty FROM inventory WHERE sku_id=?", Long.class, f.skuId()));
        payShare(f, second.order().id());
        assertEquals("PENDING_REVIEW", shareStatus(f, second.order().id()));
        assertEquals(1L, f.jdbc().queryForObject(
                "SELECT reserved_qty FROM inventory WHERE sku_id=?", Long.class, f.skuId()));

        // One sellable unit left: the next order takes it, and the one
        // after that is out of stock - it must not return an earlier order.
        f.jdbc().update("UPDATE inventory SET on_hand_qty=2 WHERE sku_id=?", f.skuId());
        var third = submit(f, "50.00", "repeat-order-key-3");
        assertFalse(third.duplicate());
        assertEquals(2L, f.jdbc().queryForObject(
                "SELECT reserved_qty FROM inventory WHERE sku_id=?", Long.class, f.skuId()));
        var shortage = assertThrows(BusinessException.class,
                () -> submit(f, "50.00", "repeat-order-key-4"));
        assertEquals("ORDER_STOCK_NOT_ENOUGH", shortage.getCode());
        assertEquals(3, f.jdbc().queryForObject(
                "SELECT COUNT(*) FROM share_order", Integer.class));
    }

    @Test
    void sameLinkSeparatesCustomersAndTheirIdempotencyKeys() {
        Fixture f = fixture();
        long id = submit(f, "12.00", "same-link-key").order().id();
        f.jdbc().update("""
                INSERT INTO customer(merchant_id,customer_no,wx_openid,display_name,status)
                VALUES(?, 'KH900002', 'other-share-openid', '第二位客户', 1)
                """, f.merchantId());
        long otherId = f.jdbc().queryForObject("SELECT id FROM customer WHERE wx_openid='other-share-openid'", Long.class);
        var other = new ConsumerPrincipal(otherId, f.merchantId(), "第二位客户");
        assertNull(f.share().landing(other, f.shareCode()).existingOrder());
        var second = f.share().submit(other, new ShareOrderService.SubmitCommand(
                f.shareCode(), new BigDecimal("13.00"), f.skuId(), null, "same-link-key", null, "MANUAL",
                "李四", "13800138001", "浙江省", "杭州市", "西湖区", "测试路2号", null));
        assertFalse(second.duplicate());
        assertNotEquals(id, second.order().id());
        assertNull(f.share().landing(f.principal(), f.shareCode()).existingOrder());
        assertEquals(id, f.share().mine(f.principal()).getFirst().id());
        assertNull(f.share().landing(other, f.shareCode()).existingOrder());
        assertEquals(second.order().id(), f.share().mine(other).getFirst().id());
        assertThrows(BusinessException.class, () -> f.share().cancel(other, id));
    }

    @Test
    void consumerDetailFindsOrderBeyondMineLimitAndHidesOthers() {
        Fixture f = fixture();
        long linkId = f.jdbc().queryForObject(
                "SELECT id FROM share_link WHERE share_code=?", Long.class, f.shareCode());
        // 51 historical orders: mine() (latest 50) no longer contains the
        // first one, but detail by id must still find it (P2-3).
        long firstId = -1;
        for (int i = 1; i <= 51; i++) {
            f.jdbc().update("""
                    INSERT INTO share_order
                        (merchant_id, share_link_id, customer_id, product_id, sku_id,
                         quantity, requested_color, requested_size, amount_input,
                         address_source, address_snapshot, status, idempotency_key)
                    VALUES (?,?,?,?,?,1,'黑色','M',10.00,'MANUAL',
                            CAST('{"recipientName":"张三"}' AS JSON),'CANCELLED',?)
                    """, f.merchantId(), linkId, f.principal().customerId(),
                    f.productId(), f.skuId(), "detail-history-" + i);
            if (i == 1) firstId = f.jdbc().queryForObject(
                    "SELECT id FROM share_order WHERE idempotency_key='detail-history-1'",
                    Long.class);
        }
        var mine = f.share().mine(f.principal());
        assertEquals(50, mine.size());
        long first = firstId;
        assertTrue(mine.stream().noneMatch(o -> o.id() == first));
        assertEquals(first, f.share().detailForConsumer(f.principal(), first).id());

        // Someone else's order and a missing id are the same 404.
        f.jdbc().update("""
                INSERT INTO customer(merchant_id,customer_no,wx_openid,display_name,status)
                VALUES(?, 'KH900003', 'detail-other-openid', '第三位客户', 1)
                """, f.merchantId());
        long otherId = f.jdbc().queryForObject(
                "SELECT id FROM customer WHERE wx_openid='detail-other-openid'", Long.class);
        var other = new ConsumerPrincipal(otherId, f.merchantId(), "第三位客户");
        var notMine = assertThrows(BusinessException.class,
                () -> f.share().detailForConsumer(other, first));
        assertEquals("SHARE_ORDER_NOT_FOUND", notMine.getCode());
        assertEquals(404, notMine.getHttpStatus());
        var missing = assertThrows(BusinessException.class,
                () -> f.share().detailForConsumer(f.principal(), first + 100000));
        assertEquals("SHARE_ORDER_NOT_FOUND", missing.getCode());
        assertEquals(404, missing.getHttpStatus());
    }

    @Test
    void idempotencyKeyReuseWithDifferentRequestConflicts() {
        Fixture f = fixture();
        var first = submit(f, "88.50", "replay-conflict-key");
        assertFalse(first.duplicate());
        // Exact replay still returns the original.
        var replay = submit(f, "88.50", "replay-conflict-key");
        assertTrue(replay.duplicate());
        assertEquals(first.order().id(), replay.order().id());

        // Same key against another link (P2-5: the key is not scoped by
        // share_code, so this must conflict, not create a second order).
        var otherLink = f.share().createLink(f.merchantId(), f.actorId(),
                new ShareOrderService.LinkCommand(f.productId(), null, null, null, null, false));
        var crossLink = assertThrows(BusinessException.class, () -> f.share().submit(
                f.principal(), new ShareOrderService.SubmitCommand(
                        otherLink.shareCode(), new BigDecimal("88.50"), f.skuId(), "请尽快发货",
                        "replay-conflict-key", null, "MANUAL",
                        "张三", "13800138000", "浙江省", "杭州市", "西湖区", "测试路1号", null)));
        assertEquals("SHARE_ORDER_REQUEST_CONFLICT", crossLink.getCode());
        assertEquals(409, crossLink.getHttpStatus());

        // Same key, same link, different amount / remark / address / SKU.
        var diffAmount = assertThrows(BusinessException.class,
                () -> submit(f, "99.00", "replay-conflict-key"));
        assertEquals("SHARE_ORDER_REQUEST_CONFLICT", diffAmount.getCode());
        assertEquals(409, diffAmount.getHttpStatus());
        assertEquals("SHARE_ORDER_REQUEST_CONFLICT", assertThrows(BusinessException.class,
                () -> f.share().submit(f.principal(), new ShareOrderService.SubmitCommand(
                        f.shareCode(), new BigDecimal("88.50"), f.skuId(), "换个备注",
                        "replay-conflict-key", null, "MANUAL",
                        "张三", "13800138000", "浙江省", "杭州市", "西湖区", "测试路1号", null)))
                .getCode());
        assertEquals("SHARE_ORDER_REQUEST_CONFLICT", assertThrows(BusinessException.class,
                () -> f.share().submit(f.principal(), new ShareOrderService.SubmitCommand(
                        f.shareCode(), new BigDecimal("88.50"), f.skuId(), "请尽快发货",
                        "replay-conflict-key", null, "MANUAL",
                        "张三", "13800138000", "浙江省", "杭州市", "西湖区", "测试路2号", null)))
                .getCode());
        f.jdbc().update("""
                INSERT INTO product_sku(merchant_id,product_id,sku_code,color_name,size_name,status)
                VALUES(?, ?, 'SHARE-SKU-2', '白色', 'L', 1)
                """, f.merchantId(), f.productId());
        long sku2 = f.jdbc().queryForObject(
                "SELECT id FROM product_sku WHERE sku_code='SHARE-SKU-2'", Long.class);
        assertEquals("SHARE_ORDER_REQUEST_CONFLICT", assertThrows(BusinessException.class,
                () -> f.share().submit(f.principal(), new ShareOrderService.SubmitCommand(
                        f.shareCode(), new BigDecimal("88.50"), sku2, "请尽快发货",
                        "replay-conflict-key", null, "MANUAL",
                        "张三", "13800138000", "浙江省", "杭州市", "西湖区", "测试路1号", null)))
                .getCode());
        assertEquals(1, f.jdbc().queryForObject(
                "SELECT COUNT(*) FROM share_order", Integer.class));
    }

    @Test
    void checksSelectedStockAtSubmissionAndPayment() {
        Fixture f = fixture();
        f.jdbc().update("UPDATE inventory SET on_hand_qty=0 WHERE sku_id=?", f.skuId());
        assertFalse(f.share().landing(f.principal(), f.shareCode()).variants().getFirst().available());
        assertThrows(BusinessException.class, () -> submit(f, "12.00", "no-stock-1"));
        f.jdbc().update("UPDATE inventory SET on_hand_qty=1 WHERE sku_id=?", f.skuId());
        long id = submit(f, "12.00", "has-stock-1").order().id();
        // V54: submission reserved the only unit, so sellable quantity is
        // now zero for everyone else but payment for this order proceeds.
        assertEquals(1L, f.jdbc().queryForObject(
                "SELECT reserved_qty FROM inventory WHERE sku_id=?", Long.class, f.skuId()));
        assertFalse(f.share().landing(f.principal(), f.shareCode()).variants().getFirst().available());
        payShare(f, id);
        assertEquals("PENDING_REVIEW", shareStatus(f, id));
    }

    @Test
    void openPaymentBlocksAnotherAttemptAndLocalCancellation() {
        Fixture f = fixture();
        long id = submit(f, "12.00", "open-test-key").order().id();
        f.jdbc().update("""
                INSERT INTO share_payment_transaction
                (merchant_id,share_order_id,customer_id,purpose,attempt_no,out_trade_no,amount,status)
                VALUES(?,?,?,'INITIAL',1,'pending-test',12.00,'CREATING')
                """, f.merchantId(), id, f.principal().customerId());
        assertThrows(BusinessException.class, () -> f.sharePayments().mockPaySuccess(f.principal(), id));
        assertThrows(BusinessException.class, () -> f.share().cancel(f.principal(), id));
        assertEquals("PENDING_PAYMENT", shareStatus(f, id));
    }

    @Test
    void interruptedConversionReturnsUnavailableVariantToReview() {
        Fixture f = fixture();
        long id = submit(f, "10.00", "recover-key-1").order().id();
        payShare(f, id);
        var increase = new ShareOrderService.ReviewCommand("APPROVE", f.skuId(),
                new BigDecimal("12.00"), BigDecimal.ZERO, "核价补差");
        f.share().review(f.merchantId(), f.actorId(), id, increase);
        f.share().confirmPrice(f.principal(), id);
        f.jdbc().update("""
                UPDATE share_order SET paid_amount=12.00, payment_deadline_at=NULL,
                    updated_at=DATE_SUB(NOW(3), INTERVAL 2 MINUTE) WHERE id=?
                """, id);
        f.jdbc().update("UPDATE product_sku SET status=0 WHERE id=?", f.skuId());
        f.sharePayments().retryPaidConversions();
        assertEquals("PENDING_REVIEW", shareStatus(f, id));
        assertFalse(f.sharePayments().paymentStatus(f.principal(), id).canPay());
    }

    @Test
    void raisedPriceNeedsConsumerConfirmationThenConvertsOnce() {
        Fixture f = fixture();
        long id = submit(f, "100.00", "share-raise-key-1").order().id();
        payShare(f, id);
        var reviewed = f.share().review(f.merchantId(), f.actorId(), id,
                new ShareOrderService.ReviewCommand("APPROVE", f.skuId(),
                        new BigDecimal("120.00"), new BigDecimal("10.00"), "补差及运费"));
        assertEquals("PRICE_CONFIRMING", reviewed.status());
        assertNull(reviewed.salesOrderId());
        var confirmed = f.share().confirmPrice(f.principal(), id);
        assertEquals("PRICE_CONFIRMING", confirmed.status());
        assertEquals(new BigDecimal("130.00"), confirmed.payableAmount());
        assertEquals(new BigDecimal("100.00"), confirmed.paidAmount());
        // Paying the 30.00 difference converts to a PAID sales order once.
        var paid = f.sharePayments().mockPaySuccess(f.principal(), id);
        assertEquals("PAID", paid.status());
        assertEquals(new BigDecimal("130.00"), paid.paidAmount());
        assertThrows(BusinessException.class, () -> f.share().confirmPrice(f.principal(), id));
        assertEquals(1, f.jdbc().queryForObject(
                "SELECT COUNT(*) FROM sales_order WHERE source='SHARE' AND order_status='PAID'",
                Integer.class));
        assertEquals(9L, f.jdbc().queryForObject(
                "SELECT on_hand_qty FROM inventory WHERE merchant_id=? AND sku_id=?",
                Long.class, f.merchantId(), f.skuId()));
        assertEquals(0L, f.jdbc().queryForObject(
                "SELECT reserved_qty FROM inventory WHERE merchant_id=? AND sku_id=?",
                Long.class, f.merchantId(), f.skuId()));
    }

    @Test
    void loweredPriceConvertsPaidAndRefundsDifference() {
        Fixture f = fixture();
        long id = submit(f, "100.00", "share-lower-key-1").order().id();
        payShare(f, id);
        assertEquals("FORMAL", codeStatus(f));
        var reviewed = f.share().review(f.merchantId(), f.actorId(), id,
                new ShareOrderService.ReviewCommand("APPROVE", f.skuId(),
                        new BigDecimal("80.00"), new BigDecimal("10.00"), "老客户优惠"));
        assertEquals("PAID", reviewed.status());
        assertEquals(new BigDecimal("90.00"), reviewed.payableAmount());
        assertEquals(new BigDecimal("90.00"), f.jdbc().queryForObject(
                "SELECT paid_amount FROM sales_order WHERE id=?", BigDecimal.class,
                reviewed.salesOrderId()));
        // The 10.00 difference is queued and (mock) refunded.
        assertEquals(1, f.sharePayments().executePendingRefunds());
        assertEquals("SUCCESS", f.jdbc().queryForObject(
                "SELECT status FROM share_payment_refund WHERE share_order_id=?",
                String.class, id));
        var mine = f.share().mine(f.principal()).get(0);
        assertEquals(new BigDecimal("10.00"), mine.refundAmount());
        assertEquals("SUCCESS", mine.refundStatus());
        var adminView = f.share().detail(f.merchantId(), id);
        assertEquals("黑色", adminView.requestedColor());
        assertEquals("SUCCESS", adminView.refundStatus());
        assertEquals("PAID", shareStatus(f, id));
        assertEquals("FORMAL", codeStatus(f));
        assertEquals("KH900001", f.jdbc().queryForObject(
                "SELECT customer_no FROM customer WHERE id=?", String.class,
                f.principal().customerId()));
    }

    @Test
    void rejectRefundsPrepaymentAndCodeStaysFormal() {
        Fixture f = fixture();
        long id = submit(f, "50.00", "share-reject-key-1").order().id();
        payShare(f, id);
        assertThrows(BusinessException.class, () -> f.share().review(
                f.merchantId(), f.actorId(), id,
                new ShareOrderService.ReviewCommand("REJECT", null, null, null, " ")));
        f.share().review(f.merchantId(), f.actorId(), id,
                new ShareOrderService.ReviewCommand("REJECT", null, null, null, "金额与商品不符"));
        assertEquals("REJECTED", shareStatus(f, id));
        // Template unconfigured: pushes are logged once each, never error.
        assertEquals(1, f.jdbc().queryForObject(
                "SELECT COUNT(*) FROM share_order_log WHERE merchant_id=? AND share_order_id=? AND action='SUBSCRIBE_NOTIFY' AND detail LIKE '[REJECTED:%'",
                Integer.class, f.merchantId(), id));
        assertEquals(1, f.jdbc().queryForObject(
                "SELECT COUNT(*) FROM share_order_log WHERE merchant_id=? AND share_order_id=? AND action='SUBSCRIBE_NOTIFY' AND detail LIKE '[PAID:%'",
                Integer.class, f.merchantId(), id));
        assertEquals(1, f.sharePayments().executePendingRefunds());
        assertEquals(1, f.jdbc().queryForObject(
                "SELECT COUNT(*) FROM share_order_log WHERE merchant_id=? AND share_order_id=? AND action='SUBSCRIBE_NOTIFY' AND detail LIKE '[REFUND:%'",
                Integer.class, f.merchantId(), id));
        assertEquals(new BigDecimal("50.00"), f.jdbc().queryForObject(
                "SELECT amount FROM share_payment_refund WHERE share_order_id=? AND status='SUCCESS'",
                BigDecimal.class, id));
        // Payment already formalised the number; rejection does not void it.
        assertEquals("FORMAL", codeStatus(f));
        var again = submit(f, "60.00", "share-reject-key-2");
        assertFalse(again.duplicate());
        assertEquals("PENDING_PAYMENT", again.order().status());
        assertEquals("KH900001", again.order().customerNo());
    }

    @Test
    void unpaidExpiryExpiresShareOrderAndVoidsCode() {
        Fixture f = fixture();
        long id = submit(f, "100.00", "share-expiry-key-1").order().id();
        f.jdbc().update("""
                UPDATE share_order
                SET payment_deadline_at=DATE_SUB(NOW(3),INTERVAL 1 MINUTE) WHERE id=?
                """, id);
        assertEquals(1, f.sharePayments().expireOverdueSharePayments());
        assertEquals("EXPIRED", shareStatus(f, id));
        assertEquals("VOIDED", codeStatus(f));
        // Resubmission allocates a fresh temporary number.
        var again = submit(f, "100.00", "share-expiry-key-2");
        assertFalse(again.duplicate());
        assertNotEquals("KH900001", again.order().customerNo());
    }

    @Test
    void approveRequiresSkuAndStockShortageRollsBackToPendingReview() {
        Fixture f = fixture();
        long id = submit(f, "100.00", "share-stock-key-1").order().id();
        payShare(f, id);
        assertThrows(BusinessException.class, () -> f.share().review(
                f.merchantId(), f.actorId(), id,
                new ShareOrderService.ReviewCommand("APPROVE", null,
                        new BigDecimal("100.00"), BigDecimal.ZERO, null)));
        // Simulate a historical order with no reservation and no stock:
        // review must still roll back to PENDING_REVIEW with a todo.
        f.jdbc().update("DELETE FROM share_order_reservation WHERE share_order_id=?", id);
        f.jdbc().update("UPDATE inventory SET on_hand_qty=0, reserved_qty=0 WHERE merchant_id=? AND sku_id=?",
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
        // Prepaid 110 = approved 100 + freight 10, review converts to a
        // PAID sales order that enters the export pool.
        long id = submit(f, "110.00", "share-export-key-1").order().id();
        payShare(f, id);
        var reviewed = f.share().review(f.merchantId(), f.actorId(), id,
                new ShareOrderService.ReviewCommand("APPROVE", f.skuId(),
                        new BigDecimal("100.00"), new BigDecimal("10.00"), null));
        assertEquals("PAID", reviewed.status());
        assertNotNull(reviewed.salesOrderId());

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
