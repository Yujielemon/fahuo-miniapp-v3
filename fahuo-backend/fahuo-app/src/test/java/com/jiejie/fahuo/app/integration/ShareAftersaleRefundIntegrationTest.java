package com.jiejie.fahuo.app.integration;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jiejie.fahuo.app.service.AdminAftersaleService;
import com.jiejie.fahuo.app.service.AdminRefundRestockService;
import com.jiejie.fahuo.app.service.AdminRefundService;
import com.jiejie.fahuo.app.service.AdminWarehouseService;
import com.jiejie.fahuo.app.service.AdminSystemService;
import com.jiejie.fahuo.app.service.ConsumerAddressService;
import com.jiejie.fahuo.app.service.ConsumerOrderService;
import com.jiejie.fahuo.app.service.PaymentExceptionService;
import com.jiejie.fahuo.app.service.ShareOrderService;
import com.jiejie.fahuo.app.service.SharePaymentService;
import com.jiejie.fahuo.app.service.WechatSubscribeMessageService;
import com.jiejie.fahuo.app.wechat.WechatPayGateway;
import com.jiejie.fahuo.app.wechat.WechatRefundGateway;
import com.jiejie.fahuo.auth.model.ConsumerPrincipal;
import com.jiejie.fahuo.auth.model.StaffPrincipal;
import com.jiejie.fahuo.common.exception.BusinessException;
import com.jiejie.fahuo.product.ConsumerPriceQuoteService;
import com.jiejie.fahuo.product.SchemeEPricingService;
import com.jiejie.fahuo.system.service.OperationLogService;
import com.wechat.pay.java.service.payments.model.Transaction;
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
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * V55 share-channel aftersale refunds: a converted share order refunds
 * through share_payment_refund legs (never a fabricated payment_transaction),
 * with the normal channel's ABNORMAL-manual / CLOSED-rebuild state machine.
 * Fixture mirrors ShareOrderExportIntegrationTest (mock share payment).
 */
@Testcontainers
class ShareAftersaleRefundIntegrationTest {
    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.4")
            .withDatabaseName("fahuo_test").withUsername("test").withPassword("test")
            .withEnv("MYSQL_ROOT_HOST", "%");

    /** Programmable WeChat refund gateway; identity fields set per test. */
    private static class FakeRefundGateway implements WechatRefundGateway {
        String createStatus = "SUCCESS";
        String queryStatus = "SUCCESS";
        String expectedTradeNo;
        String expectedTransactionId;
        long queryRefundFen;
        long queryTotalFen;
        boolean queryNotFound;
        boolean queryTimeout;
        final Map<Long, String> createStatusByFen = new HashMap<>();
        final Map<String, String> tradeNoByTransaction = new HashMap<>();
        final List<String> created = Collections.synchronizedList(new ArrayList<>());
        final List<String> queried = Collections.synchronizedList(new ArrayList<>());

        @Override public boolean refundCreationEnabled() { return true; }
        @Override public boolean isEnabled() { return true; }
        @Override public RefundResult createRefund(String transactionId, String outRefundNo,
                                                   long refundFen, long totalFen, String reason) {
            created.add(outRefundNo);
            return new RefundResult(outRefundNo,
                    tradeNoByTransaction.getOrDefault(transactionId, expectedTradeNo),
                    transactionId, "RF-" + outRefundNo,
                    createStatusByFen.getOrDefault(refundFen, createStatus),
                    refundFen, totalFen, "CNY");
        }
        @Override public RefundResult queryRefund(String outRefundNo) {
            queried.add(outRefundNo);
            if (queryTimeout) throw new RuntimeException("query timeout");
            if (queryNotFound) throw new RefundNotFoundException(outRefundNo);
            return new RefundResult(outRefundNo, expectedTradeNo, expectedTransactionId,
                    "RF-" + outRefundNo, queryStatus, queryRefundFen, queryTotalFen, "CNY");
        }
        @Override public String parseRefundNotification(String a, String b, String c,
                                                        String d, String e, String body) {
            throw new UnsupportedOperationException();
        }
    }

    private record Fixture(JdbcTemplate jdbc, long merchantId, long actorId, long financeId,
                           long skuId, ConsumerPrincipal principal, ShareOrderService share,
                           SharePaymentService sharePayments, AdminAftersaleService aftersale,
                           AdminRefundService refunds, FakeRefundGateway gateway,
                           DataSourceTransactionManager manager, String shareCode) {}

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
                VALUES(?,'actor','test-only-hash','actor',1,0,NOW(3)),
                      (?,'finance','test-only-hash','finance',1,0,NOW(3))
                """, merchantId, merchantId);
        long actorId = jdbc.queryForObject(
                "SELECT id FROM sys_staff WHERE merchant_id=? AND username='actor'",
                Long.class, merchantId);
        long financeId = jdbc.queryForObject(
                "SELECT id FROM sys_staff WHERE merchant_id=? AND username='finance'",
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
        ConsumerOrderService orders = new ConsumerOrderService(jdbc,
                new ConsumerPriceQuoteService(jdbc, new SchemeEPricingService(jdbc), "share-test"),
                new ConsumerAddressService(jdbc, "share-test"), "share-test");
        OperationLogService logs = new OperationLogService(jdbc);
        var subscribe = new WechatSubscribeMessageService(jdbc, "", "", java.util.Map.of());
        ShareOrderService share = new ShareOrderService(jdbc, manager, orders, logs, subscribe);
        FakeRefundGateway gateway = new FakeRefundGateway();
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
                gateway, share, subscribe, new ObjectMapper(), manager, "share-test", true);
        AdminAftersaleService aftersale = new AdminAftersaleService(jdbc, manager, logs);
        AdminRefundService refunds = new AdminRefundService(jdbc, gateway, manager, logs,
                sharePayments);
        ConsumerPrincipal principal = new ConsumerPrincipal(customerId, merchantId, "分享测试客户");
        var link = share.createLink(merchantId, actorId,
                new ShareOrderService.LinkCommand(productId, null, null, null, null, false));
        return new Fixture(jdbc, merchantId, actorId, financeId, skuId, principal, share,
                sharePayments, aftersale, refunds, gateway, manager, link.shareCode());
    }

    /** Submit + mock-pay + review-approve; returns the converted sales order id. */
    private long convert(Fixture f, String input, String approved, String freight, String key) {
        var submitted = f.share().submit(f.principal(), new ShareOrderService.SubmitCommand(
                f.shareCode(), new BigDecimal(input), f.skuId(), "请尽快发货", key, null, "MANUAL",
                "张三", "13800138000", "浙江省", "杭州市", "西湖区", "测试路1号", null));
        long shareOrderId = submitted.order().id();
        f.sharePayments().mockPaySuccess(f.principal(), shareOrderId);
        var reviewed = f.share().review(f.merchantId(), f.actorId(), shareOrderId,
                new ShareOrderService.ReviewCommand("APPROVE", f.skuId(),
                        new BigDecimal(approved), new BigDecimal(freight), "审核定价"));
        if ("PRICE_CONFIRMING".equals(reviewed.status())) {
            f.share().confirmPrice(f.principal(), shareOrderId);
            f.sharePayments().mockPaySuccess(f.principal(), shareOrderId);
            reviewed = f.share().detail(f.merchantId(), shareOrderId);
        }
        assertEquals("PAID", reviewed.status());
        assertNotNull(reviewed.salesOrderId());
        return reviewed.salesOrderId();
    }

    private String orderNo(Fixture f, long salesOrderId) {
        return f.jdbc().queryForObject("SELECT order_no FROM sales_order WHERE id=?",
                String.class, salesOrderId);
    }

    /** Consumer whole-order aftersale, staff review, independent finance approval. */
    private AdminAftersaleService.Case approveWholeAftersale(Fixture f, long salesOrderId) {
        var submitted = f.aftersale().submit(f.principal(), orderNo(f, salesOrderId), "不想要了");
        f.aftersale().review(f.merchantId(), submitted.id(), f.actorId(), true, "同意售后", null);
        return f.aftersale().approve(f.merchantId(), submitted.id(), f.financeId(), "资金审批通过");
    }

    /** Flips the (single) mock share leg to a real WeChat identity for gateway tests. */
    private void makeWechatLeg(Fixture f, String transactionId) {
        f.jdbc().update("""
                UPDATE share_payment_transaction
                SET payment_channel='WECHAT', transaction_id=? WHERE status='SUCCESS'
                """, transactionId);
        f.gateway().expectedTradeNo = f.jdbc().queryForObject(
                "SELECT out_trade_no FROM share_payment_transaction WHERE status='SUCCESS'",
                String.class);
        f.gateway().expectedTransactionId = transactionId;
    }

    private String legStatus(Fixture f, String outRefundNo) {
        return f.jdbc().queryForObject(
                "SELECT status FROM share_payment_refund WHERE out_refund_no=?",
                String.class, outRefundNo);
    }

    @Test
    void equalAmountConversionWholeAftersaleRefundsViaShareLeg() {
        Fixture f = fixture();
        long salesOrderId = convert(f, "100.00", "90.00", "10.00", "eq-key-1");
        assertEquals("MOCK", f.jdbc().queryForObject(
                "SELECT payment_channel FROM share_payment_transaction WHERE status='SUCCESS'",
                String.class));
        assertEquals(0, f.jdbc().queryForObject(
                "SELECT COUNT(*) FROM payment_transaction WHERE order_id=?",
                Integer.class, salesOrderId));

        var approved = approveWholeAftersale(f, salesOrderId);
        assertEquals("SHARE", approved.refundChannel());
        assertNull(approved.refundNo());
        assertEquals(1, approved.refundNos().size());
        assertEquals("PROCESSING", approved.refundStatus()); // PENDING leg aggregates
        String legNo = approved.refundNos().get(0);
        assertEquals("PENDING", legStatus(f, legNo));
        assertEquals("AFTERSALE", f.jdbc().queryForObject(
                "SELECT refund_type FROM share_payment_refund WHERE out_refund_no=?",
                String.class, legNo));
        assertEquals(new BigDecimal("100.00"), f.jdbc().queryForObject(
                "SELECT amount FROM share_payment_refund WHERE out_refund_no=?",
                BigDecimal.class, legNo));

        // Direct refund creation against a share payment is refused explicitly.
        String tradeNo = f.jdbc().queryForObject(
                "SELECT out_trade_no FROM share_payment_transaction WHERE status='SUCCESS'",
                String.class);
        BusinessException blocked = assertThrows(BusinessException.class, () ->
                f.refunds().create(f.merchantId(), f.financeId(), tradeNo,
                        new BigDecimal("100.00"), "直接退款", "direct-refund-key-1"));
        assertEquals("REFUND_APPROVAL_REQUIRED", blocked.getCode());

        var executed = f.refunds().executeApproved(f.merchantId(), approved.id());
        assertEquals("SUCCESS", executed.status());
        assertEquals(new BigDecimal("100.00"), executed.amount());
        assertEquals("SUCCESS", legStatus(f, legNo));
        var detail = f.aftersale().detail(f.merchantId(), approved.id());
        assertEquals("SUCCESS", detail.refundStatus());
        assertEquals(List.of(legNo), detail.refundNos());
        // get/list dispatch to the share table.
        assertEquals("SUCCESS", f.refunds().get(f.merchantId(), legNo).status());
        assertTrue(f.refunds().list(f.merchantId(), tradeNo, 10).stream()
                .anyMatch(v -> v.outRefundNo().equals(legNo)));
    }

    @Test
    void priceDifferenceRefundDoesNotConsumeAftersaleQuota() {
        Fixture f = fixture();
        long salesOrderId = convert(f, "100.00", "80.00", "10.00", "diff-key-1");
        // 10.00 price difference queued; mock execution closes it.
        assertEquals(1, f.sharePayments().executePendingRefunds());
        assertEquals("PRICE_DIFF", f.jdbc().queryForObject(
                "SELECT refund_type FROM share_payment_refund", String.class));

        var approved = approveWholeAftersale(f, salesOrderId);
        assertEquals("SHARE", approved.refundChannel());
        assertEquals(1, approved.refundNos().size());
        assertEquals(new BigDecimal("90.00"), f.jdbc().queryForObject(
                "SELECT amount FROM share_payment_refund WHERE out_refund_no=?",
                BigDecimal.class, approved.refundNos().get(0)));
        assertEquals("SUCCESS",
                f.refunds().executeApproved(f.merchantId(), approved.id()).status());
        assertEquals(new BigDecimal("100.00"), f.jdbc().queryForObject(
                "SELECT COALESCE(SUM(amount),0) FROM share_payment_refund WHERE status='SUCCESS'",
                BigDecimal.class));
    }

    @Test
    void topUpConversionSplitsAftersaleAcrossTwoLegsLatestFirst() {
        Fixture f = fixture();
        long salesOrderId = convert(f, "100.00", "120.00", "10.00", "topup-key-1");
        var approved = approveWholeAftersale(f, salesOrderId);
        assertEquals("SHARE", approved.refundChannel());
        assertEquals(2, approved.refundNos().size());
        // Latest leg (30.00 top-up) first, then the 100.00 prepayment.
        assertEquals(new BigDecimal("30.00"), f.jdbc().queryForObject(
                "SELECT amount FROM share_payment_refund WHERE out_refund_no=?",
                BigDecimal.class, approved.refundNos().get(0)));
        assertEquals(new BigDecimal("100.00"), f.jdbc().queryForObject(
                "SELECT amount FROM share_payment_refund WHERE out_refund_no=?",
                BigDecimal.class, approved.refundNos().get(1)));
        var executed = f.refunds().executeApproved(f.merchantId(), approved.id());
        assertEquals("SUCCESS", executed.status());
        assertEquals(new BigDecimal("130.00"), executed.amount());
        assertEquals("SUCCESS",
                f.aftersale().detail(f.merchantId(), approved.id()).refundStatus());
    }

    @Test
    void abnormalShareRefundFlagsManualAndRebuildsOnlyOnConfirm() {
        Fixture f = fixture();
        long salesOrderId = convert(f, "100.00", "90.00", "10.00", "abn-key-1");
        makeWechatLeg(f, "WX-TXN-ABN");
        f.gateway().createStatus = "ABNORMAL";
        var approved = approveWholeAftersale(f, salesOrderId);
        String legNo = approved.refundNos().get(0);

        assertEquals("ABNORMAL",
                f.refunds().executeApproved(f.merchantId(), approved.id()).status());
        assertEquals(1, f.jdbc().queryForObject(
                "SELECT manual_required FROM share_payment_refund WHERE out_refund_no=?",
                Integer.class, legNo));
        assertEquals("ABNORMAL",
                f.aftersale().detail(f.merchantId(), approved.id()).refundStatus());

        // The scan never auto-rebuilds ABNORMAL, however stale the row is.
        f.jdbc().update("""
                UPDATE share_payment_refund SET updated_at=DATE_SUB(NOW(3),INTERVAL 1 DAY)
                WHERE out_refund_no=?
                """, legNo);
        f.sharePayments().executePendingRefunds();
        assertEquals(1, f.jdbc().queryForObject(
                "SELECT COUNT(*) FROM share_payment_refund WHERE refund_type='AFTERSALE'",
                Integer.class));

        // Exception scan + dashboard todo pick the share row up.
        var exceptions = new PaymentExceptionService(f.jdbc(), f.manager(), null,
                f.refunds(), "share-test");
        exceptions.scan(f.merchantId());
        assertEquals(1, f.jdbc().queryForObject("""
                SELECT COUNT(*) FROM payment_exception_case WHERE source_key=?
                """, Integer.class, "SHARE_REFUND:" + legNo));
        var system = new AdminSystemService(f.jdbc(), f.manager(), null, null, null, null, null);
        var todos = system.todos(new StaffPrincipal(f.actorId(), f.merchantId(), "actor",
                "actor", List.of(), List.of("AFTERSALE_CASE_READ")));
        assertEquals(1L, todos.refundManual());

        f.gateway().createStatus = "SUCCESS";
        // Remote ABNORMAL is non-terminal (funds in WeChat's intermediate
        // account): rebuilding under a new number would double-refund.
        f.gateway().queryStatus = "ABNORMAL";
        f.gateway().queryRefundFen = 10000;
        f.gateway().queryTotalFen = 10000;
        int createdBefore = f.gateway().created.size();
        BusinessException abnormalBlocked = assertThrows(BusinessException.class, () ->
                f.refunds().confirmRebuild(f.merchantId(), f.financeId(), legNo));
        assertEquals("REFUND_REBUILD_BLOCKED", abnormalBlocked.getCode());
        assertEquals(createdBefore, f.gateway().created.size());
        assertEquals(1, f.jdbc().queryForObject(
                "SELECT COUNT(*) FROM share_payment_refund WHERE refund_type='AFTERSALE'",
                Integer.class));
        // Only a remote-verified CLOSED may rebuild under a new number.
        f.gateway().queryStatus = "CLOSED";
        var fresh = f.refunds().confirmRebuild(f.merchantId(), f.financeId(), legNo);
        assertNotEquals(legNo, fresh.outRefundNo());
        assertEquals("SUCCESS", fresh.status());
        assertEquals(1, f.jdbc().queryForObject(
                "SELECT superseded FROM share_payment_refund WHERE out_refund_no=?",
                Integer.class, legNo));
        var detail = f.aftersale().detail(f.merchantId(), approved.id());
        assertEquals("SUCCESS", detail.refundStatus());
        assertEquals(List.of(fresh.outRefundNo()), detail.refundNos());
    }

    @Test
    void closedShareRefundVerifiesThenAutoRebuilds() {
        Fixture f = fixture();
        long salesOrderId = convert(f, "100.00", "90.00", "10.00", "closed-key-1");
        makeWechatLeg(f, "WX-TXN-CLOSED");
        f.gateway().createStatus = "CLOSED";
        var approved = approveWholeAftersale(f, salesOrderId);
        String legNo = approved.refundNos().get(0);
        assertEquals("CLOSED",
                f.refunds().executeApproved(f.merchantId(), approved.id()).status());
        assertEquals(0, f.jdbc().queryForObject(
                "SELECT manual_required FROM share_payment_refund WHERE out_refund_no=?",
                Integer.class, legNo));

        // WeChat confirms CLOSED on query; the scan rebuilds under a new number.
        f.gateway().queryStatus = "CLOSED";
        f.gateway().queryRefundFen = 10000;
        f.gateway().queryTotalFen = 10000;
        f.gateway().createStatus = "SUCCESS";
        f.jdbc().update("""
                UPDATE share_payment_refund SET updated_at=DATE_SUB(NOW(3),INTERVAL 10 MINUTE)
                WHERE out_refund_no=?
                """, legNo);
        assertEquals(1, f.sharePayments().executePendingRefunds());
        assertTrue(f.gateway().queried.contains(legNo));
        assertEquals(1, f.jdbc().queryForObject(
                "SELECT superseded FROM share_payment_refund WHERE out_refund_no=?",
                Integer.class, legNo));
        var detail = f.aftersale().detail(f.merchantId(), approved.id());
        assertEquals("SUCCESS", detail.refundStatus());
        assertEquals(1, detail.refundNos().size());
        assertNotEquals(legNo, detail.refundNos().get(0));
        assertEquals(1, f.jdbc().queryForObject(
                "SELECT retry_count FROM share_payment_refund WHERE out_refund_no=?",
                Integer.class, detail.refundNos().get(0)));
        assertEquals(approved.id(), f.jdbc().queryForObject(
                "SELECT aftersale_case_id FROM share_payment_refund WHERE out_refund_no=?",
                Long.class, detail.refundNos().get(0)));
    }

    @Test
    void refundNotificationRoutesToShareLeg() {
        Fixture f = fixture();
        long salesOrderId = convert(f, "100.00", "90.00", "10.00", "notify-key-1");
        makeWechatLeg(f, "WX-TXN-NOTIFY");
        f.gateway().createStatus = "PROCESSING";
        var approved = approveWholeAftersale(f, salesOrderId);
        String legNo = approved.refundNos().get(0);
        assertEquals("PROCESSING",
                f.refunds().executeApproved(f.merchantId(), approved.id()).status());

        f.gateway().queryStatus = "SUCCESS";
        f.gateway().queryRefundFen = 10000;
        f.gateway().queryTotalFen = 10000;
        f.refunds().verifiedNotification(legNo);
        assertTrue(f.gateway().queried.contains(legNo));
        assertEquals("SUCCESS", legStatus(f, legNo));
        assertEquals("SUCCESS",
                f.aftersale().detail(f.merchantId(), approved.id()).refundStatus());
        // Sync dispatch is a no-op success afterwards.
        assertEquals("SUCCESS", f.refunds().sync(f.merchantId(), legNo).status());
    }

    @Test
    void abnormalPriceDiffWithoutAftersaleIsFindableAndRebuildVerifiesOriginal() {
        Fixture f = fixture();
        convert(f, "100.00", "80.00", "10.00", "diff-abn-key-1");
        makeWechatLeg(f, "WX-TXN-DIFF-ABN");
        f.gateway().createStatus = "ABNORMAL";
        f.sharePayments().executePendingRefunds();
        String legNo = f.jdbc().queryForObject(
                "SELECT out_refund_no FROM share_payment_refund WHERE refund_type='PRICE_DIFF'",
                String.class);
        assertEquals("ABNORMAL", legStatus(f, legNo));
        assertNull(f.jdbc().queryForObject(
                "SELECT aftersale_case_id FROM share_payment_refund WHERE out_refund_no=?",
                Long.class, legNo));
        // Unified inbox finds it without any aftersale case, with context.
        var page = f.refunds().exceptions(f.merchantId(), legNo, "ABNORMAL", 1, 20);
        assertEquals(1, page.total());
        var row = page.items().get(0);
        assertEquals("SHARE", row.source());
        assertEquals("PRICE_DIFF", row.refundType());
        assertEquals("KH900001", row.customerNo());
        assertNotNull(row.shareOrderId());
        assertNull(row.aftersaleCaseId());
        assertTrue(row.manualRequired());
        // Rebuild is blocked when WeChat says the original already succeeded.
        f.gateway().queryStatus = "SUCCESS";
        f.gateway().queryRefundFen = 1000;
        f.gateway().queryTotalFen = 10000;
        BusinessException blocked = assertThrows(BusinessException.class, () ->
                f.refunds().confirmRebuild(f.merchantId(), f.financeId(), legNo));
        assertEquals("REFUND_REBUILD_BLOCKED", blocked.getCode());
        assertEquals(1, f.jdbc().queryForObject(
                "SELECT COUNT(*) FROM share_payment_refund", Integer.class));
        // Duplicate success notification is idempotent.
        f.refunds().verifiedNotification(legNo);
        f.refunds().verifiedNotification(legNo);
        assertEquals("SUCCESS", legStatus(f, legNo));
        assertEquals(0, f.jdbc().queryForObject(
                "SELECT manual_required FROM share_payment_refund WHERE out_refund_no=?",
                Integer.class, legNo));
    }
    @Test
    void processingOrNotFoundOriginalBlocksRebuildAndCrossMerchantIsHidden() {
        Fixture f = fixture();
        long salesOrderId = convert(f, "100.00", "90.00", "10.00", "proc-key-1");
        makeWechatLeg(f, "WX-TXN-PROC");
        f.gateway().createStatus = "ABNORMAL";
        var approved = approveWholeAftersale(f, salesOrderId);
        String legNo = approved.refundNos().get(0);
        assertEquals("ABNORMAL",
                f.refunds().executeApproved(f.merchantId(), approved.id()).status());
        int createdBefore = f.gateway().created.size();

        // Remote PROCESSING behind local ABNORMAL: zero new refunds, and the
        // local row now records the remote truth for query-only tracking.
        f.gateway().queryStatus = "PROCESSING";
        f.gateway().queryRefundFen = 10000;
        f.gateway().queryTotalFen = 10000;
        BusinessException blocked = assertThrows(BusinessException.class, () ->
                f.refunds().confirmRebuild(f.merchantId(), f.financeId(), legNo));
        assertEquals("REFUND_REBUILD_BLOCKED", blocked.getCode());
        assertEquals(createdBefore, f.gateway().created.size());
        assertEquals("PROCESSING", legStatus(f, legNo));
        assertEquals(1, f.jdbc().queryForObject(
                "SELECT manual_required FROM share_payment_refund WHERE out_refund_no=?",
                Integer.class, legNo));

        // Manual PROCESSING rows are still polled query-only and sync to
        // SUCCESS, clearing the manual flag and the todo.
        f.gateway().queryStatus = "SUCCESS";
        f.jdbc().update("""
                UPDATE share_payment_refund SET updated_at=DATE_SUB(NOW(3),INTERVAL 1 DAY)
                WHERE out_refund_no=?
                """, legNo);
        f.sharePayments().executePendingRefunds();
        assertEquals("SUCCESS", legStatus(f, legNo));
        assertEquals(0, f.jdbc().queryForObject(
                "SELECT manual_required FROM share_payment_refund WHERE out_refund_no=?",
                Integer.class, legNo));
        assertEquals(createdBefore, f.gateway().created.size());
        assertEquals(0, f.refunds().exceptions(f.merchantId(), legNo, "", 1, 20).total());

        // Cross-merchant access sees nothing.
        assertEquals(0, f.refunds().exceptions(f.merchantId() + 999, legNo, "", 1, 20).total());
        assertThrows(BusinessException.class, () ->
                f.refunds().confirmRebuild(f.merchantId() + 999, f.financeId(), legNo));
    }

    @Test
    void notFoundOriginalBlocksRebuild() {
        Fixture f = fixture();
        convert(f, "100.00", "80.00", "10.00", "nf-key-1");
        makeWechatLeg(f, "WX-TXN-NF");
        f.gateway().createStatus = "CLOSED";
        f.sharePayments().executePendingRefunds();
        String legNo = f.jdbc().queryForObject(
                "SELECT out_refund_no FROM share_payment_refund WHERE refund_type='PRICE_DIFF'",
                String.class);
        assertEquals("CLOSED", legStatus(f, legNo));
        int createdBefore = f.gateway().created.size();
        f.gateway().queryNotFound = true;
        BusinessException blocked = assertThrows(BusinessException.class, () ->
                f.refunds().confirmRebuild(f.merchantId(), f.financeId(), legNo));
        assertEquals("REFUND_REBUILD_BLOCKED", blocked.getCode());
        assertEquals(createdBefore, f.gateway().created.size());
        assertEquals(1, f.jdbc().queryForObject(
                "SELECT COUNT(*) FROM share_payment_refund", Integer.class));
    }

    @Test
    void supersededSuccessFreezesSiblingRefunds() {
        Fixture f = fixture();
        long salesOrderId = convert(f, "100.00", "90.00", "10.00", "sup-key-1");
        makeWechatLeg(f, "WX-TXN-SUP");
        f.gateway().createStatus = "ABNORMAL";
        var approved = approveWholeAftersale(f, salesOrderId);
        String legNo = approved.refundNos().get(0);
        f.refunds().executeApproved(f.merchantId(), approved.id());
        // Simulate a replacement already created, then the superseded
        // original turning SUCCESS at WeChat (possible double refund).
        f.jdbc().update("""
                INSERT INTO share_payment_refund
                    (merchant_id,share_order_id,share_payment_id,out_refund_no,amount,
                     reason,refund_type,aftersale_case_id,operator_id,idempotency_key,
                     retry_count,status)
                SELECT merchant_id,share_order_id,share_payment_id,'SHR-REPLACEMENT-1',
                       amount,reason,refund_type,aftersale_case_id,operator_id,
                       'retry-test-1',1,'PROCESSING'
                FROM share_payment_refund WHERE out_refund_no=?
                """, legNo);
        f.jdbc().update(
                "UPDATE share_payment_refund SET superseded=1 WHERE out_refund_no=?", legNo);
        f.gateway().queryStatus = "SUCCESS";
        f.gateway().queryRefundFen = 10000;
        f.gateway().queryTotalFen = 10000;
        assertEquals("SUCCESS", f.refunds().sync(f.merchantId(), legNo).status());
        assertEquals(1, f.jdbc().queryForObject(
                "SELECT manual_required FROM share_payment_refund WHERE out_refund_no=?",
                Integer.class, legNo));
        assertEquals(1, f.jdbc().queryForObject(
                "SELECT manual_required FROM share_payment_refund WHERE out_refund_no='SHR-REPLACEMENT-1'",
                Integer.class));
        // The unified inbox surfaces the superseded success for reconciliation.
        var page = f.refunds().exceptions(f.merchantId(), legNo, "SUCCESS", 1, 20);
        assertEquals(1, page.total());
        assertTrue(page.items().get(0).superseded());
    }

    @Test
    void legacyPrepaidShareDeductionRestocksExactlyOnce() {
        Fixture f = fixture();
        long salesOrderId = convert(f, "100.00", "90.00", "10.00", "legacy-restock-1");
        assertEquals(9L, f.jdbc().queryForObject(
                "SELECT on_hand_qty FROM inventory WHERE merchant_id=? AND sku_id=?",
                Long.class, f.merchantId(), f.skuId()));
        // Rewrite the ledger to the historical pre-reservation shape:
        // DEDUCT on_hand=-1, reserved=0, no share reservation detail.
        f.jdbc().update("""
                UPDATE inventory_txn SET reserved_delta=0,
                    remark='分享单已预付，审核转单库存实物扣减'
                WHERE merchant_id=? AND reference_type='SALES_ORDER'
                  AND reference_id=? AND txn_type='DEDUCT'
                """, f.merchantId(), salesOrderId);
        f.jdbc().update("DELETE FROM share_order_reservation WHERE merchant_id=?",
                f.merchantId());
        f.jdbc().update("""
                DELETE FROM inventory_txn WHERE merchant_id=?
                  AND reference_type='SHARE_ORDER' AND txn_type='RESERVE'
                """, f.merchantId());

        var approved = approveWholeAftersale(f, salesOrderId);
        assertEquals("SUCCESS",
                f.refunds().executeApproved(f.merchantId(), approved.id()).status());

        var logs = new OperationLogService(f.jdbc());
        var restock = new AdminRefundRestockService(f.jdbc(), f.manager(),
                new AdminWarehouseService(f.jdbc(), f.manager(), logs), logs);
        var submitted = restock.submit(f.merchantId(), f.actorId(),
                new AdminRefundRestockService.Command(orderNo(f, salesOrderId),
                        "legacy-restock-key-1", "实物已回原仓且可售", true));
        var reviewed = restock.review(f.merchantId(), submitted.id(), f.financeId(),
                true, true, "复核实物可售");
        assertEquals("APPROVED", reviewed.status());
        assertEquals(10L, f.jdbc().queryForObject(
                "SELECT on_hand_qty FROM inventory WHERE merchant_id=? AND sku_id=?",
                Long.class, f.merchantId(), f.skuId()));
        // Repeat approval is an idempotent replay: no second restock.
        var replay = restock.review(f.merchantId(), submitted.id(), f.financeId(),
                true, true, "复核实物可售");
        assertEquals("APPROVED", replay.status());
        assertEquals(10L, f.jdbc().queryForObject(
                "SELECT on_hand_qty FROM inventory WHERE merchant_id=? AND sku_id=?",
                Long.class, f.merchantId(), f.skuId()));
    }
    @Test
    void timeoutBlocksRebuildAndOutOfOrderCallbackDoesNotRegress() {
        Fixture f = fixture();
        long salesOrderId = convert(f, "100.00", "90.00", "10.00", "timeout-key-1");
        makeWechatLeg(f, "WX-TXN-TIMEOUT");
        f.gateway().createStatus = "CLOSED";
        var approved = approveWholeAftersale(f, salesOrderId);
        String legNo = approved.refundNos().get(0);
        f.refunds().executeApproved(f.merchantId(), approved.id());
        assertEquals("CLOSED", legStatus(f, legNo));
        int createdBefore = f.gateway().created.size();
        f.gateway().queryTimeout = true;
        BusinessException blocked = assertThrows(BusinessException.class, () ->
                f.refunds().confirmRebuild(f.merchantId(), f.financeId(), legNo));
        assertEquals("REFUND_REBUILD_BLOCKED", blocked.getCode());
        assertEquals(createdBefore, f.gateway().created.size());
        f.gateway().queryTimeout = false;

        // Callback SUCCESS, then a stale PROCESSING result must not regress.
        f.gateway().queryStatus = "SUCCESS";
        f.gateway().queryRefundFen = 10000;
        f.gateway().queryTotalFen = 10000;
        f.refunds().verifiedNotification(legNo);
        assertEquals("SUCCESS", legStatus(f, legNo));
        f.gateway().queryStatus = "PROCESSING";
        f.refunds().verifiedNotification(legNo);
        assertEquals("SUCCESS", f.refunds().sync(f.merchantId(), legNo).status());
        assertEquals("SUCCESS", legStatus(f, legNo));
    }

    @Test
    void duplicateConfirmClickCreatesExactlyOneReplacement() throws Exception {
        Fixture f = fixture();
        long salesOrderId = convert(f, "100.00", "90.00", "10.00", "dup-click-1");
        makeWechatLeg(f, "WX-TXN-DUP");
        f.gateway().createStatus = "CLOSED";
        var approved = approveWholeAftersale(f, salesOrderId);
        String legNo = approved.refundNos().get(0);
        f.refunds().executeApproved(f.merchantId(), approved.id());
        f.gateway().queryStatus = "CLOSED";
        f.gateway().queryRefundFen = 10000;
        f.gateway().queryTotalFen = 10000;
        f.gateway().createStatus = "SUCCESS";
        var pool = Executors.newFixedThreadPool(2);
        try {
            Callable<String> click = () -> {
                try {
                    return "OK:" + f.refunds()
                            .confirmRebuild(f.merchantId(), f.financeId(), legNo)
                            .outRefundNo();
                } catch (BusinessException e) {
                    return "BLOCKED:" + e.getCode();
                }
            };
            var results = pool.invokeAll(List.of(click, click)).stream()
                    .map(future -> {
                        try { return future.get(); }
                        catch (Exception e) { throw new IllegalStateException(e); }
                    }).toList();
            assertEquals(1, results.stream().filter(r -> r.startsWith("OK:")).count(),
                    results.toString());
            assertEquals(2, f.jdbc().queryForObject(
                    "SELECT COUNT(*) FROM share_payment_refund WHERE refund_type='AFTERSALE'",
                    Integer.class));
            assertEquals(1, f.jdbc().queryForObject("""
                    SELECT COUNT(*) FROM share_payment_refund
                    WHERE refund_type='AFTERSALE' AND status='SUCCESS' AND superseded=0
                    """, Integer.class));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void topUpLegsPartialSuccessThenClosedLegRebuildsWithinCap() {
        Fixture f = fixture();
        long salesOrderId = convert(f, "100.00", "120.00", "10.00", "topup-partial-1");
        // Both legs become real WeChat payments with distinct identities.
        f.jdbc().update("""
                UPDATE share_payment_transaction
                SET payment_channel='WECHAT',
                    transaction_id=CONCAT('WX-TXN-', id) WHERE status='SUCCESS'
                """);
        f.jdbc().query("""
                SELECT out_trade_no, transaction_id, amount
                FROM share_payment_transaction WHERE status='SUCCESS'
                """, rs -> {
                    f.gateway().tradeNoByTransaction.put(rs.getString(2), rs.getString(1));
                    if (rs.getBigDecimal(3).compareTo(new BigDecimal("100.00")) == 0) {
                        f.gateway().expectedTradeNo = rs.getString(1);
                        f.gateway().expectedTransactionId = rs.getString(2);
                    }
                });
        var approved = approveWholeAftersale(f, salesOrderId);
        assertEquals(2, approved.refundNos().size());
        // 30.00 top-up leg succeeds, 100.00 prepayment leg goes ABNORMAL.
        f.gateway().createStatusByFen.put(3000L, "SUCCESS");
        f.gateway().createStatusByFen.put(10000L, "ABNORMAL");
        assertEquals("ABNORMAL",
                f.refunds().executeApproved(f.merchantId(), approved.id()).status());
        assertEquals(new BigDecimal("30.00"), f.jdbc().queryForObject("""
                SELECT COALESCE(SUM(amount),0) FROM share_payment_refund
                WHERE status='SUCCESS' AND superseded=0
                """, BigDecimal.class));
        String abnormalLeg = f.jdbc().queryForObject("""
                SELECT out_refund_no FROM share_payment_refund
                WHERE status='ABNORMAL' AND superseded=0
                """, String.class);
        // Remote ABNORMAL cannot rebuild; remote CLOSED can, exactly once.
        f.gateway().queryStatus = "ABNORMAL";
        f.gateway().queryRefundFen = 10000;
        f.gateway().queryTotalFen = 10000;
        assertThrows(BusinessException.class, () ->
                f.refunds().confirmRebuild(f.merchantId(), f.financeId(), abnormalLeg));
        f.gateway().queryStatus = "CLOSED";
        f.gateway().createStatusByFen.put(10000L, "SUCCESS");
        assertEquals("SUCCESS", f.refunds()
                .confirmRebuild(f.merchantId(), f.financeId(), abnormalLeg).status());
        assertEquals(new BigDecimal("130.00"), f.jdbc().queryForObject("""
                SELECT COALESCE(SUM(amount),0) FROM share_payment_refund
                WHERE status='SUCCESS' AND superseded=0
                """, BigDecimal.class));
        // Over-cap: a second whole-order aftersale after full refund is refused.
        assertThrows(BusinessException.class, () ->
                f.aftersale().submit(f.principal(), orderNo(f, salesOrderId), "再退一次"));
    }
}
