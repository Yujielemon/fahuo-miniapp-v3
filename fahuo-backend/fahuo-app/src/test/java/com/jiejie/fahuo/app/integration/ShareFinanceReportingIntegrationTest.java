package com.jiejie.fahuo.app.integration;

import com.jiejie.fahuo.app.service.AdminAnalyticsService;
import com.jiejie.fahuo.app.service.AdminCostService;
import com.jiejie.fahuo.app.service.AdminCustomerService;
import com.jiejie.fahuo.app.service.AdminPaymentQueryService;
import com.jiejie.fahuo.app.service.AdminFinanceCenterService;
import com.jiejie.fahuo.app.service.PaymentReconciliationService;
import com.jiejie.fahuo.app.service.TradeBillFixtures;
import com.jiejie.fahuo.app.wechat.WechatBillGateway;
import com.jiejie.fahuo.system.service.OperationLogService;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * P1-5 finance reporting for share orders (V55 refund_type/payment_channel).
 *
 * Cash ledger = both payment tables in full, real WeChat money only.
 * Sales/cost cohort = order amount already net of price-diff, so only
 * AFTERSALE share refunds are deducted there; price-diff/reject/duplicate
 * refunds must not be subtracted a second time.
 *
 * Seeded yesterday (all WECHAT unless noted):
 *   A price-diff + aftersale: prepaid 100, approved 90, PRICE_DIFF refund 10,
 *     converted order payable/paid 90, then AFTERSALE refund 30.
 *   B top-up: prepaid 80 + top-up 20, approved/converted 100, plus in-flight
 *     PRICE_DIFF refunds (PENDING 4 live, ABNORMAL 6 superseded, CLOSED 7).
 *   C rejected: prepaid 60, REJECT refund 60, no sales order.
 *   M mock: prepaid 70 MOCK, REJECT refund 70 on the mock payment.
 *   N normal order: paid 50 via payment_transaction, refunds CLOSED 5 /
 *     PROCESSING 3 superseded / CREATING 2.
 */
@Testcontainers
class ShareFinanceReportingIntegrationTest {
    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.4")
            .withDatabaseName("fahuo_test").withUsername("test").withPassword("test")
            .withEnv("MYSQL_ROOT_HOST", "%");

    private JdbcTemplate jdbc;
    private long merchantId, staffId, customerId, productId, skuId, warehouseId, linkId;
    private LocalDate yesterday;
    private LocalDateTime ts; // yesterday 10:00, inside every reporting window

    @Test
    void shareCashAndCohortReportingDoesNotDoubleCount() {
        seed();

        var manager = new DataSourceTransactionManager(jdbc.getDataSource());
        var logs = new OperationLogService(jdbc);
        var finance = new AdminFinanceCenterService(jdbc, manager, logs);
        var analytics = new AdminAnalyticsService(jdbc, manager, logs);
        var cost = new AdminCostService(jdbc, manager, logs);

        // --- Finance center overview: full cash, mock excluded. ---
        var overview = finance.overview(merchantId);
        // 100(A)+80+20(B)+60(C)+50(N); mock 70 excluded.
        assertMoney("310.00", overview.receipts());
        // 10 price-diff + 30 aftersale + 60 reject; mock reject 70 excluded.
        assertMoney("100.00", overview.refunds());
        assertMoney("210.00", overview.netReceipts());
        // Only live in-flight: share PENDING 4 + normal CREATING 2. CLOSED and
        // superseded rows (share 6/7, normal 5/3) are not unconfirmed money.
        assertMoney("6.00", overview.unconfirmedRefunds());
        assertMoney("210.00", overview.recordedNetCashFlow());

        // --- Analytics dashboard for yesterday. ---
        var dash = analytics.dashboard(merchantId, yesterday, yesterday);
        assertEquals(1, dash.daily().size());
        var day = dash.daily().get(0);
        assertEquals(3, day.created());
        // Share-converted A/B count as normal paid orders alongside N.
        assertEquals(3, day.normalPaid());
        assertMoney("240.00", day.orderPaid()); // 90+100+50, already net of price-diff
        // Cohort refunds: only the 30 aftersale; the 10 price-diff must not
        // be deducted again (would read 40), reject/mock never enter.
        assertMoney("30.00", day.cohortRefunds());
        assertEquals(1, day.refundedOrders());
        // Cash row spans both tables by success_time, mock excluded.
        assertEquals(5, day.successTransactions());
        assertMoney("310.00", day.receipts());
        assertEquals(3, dash.normalPaid());
        assertMoney("240.00", dash.orderPaid());
        assertMoney("30.00", dash.cohortRefunds());
        assertMoney("310.00", dash.receipts());
        // Pending refund count: normal CREATING + share PENDING.
        assertEquals(2, dash.pendingRefunds());
        // A is blocked by its aftersale refund; B's price-diff refunds must
        // not flag it blocked, N already shipped.
        assertEquals(2, dash.waitingShipment());
        assertEquals(1, dash.blockedShipment());

        var rankings = analytics.rankings(merchantId, yesterday, yesterday);
        assertEquals(1, rankings.customers().size());
        assertMoney("240.00", rankings.customers().get(0).paid());
        assertMoney("30.00", rankings.customers().get(0).refunded());

        // --- Cost cohort: same refund rule as analytics. ---
        var report = cost.report(merchantId, yesterday, yesterday);
        assertEquals(3, report.orders());
        assertMoney("240.00", report.paid());
        assertMoney("30.00", report.refunded());
        var orders = cost.orders(merchantId, yesterday, yesterday, 1, 20).items();
        assertMoney("30.00", orders.stream().filter(o -> o.orderNo().equals("SF-ORDER-A"))
                .findFirst().orElseThrow().refunded());
        assertMoney("0.00", orders.stream().filter(o -> o.orderNo().equals("SF-ORDER-B"))
                .findFirst().orElseThrow().refunded());

        // --- Customer totals span both payment tables, mock excluded. ---
        var customer = new AdminCustomerService(jdbc, manager, logs).get(merchantId, customerId);
        assertMoney("310.00", customer.grossPaid()); // 260 share WECHAT + 50 normal; mock 70 out
        assertMoney("100.00", customer.refunded()); // 10+30+60 share; mock reject 70 out
        assertMoney("210.00", customer.netPaid());

        // --- Payment query lists share attempts alongside normal ones. ---
        var payments = new AdminPaymentQueryService(jdbc);
        var all = payments.list(merchantId, null, null, false, 1, 20);
        assertEquals(6, all.total()); // 1 normal + 5 share (incl. mock, flagged)
        assertEquals(5, all.items().stream().filter(i -> i.source().equals("SHARE")).count());
        assertEquals(1, all.items().stream().filter(i -> i.source().equals("NORMAL")).count());
        var mockRow = all.items().stream().filter(i -> i.outTradeNo().equals("SF-M-PAY"))
                .findFirst().orElseThrow();
        assertEquals("MOCK", mockRow.paymentChannel());
        assertTrue(mockRow.orderNo().startsWith("SHARE-"), mockRow::orderNo); // never converted
        // Converted share orders are findable by their sales order number.
        var byOrder = payments.list(merchantId, "SF-ORDER-A", null, false, 1, 20);
        assertEquals(1, byOrder.total());
        assertEquals("SHARE", byOrder.items().get(0).source());
        assertMoney("100.00", byOrder.items().get(0).amount());
        // reviewOnly keeps meaning PAYMENT_REVIEW sales orders only.
        assertEquals(0, payments.list(merchantId, null, null, true, 1, 20).total());
        assertEquals(6, payments.list(merchantId, null, "SUCCESS", false, 1, 20).total());

        // --- Reconciliation against yesterday's synthetic WeChat bill. ---
        var bill = new AtomicReference<>(TradeBillFixtures.verified(billText(true)));
        var gateway = new WechatBillGateway() {
            public boolean billEnabled() { return true; }
            public String appId() { return "wx-payment-test"; }
            public String merchantId() { return "1900000001"; }
            public VerifiedBill downloadTradeBill(LocalDate ignored) { return bill.get(); }
        };
        var recon = new PaymentReconciliationService(jdbc, gateway, manager, "share-finance");
        var matched = recon.run(merchantId, yesterday);
        // Share payments/refunds resolve locally, B's prepay+top-up is not a
        // duplicate, and the mock payment/refund never expect a bill line.
        assertEquals("MATCHED", matched.status(), () -> recon.differences(merchantId, matched.id(), 1, 50).toString());
        assertEquals(0, matched.differenceCount());
        assertEquals(5, matched.paymentCount());
        assertEquals(3, matched.refundCount());

        bill.set(TradeBillFixtures.verified(billText(false)));
        var different = recon.run(merchantId, yesterday);
        assertEquals("DIFFERENCES", different.status());
        var diffs = recon.differences(merchantId, different.id(), 1, 50);
        assertTrue(diffs.stream().anyMatch(d -> d.code().equals("MISSING_BILL")
                && d.referenceNo().equals("SF-A-PAY")), diffs::toString);
        assertTrue(diffs.stream().anyMatch(d -> d.code().equals("REFUND_DATE_OR_BILL_REVIEW")
                && d.referenceNo().equals("SF-C-REJECT-R")), diffs::toString);
        // A mock payment appearing on a bill has no real local counterpart.
        assertTrue(diffs.stream().anyMatch(d -> d.code().equals("MISSING_LOCAL")
                && d.referenceNo().equals("SF-M-PAY")), diffs::toString);
        assertTrue(diffs.stream().noneMatch(d -> d.code().equals("DUPLICATE_LOCAL_PAYMENT")),
                diffs::toString);
    }

    /** Full bill, or one missing A's payment + C's reject refund, plus a mock row. */
    private String billText(boolean full) {
        List<String> rows = new java.util.ArrayList<>();
        if (full) rows.add(TradeBillFixtures.row(yesterday, "SF-A-PAY", "WX-A", null, null, "SUCCESS", "100.00"));
        rows.add(TradeBillFixtures.row(yesterday, "SF-B-PAY", "WX-B", null, null, "SUCCESS", "80.00"));
        rows.add(TradeBillFixtures.row(yesterday, "SF-B-TOPUP", "WX-B2", null, null, "SUCCESS", "20.00"));
        rows.add(TradeBillFixtures.row(yesterday, "SF-C-PAY", "WX-C", null, null, "SUCCESS", "60.00"));
        rows.add(TradeBillFixtures.row(yesterday, "SF-N-PAY", "WX-N", null, null, "SUCCESS", "50.00"));
        if (!full) rows.add(TradeBillFixtures.row(yesterday, "SF-M-PAY", "MOCK-1", null, null, "SUCCESS", "70.00"));
        rows.add(TradeBillFixtures.row(yesterday, "SF-A-PAY", "WX-A", "SF-A-DIFF-R", "WXR-A-DIFF", "SUCCESS", "10.00"));
        rows.add(TradeBillFixtures.row(yesterday, "SF-A-PAY", "WX-A", "SF-A-AFTER-R", "WXR-A-AFTER", "SUCCESS", "30.00"));
        if (full) rows.add(TradeBillFixtures.row(yesterday, "SF-C-PAY", "WX-C", "SF-C-REJECT-R", "WXR-C", "SUCCESS", "60.00"));
        String summary = full
                ? TradeBillFixtures.summary(8, "310.00", "100.00")
                : TradeBillFixtures.summary(7, "280.00", "40.00");
        return TradeBillFixtures.header() + "\n" + String.join("\n", rows) + "\n" + summary;
    }

    private void seed() {
        jdbc = new JdbcTemplate(new DriverManagerDataSource(
                MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword()));
        Flyway.configure().dataSource(jdbc.getDataSource())
                .locations("classpath:db/migration").cleanDisabled(false).load().clean();
        Flyway.configure().dataSource(jdbc.getDataSource())
                .locations("classpath:db/migration").load().migrate();

        yesterday = LocalDate.now(ZoneId.of("Asia/Shanghai")).minusDays(1);
        ts = yesterday.atTime(10, 0);
        LocalDateTime today = yesterday.plusDays(1).atTime(10, 0);

        jdbc.update("INSERT INTO sys_merchant(merchant_code,merchant_name,status) VALUES('share-finance','分享财务测试商家',1)");
        merchantId = id("SELECT id FROM sys_merchant WHERE merchant_code='share-finance'");
        jdbc.update("""
                INSERT INTO sys_staff(merchant_id,username,password_hash,display_name,status,failed_login_count,password_changed_at)
                VALUES(?,'actor','test-only-hash','actor',1,0,NOW(3))
                """, merchantId);
        staffId = id("SELECT id FROM sys_staff WHERE merchant_id=?", merchantId);
        jdbc.update("INSERT INTO customer(merchant_id,customer_no,wx_openid,display_name,status) VALUES(?,'SF-CUST','sf-openid','财务客户',1)",
                merchantId);
        customerId = id("SELECT id FROM customer WHERE merchant_id=?", merchantId);
        jdbc.update("""
                INSERT INTO product(merchant_id,style_code,product_name,cover_image_url,status,deleted,base_price,visibility)
                VALUES(?,'SF-STYLE','财务测试商品','https://img.example/cover.png',1,0,0.00,'SHARE_ONLY')
                """, merchantId);
        productId = id("SELECT id FROM product WHERE merchant_id=?", merchantId);
        jdbc.update("INSERT INTO product_sku(merchant_id,product_id,sku_code,color_name,size_name,status) VALUES(?,?,'SF-SKU','黑色','M',1)",
                merchantId, productId);
        skuId = id("SELECT id FROM product_sku WHERE merchant_id=?", merchantId);
        jdbc.update("INSERT INTO warehouse(merchant_id,warehouse_code,warehouse_name,status,is_default,sort_order) VALUES(?,'SF-WH','财务测试仓',1,1,0)",
                merchantId);
        warehouseId = id("SELECT id FROM warehouse WHERE merchant_id=?", merchantId);
        jdbc.update("INSERT INTO share_link(merchant_id,product_id,share_code,title,status,created_by) VALUES(?,?,'SF-LINK-CODE','财务卡片','ENABLED',?)",
                merchantId, productId, staffId);
        linkId = id("SELECT id FROM share_link WHERE merchant_id=?", merchantId);

        // A: prepaid 100, approved 90, price-diff refund 10, aftersale refund 30.
        long orderA = salesOrder("SF-ORDER-A", "PAID", "UNFULFILLED", "SHARE", "90.00");
        long shareA = shareOrder("sf-a", "PAID", "100.00", "90.00", "100.00", orderA);
        long payA = sharePayment(shareA, 1, "INITIAL", "SF-A-PAY", "WX-A", "100.00", "WECHAT");
        shareRefund(shareA, payA, "SF-A-DIFF-R", "WXR-A-DIFF", "10.00", "PRICE_DIFF", "SUCCESS", 0, ts);
        shareRefund(shareA, payA, "SF-A-AFTER-R", "WXR-A-AFTER", "30.00", "AFTERSALE", "SUCCESS", 0, ts);

        // B: prepaid 80 + top-up 20, approved 100; in-flight price-diff refunds
        // created today so they stay out of yesterday's reconciliation window.
        long orderB = salesOrder("SF-ORDER-B", "PAID", "UNFULFILLED", "SHARE", "100.00");
        long shareB = shareOrder("sf-b", "PAID", "80.00", "100.00", "100.00", orderB);
        long payB = sharePayment(shareB, 1, "INITIAL", "SF-B-PAY", "WX-B", "80.00", "WECHAT");
        sharePayment(shareB, 2, "PRICE_DIFF", "SF-B-TOPUP", "WX-B2", "20.00", "WECHAT");
        shareRefund(shareB, payB, "SF-B-PEND-R", null, "4.00", "PRICE_DIFF", "PENDING", 0, today);
        shareRefund(shareB, payB, "SF-B-SUP-R", null, "6.00", "PRICE_DIFF", "ABNORMAL", 1, today);
        shareRefund(shareB, payB, "SF-B-CLOSED-R", null, "7.00", "PRICE_DIFF", "CLOSED", 0, today);

        // C: prepaid 60, rejected, full refund, never converted.
        long shareC = shareOrder("sf-c", "REJECTED", "60.00", null, "60.00", null);
        long payC = sharePayment(shareC, 1, "INITIAL", "SF-C-PAY", "WX-C", "60.00", "WECHAT");
        shareRefund(shareC, payC, "SF-C-REJECT-R", "WXR-C", "60.00", "REJECT", "SUCCESS", 0, ts);

        // M: mock prepay + mock reject refund; no real cash anywhere.
        long shareM = shareOrder("sf-m", "REJECTED", "70.00", null, "70.00", null);
        long payM = sharePayment(shareM, 1, "INITIAL", "SF-M-PAY", "MOCK-1", "70.00", "MOCK");
        shareRefund(shareM, payM, "SF-M-REJECT-R", "MOCK-R1", "70.00", "REJECT", "SUCCESS", 0, ts);

        // N: normal order paid 50, shipped; refund rows in mixed states.
        long orderN = salesOrder("SF-ORDER-N", "SHIPPED", "SHIPPED", "NORMAL", "50.00");
        jdbc.update("""
                INSERT INTO payment_transaction(merchant_id,order_id,customer_id,payment_channel,attempt_no,
                    out_trade_no,transaction_id,amount,currency,status,success_time,created_at)
                VALUES(?,?,?,'WECHAT',1,'SF-N-PAY','WX-N',50.00,'CNY','SUCCESS',?,?)
                """, merchantId, orderN, customerId, ts, ts);
        long payN = id("SELECT id FROM payment_transaction WHERE merchant_id=? AND out_trade_no='SF-N-PAY'", merchantId);
        normalRefund(payN, "SF-N-CLOSED-R", "sf-n-closed", "5.00", "CLOSED", 0, today);
        normalRefund(payN, "SF-N-SUP-R", "sf-n-sup", "3.00", "PROCESSING", 1, today);
        normalRefund(payN, "SF-N-CREATING-R", "sf-n-creating", "2.00", "CREATING", 0, today);
    }

    private long salesOrder(String orderNo, String orderStatus, String fulfillment, String source, String amount) {
        jdbc.update("""
                INSERT INTO sales_order(merchant_id,order_no,customer_id,address_id,warehouse_id,
                    fulfillment_mode,source,idempotency_key,order_status,payment_status,fulfillment_status,
                    item_amount,shipping_fee,payable_amount,paid_amount,recipient_name_snapshot,
                    recipient_phone_snapshot,address_snapshot,created_at,payment_deadline_at,paid_at)
                VALUES(?,?,?,0,?,'SINGLE',?,? ,?,'PAID',?, ?,0.00,?,?, '张三','13800138000',
                    CAST('{"province":"北京市","city":"北京市","district":"朝阳区","detailAddress":"望京街1号"}' AS JSON),
                    ?,?,?)
                """, merchantId, orderNo, customerId, warehouseId, source, "idem-" + orderNo,
                orderStatus, fulfillment, new BigDecimal(amount), new BigDecimal(amount),
                new BigDecimal(amount), ts, ts.plusMinutes(15), ts);
        return id("SELECT id FROM sales_order WHERE merchant_id=? AND order_no=?", merchantId, orderNo);
    }

    private long shareOrder(String key, String status, String amountInput, String approved,
                            String paidAmount, Long salesOrderId) {
        jdbc.update("""
                INSERT INTO share_order(merchant_id,share_link_id,customer_id,product_id,sku_id,quantity,
                    amount_input,amount_approved,freight,address_snapshot,status,idempotency_key,
                    sales_order_id,paid_amount,paid_at,created_at)
                VALUES(?,?,?,?,?,1,?,?,0.00,
                    CAST('{"province":"北京市","city":"北京市","district":"朝阳区","detailAddress":"望京街1号"}' AS JSON),
                    ?,?,?,?,?,?)
                """, merchantId, linkId, customerId, productId, skuId,
                new BigDecimal(amountInput), approved == null ? null : new BigDecimal(approved),
                status, key, salesOrderId, new BigDecimal(paidAmount), ts, ts);
        return id("SELECT id FROM share_order WHERE merchant_id=? AND idempotency_key=?", merchantId, key);
    }

    private long sharePayment(long shareOrderId, int attempt, String purpose, String outTradeNo,
                              String transactionId, String amount, String channel) {
        jdbc.update("""
                INSERT INTO share_payment_transaction(merchant_id,share_order_id,customer_id,purpose,attempt_no,
                    out_trade_no,transaction_id,amount,currency,payment_channel,status,success_time,created_at)
                VALUES(?,?,?,?,?,?,?,?, 'CNY',?,'SUCCESS',?,?)
                """, merchantId, shareOrderId, customerId, purpose, attempt, outTradeNo, transactionId,
                new BigDecimal(amount), channel, ts, ts);
        return id("SELECT id FROM share_payment_transaction WHERE out_trade_no=?", outTradeNo);
    }

    private void shareRefund(long shareOrderId, long sharePaymentId, String outRefundNo, String refundId,
                             String amount, String type, String status, int superseded, LocalDateTime createdAt) {
        jdbc.update("""
                INSERT INTO share_payment_refund(merchant_id,share_order_id,share_payment_id,out_refund_no,
                    refund_id,amount,reason,refund_type,status,superseded,created_at)
                VALUES(?,?,?,?,?,?,'财务测试退款',?,?,?,?)
                """, merchantId, shareOrderId, sharePaymentId, outRefundNo, refundId,
                new BigDecimal(amount), type, status, superseded, createdAt);
    }

    private void normalRefund(long paymentId, String outRefundNo, String key, String amount,
                              String status, int superseded, LocalDateTime createdAt) {
        jdbc.update("""
                INSERT INTO payment_refund(merchant_id,payment_id,operator_id,idempotency_key,out_refund_no,
                    amount,reason,status,superseded,created_at)
                VALUES(?,?,?,?,?,?,'财务测试退款',?,?,?)
                """, merchantId, paymentId, staffId, key, outRefundNo,
                new BigDecimal(amount), status, superseded, createdAt);
    }

    private long id(String sql, Object... args) {
        Long value = jdbc.queryForObject(sql, Long.class, args);
        assertNotNull(value);
        return value;
    }

    private static void assertMoney(String expected, BigDecimal actual) {
        assertNotNull(actual);
        assertEquals(0, new BigDecimal(expected).compareTo(actual),
                () -> "expected " + expected + " but was " + actual);
    }
}
