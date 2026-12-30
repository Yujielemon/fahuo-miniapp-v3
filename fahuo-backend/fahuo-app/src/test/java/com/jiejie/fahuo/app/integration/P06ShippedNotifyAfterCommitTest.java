package com.jiejie.fahuo.app.integration;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jiejie.fahuo.app.service.AdminOrderService;
import com.jiejie.fahuo.app.service.AdminShippingService;
import com.jiejie.fahuo.app.service.ConsumerAddressService;
import com.jiejie.fahuo.app.service.ConsumerOrderService;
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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * P0-6: the shipped subscribe-message must wait for the outermost
 * transaction to commit. shipExternalImport runs ship() inside its own
 * transaction and still writes the EXTERNAL_IMPORT event afterwards, so
 * notifying right after ship()'s inner tx.execute could announce a
 * shipment that a later outer rollback erases.
 *
 * The sender is a recording fake; at send time it re-reads the order
 * through a separate database connection, which only sees committed
 * rows. No real WeChat call is made.
 */
@Testcontainers
class P06ShippedNotifyAfterCommitTest {
    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.4")
            .withDatabaseName("fahuo_test").withUsername("test").withPassword("test")
            .withEnv("MYSQL_ROOT_HOST", "%");

    /** Recording sender; snapshots what another connection can see. */
    static final class RecordingNotify extends WechatSubscribeMessageService {
        private final JdbcTemplate otherConnection;
        final List<String> sentOrderNos = new ArrayList<>();
        final List<String> visibleAtSend = new ArrayList<>();
        boolean fail;

        RecordingNotify(JdbcTemplate jdbc, JdbcTemplate otherConnection) {
            super(jdbc, "", "", Map.of());
            this.otherConnection = otherConnection;
        }

        @Override
        public void notifyShipped(long merchantId, String orderNo, String carrier, String tracking) {
            sentOrderNos.add(orderNo);
            // Separate connection: uncommitted shipment rows are invisible.
            String status = otherConnection.query(
                    "SELECT order_status FROM sales_order WHERE merchant_id=? AND order_no=?",
                    r -> r.next() ? r.getString(1) : "MISSING", merchantId, orderNo);
            Integer importEvents = otherConnection.queryForObject("""
                    SELECT COUNT(*) FROM shipping_event e
                    JOIN shipping_task t ON t.merchant_id=e.merchant_id AND t.id=e.task_id
                    JOIN sales_order o ON o.merchant_id=t.merchant_id AND o.id=t.order_id
                    WHERE o.merchant_id=? AND o.order_no=? AND e.action='EXTERNAL_IMPORT'
                    """, Integer.class, merchantId, orderNo);
            visibleAtSend.add(status + "/importEvents=" + importEvents);
            if (fail) throw new IllegalStateException("simulated subscribe send failure");
        }
    }

    private record Fixture(JdbcTemplate jdbc, JdbcTemplate other, long merchantId, long actorId,
                           long skuId, ConsumerPrincipal principal, ShareOrderService share,
                           SharePaymentService sharePayments, AdminShippingService shipping,
                           OrderExportService exports, RecordingNotify recorder,
                           DataSourceTransactionManager manager, String shareCode) {}

    private Fixture fixture() {
        JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(
                MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword()));
        JdbcTemplate other = new JdbcTemplate(new DriverManagerDataSource(
                MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword()));
        Flyway.configure().dataSource(jdbc.getDataSource())
                .locations("classpath:db/migration").cleanDisabled(false).load().clean();
        Flyway.configure().dataSource(jdbc.getDataSource())
                .locations("classpath:db/migration").load().migrate();

        jdbc.update("INSERT INTO sys_merchant(merchant_code,merchant_name) VALUES('p06-test','P06测试商家')");
        long merchantId = jdbc.queryForObject(
                "SELECT id FROM sys_merchant WHERE merchant_code='p06-test'", Long.class);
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
                VALUES(?, 'KH900006', 'p06-test-openid', 'P06测试客户', 1)
                """, merchantId);
        long customerId = jdbc.queryForObject(
                "SELECT id FROM customer WHERE merchant_id=? AND wx_openid='p06-test-openid'",
                Long.class, merchantId);
        jdbc.update("""
                INSERT INTO product(merchant_id,style_code,product_name,cover_image_url,status,deleted,base_price,visibility)
                VALUES(?, 'P06-STYLE', 'P06分享商品', 'https://img.example/cover.png', 1, 0, 0.00, 'SHARE_ONLY')
                """, merchantId);
        long productId = jdbc.queryForObject(
                "SELECT id FROM product WHERE merchant_id=? AND style_code='P06-STYLE'",
                Long.class, merchantId);
        jdbc.update("""
                INSERT INTO product_sku(merchant_id,product_id,sku_code,color_name,size_name,status)
                VALUES(?, ?, 'P06-SKU', '黑色', 'M', 1)
                """, merchantId, productId);
        long skuId = jdbc.queryForObject(
                "SELECT id FROM product_sku WHERE merchant_id=? AND sku_code='P06-SKU'",
                Long.class, merchantId);
        jdbc.update("""
                INSERT INTO warehouse(merchant_id,warehouse_code,warehouse_name,status,is_default,sort_order)
                VALUES(?, 'P06-WH', 'P06测试仓', 1, 1, 0)
                """, merchantId);
        long warehouseId = jdbc.queryForObject(
                "SELECT id FROM warehouse WHERE merchant_id=? AND warehouse_code='P06-WH'",
                Long.class, merchantId);
        jdbc.update("INSERT INTO inventory(merchant_id,warehouse_id,sku_id,on_hand_qty,reserved_qty) VALUES(?,?,?,10,0)",
                merchantId, warehouseId, skuId);
        jdbc.update("INSERT INTO merchant_shipping_config(merchant_id,flat_shipping_fee,status) VALUES(?,0.00,1)",
                merchantId);

        var manager = new DataSourceTransactionManager(jdbc.getDataSource());
        ConsumerAddressService addresses = new ConsumerAddressService(jdbc, "p06-test");
        ConsumerOrderService orders = new ConsumerOrderService(jdbc,
                new ConsumerPriceQuoteService(jdbc, new SchemeEPricingService(jdbc), "p06-test"),
                addresses, "p06-test");
        OperationLogService logs = new OperationLogService(jdbc);
        var silentNotify = new WechatSubscribeMessageService(jdbc, "", "", Map.of());
        ShareOrderService share = new ShareOrderService(jdbc, manager, orders, logs, silentNotify);
        SharePaymentService sharePayments = new SharePaymentService(jdbc,
                new WechatPayGateway() {
                    @Override public boolean isEnabled() { return false; }
                    @Override public String appId() { return "wx-p06-test"; }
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
                share, silentNotify, new ObjectMapper(), manager, "p06-test", true);
        AdminOrderService adminOrders = new AdminOrderService(jdbc, manager, orders, logs);
        RecordingNotify recorder = new RecordingNotify(jdbc, other);
        AdminShippingService shipping = new AdminShippingService(
                jdbc, manager, adminOrders, null, null, recorder);
        OrderExportService exports = new OrderExportService(jdbc, manager, shipping, logs);
        ConsumerPrincipal principal = new ConsumerPrincipal(customerId, merchantId, "P06测试客户");
        var link = share.createLink(merchantId, actorId,
                new ShareOrderService.LinkCommand(productId, null, null, null, null, false));
        return new Fixture(jdbc, other, merchantId, actorId, skuId, principal, share,
                sharePayments, shipping, exports, recorder, manager, link.shareCode());
    }

    /** Prepaid share order approved into a PAID sales order; returns orderNo. */
    private String paidOrder(Fixture f, String key) {
        long shareOrderId = f.share().submit(f.principal(), new ShareOrderService.SubmitCommand(
                f.shareCode(), new BigDecimal("110.00"), f.skuId(), "请尽快发货", key, null, "MANUAL",
                "张三", "13800138000", "浙江省", "杭州市", "西湖区", "测试路1号", null)).order().id();
        assertEquals("PENDING_REVIEW",
                f.sharePayments().mockPaySuccess(f.principal(), shareOrderId).status());
        var reviewed = f.share().review(f.merchantId(), f.actorId(), shareOrderId,
                new ShareOrderService.ReviewCommand("APPROVE", f.skuId(),
                        new BigDecimal("100.00"), new BigDecimal("10.00"), null));
        assertEquals("PAID", reviewed.status());
        assertNotNull(reviewed.salesOrderNo());
        return reviewed.salesOrderNo();
    }

    private void createAndPack(Fixture f, String orderNo) {
        f.shipping().create(f.merchantId(), orderNo, f.actorId());
        var checks = f.jdbc().query("""
                SELECT i.id,i.quantity FROM sales_order_item i
                JOIN sales_order o ON o.merchant_id=i.merchant_id AND o.id=i.order_id
                WHERE o.merchant_id=? AND o.order_no=? ORDER BY i.id
                """, (r, n) -> new AdminShippingService.CheckItem(r.getLong(1), r.getInt(2)),
                f.merchantId(), orderNo);
        f.shipping().pack(f.merchantId(), orderNo, f.actorId(), checks);
    }

    @Test
    void normalShipAndBatchNotifyOnceAfterCommitAndRepeatDoesNotResend() {
        Fixture f = fixture();
        String orderNo = paidOrder(f, "p06-normal-key-1");
        createAndPack(f, orderNo);
        var shipped = f.shipping().ship(f.merchantId(), orderNo, f.actorId(),
                new AdminShippingService.ShipCommand("zhongtong", "ZT100000001"));
        assertEquals("SHIPPED", shipped.taskStatus());
        // No outer transaction: still notified exactly once, and the other
        // connection already saw the committed shipment at send time.
        assertEquals(List.of(orderNo), f.recorder().sentOrderNos);
        assertEquals(List.of("SHIPPED/importEvents=0"), f.recorder().visibleAtSend);

        // Idempotent repeat of the same shipment: no second notice.
        f.shipping().ship(f.merchantId(), orderNo, f.actorId(),
                new AdminShippingService.ShipCommand("zhongtong", "ZT100000001"));
        assertEquals(1, f.recorder().sentOrderNos.size());

        // Batch entry point goes through ship() per order.
        String batchOrderNo = paidOrder(f, "p06-batch-key-1");
        createAndPack(f, batchOrderNo);
        var results = f.shipping().batch(f.merchantId(), f.actorId(), List.of(
                new AdminShippingService.BatchItem(batchOrderNo, "zhongtong", "ZT100000002")));
        assertTrue(results.get(0).success());
        assertEquals(List.of(orderNo, batchOrderNo), f.recorder().sentOrderNos);
        assertEquals("SHIPPED/importEvents=0", f.recorder().visibleAtSend.get(1));
    }

    @Test
    void externalImportWaitsForOutermostCommitAndRollbackSendsNothing() {
        Fixture f = fixture();

        // Plain external import: its own transaction is the outermost one.
        String imported = paidOrder(f, "p06-import-key-1");
        var result = f.exports().importTracking(f.merchantId(), f.actorId(), List.of(
                new OrderExportService.ImportRow(imported, "中通快递", "ZT200000001")));
        assertEquals(1, result.succeeded());
        assertEquals(List.of(imported), f.recorder().sentOrderNos);
        // At send time the EXTERNAL_IMPORT event (written after ship()
        // inside the import transaction) must already be committed.
        assertEquals(List.of("SHIPPED/importEvents=1"), f.recorder().visibleAtSend);

        // Repeat import of the same number: idempotent, no second notice.
        var again = f.exports().importTracking(f.merchantId(), f.actorId(), List.of(
                new OrderExportService.ImportRow(imported, "zhongtong", "ZT200000001")));
        assertEquals(1, again.succeeded());
        assertEquals(1, f.recorder().sentOrderNos.size());

        // Import nested in a caller transaction: nothing is sent before
        // the outermost commit, exactly one notice after it.
        String nested = paidOrder(f, "p06-import-key-2");
        TransactionTemplate outer = new TransactionTemplate(f.manager());
        outer.executeWithoutResult(s -> {
            f.shipping().shipExternalImport(f.merchantId(), nested, f.actorId(),
                    new AdminShippingService.ShipCommand("zhongtong", "ZT200000002"));
            assertEquals(1, f.recorder().sentOrderNos.size(),
                    "no notice before the outermost commit");
        });
        assertEquals(List.of(imported, nested), f.recorder().sentOrderNos);
        assertEquals("SHIPPED/importEvents=1", f.recorder().visibleAtSend.get(1));

        // Outermost rollback: the shipment is erased and no notice was sent.
        String rolledBack = paidOrder(f, "p06-import-key-3");
        outer.executeWithoutResult(s -> {
            f.shipping().shipExternalImport(f.merchantId(), rolledBack, f.actorId(),
                    new AdminShippingService.ShipCommand("zhongtong", "ZT200000003"));
            assertEquals(2, f.recorder().sentOrderNos.size(),
                    "no notice before the outermost commit");
            s.setRollbackOnly();
        });
        assertEquals(2, f.recorder().sentOrderNos.size(), "rollback must not notify");
        assertEquals("PAID", f.other().queryForObject(
                "SELECT order_status FROM sales_order WHERE merchant_id=? AND order_no=?",
                String.class, f.merchantId(), rolledBack));
        assertEquals(0, f.other().queryForObject("""
                SELECT COUNT(*) FROM shipping_task t
                JOIN sales_order o ON o.merchant_id=t.merchant_id AND o.id=t.order_id
                WHERE o.merchant_id=? AND o.order_no=?
                """, Integer.class, f.merchantId(), rolledBack));

        // After the rollback the same import can be retried and notifies once.
        f.shipping().shipExternalImport(f.merchantId(), rolledBack, f.actorId(),
                new AdminShippingService.ShipCommand("zhongtong", "ZT200000003"));
        assertEquals(3, f.recorder().sentOrderNos.size());
        assertEquals("SHIPPED/importEvents=1", f.recorder().visibleAtSend.get(2));
    }

    @Test
    void notifyFailureKeepsShipmentAndRealServiceLogPersistsAfterCommit() {
        Fixture f = fixture();

        // Sender throws: the committed shipment and import result stand.
        String orderNo = paidOrder(f, "p06-fail-key-1");
        f.recorder().fail = true;
        var shipped = f.shipping().shipExternalImport(f.merchantId(), orderNo, f.actorId(),
                new AdminShippingService.ShipCommand("zhongtong", "ZT300000001"));
        assertEquals("SHIPPED", shipped.taskStatus());
        assertEquals(1, f.recorder().sentOrderNos.size());
        assertEquals("SHIPPED", f.other().queryForObject(
                "SELECT order_status FROM sales_order WHERE merchant_id=? AND order_no=?",
                String.class, f.merchantId(), orderNo));
        assertEquals(1, f.other().queryForObject("""
                SELECT COUNT(*) FROM shipping_event e
                JOIN shipping_task t ON t.merchant_id=e.merchant_id AND t.id=e.task_id
                JOIN sales_order o ON o.merchant_id=t.merchant_id AND o.id=t.order_id
                WHERE o.merchant_id=? AND o.order_no=? AND e.action='EXTERNAL_IMPORT'
                """, Integer.class, f.merchantId(), orderNo));

        // Real service with no template configured: the dedupe/failure log
        // row written from the after-commit callback must persist (its own
        // transaction), and a repeat import must not add a second row.
        String logged = paidOrder(f, "p06-fail-key-2");
        var realNotify = new WechatSubscribeMessageService(f.jdbc(), "", "", Map.of());
        var adminOrders = new AdminOrderService(f.jdbc(), f.manager(),
                new ConsumerOrderService(f.jdbc(),
                        new ConsumerPriceQuoteService(f.jdbc(),
                                new SchemeEPricingService(f.jdbc()), "p06-test"),
                        new ConsumerAddressService(f.jdbc(), "p06-test"), "p06-test"),
                new OperationLogService(f.jdbc()));
        var shippingWithRealNotify = new AdminShippingService(
                f.jdbc(), f.manager(), adminOrders, null, null, realNotify);
        shippingWithRealNotify.shipExternalImport(f.merchantId(), logged, f.actorId(),
                new AdminShippingService.ShipCommand("zhongtong", "ZT300000002"));
        String logDetail = f.other().queryForObject("""
                SELECT detail FROM share_order_log
                WHERE merchant_id=? AND action='SUBSCRIBE_NOTIFY' AND detail LIKE ?
                """, String.class, f.merchantId(), "[SHIPPED:" + logged + "]%");
        assertTrue(logDetail.contains("未推送"), logDetail);
        shippingWithRealNotify.shipExternalImport(f.merchantId(), logged, f.actorId(),
                new AdminShippingService.ShipCommand("zhongtong", "ZT300000002"));
        assertEquals(1, f.other().queryForObject("""
                SELECT COUNT(*) FROM share_order_log
                WHERE merchant_id=? AND action='SUBSCRIBE_NOTIFY' AND detail LIKE ?
                """, Integer.class, f.merchantId(), "[SHIPPED:" + logged + "]%"));
    }
}
