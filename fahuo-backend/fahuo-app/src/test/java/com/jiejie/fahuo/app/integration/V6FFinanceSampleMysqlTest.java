package com.jiejie.fahuo.app.integration;

import com.jiejie.fahuo.app.service.AdminAnalyticsService;
import com.jiejie.fahuo.app.service.AdminCostService;
import com.jiejie.fahuo.app.service.AdminFinanceCenterService;
import com.jiejie.fahuo.system.service.OperationLogService;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.MySQLContainer;

import javax.sql.DataSource;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.sql.Connection;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/**
 * V6 F group (Issue #101: V6-05/07/11/24/26/27) fixed-sample contract.
 *
 * One fixed sample set, three calibers that must stay reconcilable without
 * deleting real receipts:
 *   cash flow      = every real SUCCESS payment/refund (mock excluded),
 *                    including abnormal receipts (split payment D1,
 *                    payment-review late receipt A1);
 *   effective      = analytics NORMAL cohort only (single exact normal
 *                    payment, or a settled share conversion);
 *   cost cohort    = payment_status=PAID in window; it does NOT re-check
 *                    the payment shape, so D1/D2 are known-cost orders
 *                    there while analytics excludes them (V6-26 divergence,
 *                    pinned here, not silently "fixed" without a caliber
 *                    decision).
 *
 * Sample table (all yesterday; amounts CNY):
 *   N1 normal shipped 100, SUCCESS refund 30 (historical), cost 60
 *   N2 normal waiting  80, PROCESSING refund 20 live + 20 superseded, cost 40
 *   N3 normal waiting  70, CLOSED refund 70 only, cost 35
 *   N6 normal shipped  45, PROCESSING refund 5 (in flight), cost 20
 *   D1 split payment  100 (50+50 SUCCESS), PAID, cost 55   [anomalous shape]
 *   D2 no payment row  60, PAID flag only, cost 30         [anomalous shape]
 *   A1 PAYMENT_REVIEW  55, SUCCESS receipt 55              [abnormal receipt]
 *   S1 share conv.     90 (prepay 100, PRICE_DIFF 10 SUCCESS,
 *                         AFTERSALE 30 SUCCESS), cost 50
 *   S2 share conv.    100 (80+20 top-up; PRICE_DIFF PENDING 4 live,
 *                         ABNORMAL 6 superseded, CLOSED 7), cost 60
 *   S5 share conv.     50, AFTERSALE CLOSED 50 live, cost 25
 *   S6 share conv.     40, AFTERSALE PROCESSING 15 superseded + 15 rebuilt
 *                         live, cost 22
 *   S7 share conv.     35, AFTERSALE PROCESSING 9 superseded only, cost 18
 *   S8 share conv.     33, AFTERSALE CLOSED 33 live, cost 17
 *   S3 share rejected  60 prepay, REJECT 60 SUCCESS (no sales order)
 *   S4 share mock      70 MOCK prepay, REJECT 59 SUCCESS + 11 PENDING
 *                         (mock money must enter no caliber)
 */
class V6FFinanceSampleMysqlTest {
    // Testcontainers by default (CI); an isolated scratch MySQL can be
    // injected with -Dv6f.test.jdbc.url/user/password (Apollo runs, where
    // the test user has no Docker access). Never a business database:
    // seedBase() Flyway-cleans the schema it is given.
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.4")
            .withDatabaseName("fahuo_v6f_it").withUsername("test").withPassword("test")
            .withEnv("MYSQL_ROOT_HOST", "%");

    private static String[] jdbcTarget() {
        String url = System.getProperty("v6f.test.jdbc.url");
        if (url != null && !url.isBlank())
            return new String[]{url, System.getProperty("v6f.test.jdbc.user", "test"),
                    System.getProperty("v6f.test.jdbc.password", "test")};
        if (!MYSQL.isRunning()) MYSQL.start();
        return new String[]{MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword()};
    }

    private JdbcTemplate jdbc;
    private long merchantId, staffId, customerId, productId, skuId, warehouseId, linkId;
    private LocalDate yesterday;
    private LocalDateTime ts;

    @Test
    void fixedSampleAlignsCashEffectiveAndCostCalibers() {
        seedBase();
        seedSample();
        var manager = new DataSourceTransactionManager(jdbc.getDataSource());
        var logs = new OperationLogService(jdbc);
        var finance = new AdminFinanceCenterService(jdbc, manager, logs);
        var analytics = new AdminAnalyticsService(jdbc, manager, logs);
        var cost = new AdminCostService(jdbc, manager, logs);

        // ---- V6-05 cash flow: abnormal real receipts stay in cash. ----
        var overview = finance.overview(merchantId);
        // normal 100+80+70+45+100(D1 split)+55(A1 review)=450;
        // share WECHAT 100+100+50+40+35+33+60(S3)=418; mock 70 excluded.
        assertMoney("868.00", overview.receipts());
        // normal SUCCESS 30; share non-mock SUCCESS 10+30+60=100; mock out.
        assertMoney("130.00", overview.refunds());
        assertMoney("738.00", overview.netReceipts());

        // ---- V6-24 unconfirmed refunds: live in-flight only, once. ----
        // normal live 20(N2 rebuilt)+5(N6)=25; share live non-mock
        // 4(S2)+15(S6 rebuilt)=19. Superseded (20/6/15/9), CLOSED
        // (70/7/50/33) and mock PENDING 11 must not count.
        assertMoney("44.00", overview.unconfirmedRefunds());

        // ---- V6-05/07 analytics effective cohort + shipment对照. ----
        var dash = analytics.dashboard(merchantId, yesterday, yesterday);
        assertEquals(13, dash.created());
        assertEquals(10, dash.normalPaid());          // D1/D2/A1 excluded
        assertMoney("643.00", dash.orderPaid());
        assertMoney("60.00", dash.cohortRefunds());   // N1 30 + S1 aftersale 30
        assertEquals(2, dash.refundedOrders());
        assertEquals(15, dash.successTransactions()); // 7 normal + 8 share WECHAT rows, mock excluded
        assertMoney("868.00", dash.receipts());       // same cash as finance
        // Actual shipment: N1 (historical SUCCESS refund) and N6 (in-flight
        // refund) already shipped, so they are shipped, not waiting/blocked.
        assertEquals(2, dash.shipped());
        assertEquals(10, dash.waitingShipment());
        // Blocked mirrors the shipment guard (any normal refund row; share
        // AFTERSALE superseded=0 any status): N2,N3,S1,S5(CLOSED live),
        // S6(rebuilt live),S8(CLOSED live)=6. S7 superseded-only and S2
        // price-diff do not block; D1/D2 have no refund row.
        assertEquals(6, dash.blockedShipment());
        // Pending count agrees with finance amount population: 2+2 rows.
        assertEquals(4, dash.pendingRefunds());
        assertEquals(1, dash.paymentReview());

        var rankings = analytics.rankings(merchantId, yesterday, yesterday);
        assertEquals(1, rankings.customers().size());
        assertMoney("643.00", rankings.customers().get(0).paid());
        assertMoney("60.00", rankings.customers().get(0).refunded());

        // ---- V6-26 cost cohort on the same sample. ----
        var report = cost.report(merchantId, yesterday, yesterday);
        assertEquals(13, report.orders());            // incl. D1/D2/A1
        assertMoney("858.00", report.paid());         // 643 + D1 100 + D2 60 + A1 55
        assertMoney("60.00", report.refunded());      // same refund rule as analytics
        assertEquals(12, report.knownOrders());
        assertEquals(1, report.excludedOrders());     // A1 PAYMENT_REVIEW
        assertMoney("743.00", report.knownNetReceipts());
        assertMoney("432.00", report.knownNetCost());
        assertMoney("311.00", report.knownContribution());

        // Bridges (the point of V6-05/26): every difference is named, no
        // real receipt is deleted to make the calibers agree.
        // cash net 738 = effective net (643-60=583) + D1 split 100 + A1 55.
        assertMoney("155.00", overview.netReceipts()
                .subtract(dash.orderPaid().subtract(dash.cohortRefunds())));
        // cost known net 743 = effective net 583 + D1 100 + D2 60
        // (cost cohort does not re-check payment shape: pinned divergence).
        assertMoney("160.00", report.knownNetReceipts()
                .subtract(dash.orderPaid().subtract(dash.cohortRefunds())));
        // cost known net 743 = cash net 738 + D2 60 (no cash row) - A1 55.
        assertMoney("5.00", report.knownNetReceipts().subtract(overview.netReceipts()));

        var orders = cost.orders(merchantId, yesterday, yesterday, 1, 20).items();
        assertEquals(13, orders.size());
        var byNo = new java.util.HashMap<String, AdminCostService.OrderCost>();
        orders.forEach(o -> byNo.put(o.orderNo(), o));
        assertNull(byNo.get("V6F-D1").excludedReason());   // cost includes split
        assertNull(byNo.get("V6F-D2").excludedReason());   // cost includes no-pay
        assertEquals("PAYMENT_REVIEW", byNo.get("V6F-A1").excludedReason());
        assertMoney("30.00", byNo.get("V6F-S1").refunded()); // aftersale only
        assertMoney("0.00", byNo.get("V6F-S2").refunded());  // price-diff not again
        assertMoney("10.00", byNo.get("V6F-N1").contribution()); // 100-30-60
    }

    /**
     * V6-11/V6-27 measurement first: query count, execution plan and elapsed
     * time as order/order-line volume grows (10 -> 100 -> 500 orders,
     * 2 lines each). No production change is made from this alone; the
     * printed V6F-PERF lines are the evidence for the report.
     */
    @Test
    void performanceScalesWithoutJavaSideNPlusOne() {
        seedBase();
        var counter = new AtomicLong();
        DataSource counting = counting(jdbc.getDataSource(), counter);
        var countingJdbc = new JdbcTemplate(counting);
        var manager = new DataSourceTransactionManager(counting);
        var logs = new OperationLogService(countingJdbc);
        var finance = new AdminFinanceCenterService(countingJdbc, manager, logs);
        var analytics = new AdminAnalyticsService(countingJdbc, manager, logs);
        var cost = new AdminCostService(countingJdbc, manager, logs);

        long[] dashboardQueries = new long[3];
        long[] rankingsQueries = new long[3];
        long[] costQueries = new long[3];
        long[] financeQueries = new long[3];
        int[] scales = {10, 100, 500};
        int seeded = 0;
        for (int s = 0; s < scales.length; s++) {
            seedPerfOrders(seeded, scales[s]);
            seeded = scales[s];
            // warm-up once, then median of 3
            analytics.dashboard(merchantId, yesterday, yesterday);
            dashboardQueries[s] = measure(counter, "dashboard", scales[s],
                    () -> analytics.dashboard(merchantId, yesterday, yesterday));
            rankingsQueries[s] = measure(counter, "rankings", scales[s],
                    () -> analytics.rankings(merchantId, yesterday, yesterday));
            costQueries[s] = measure(counter, "costReport", scales[s],
                    () -> cost.report(merchantId, yesterday, yesterday));
            financeQueries[s] = measure(counter, "financeOverview", scales[s],
                    () -> finance.overview(merchantId));
            var dash = analytics.dashboard(merchantId, yesterday, yesterday);
            assertEquals(scales[s], dash.normalPaid());
            assertMoney(scales[s] * 10 + ".00", dash.orderPaid());
            var report = cost.report(merchantId, yesterday, yesterday);
            assertEquals(scales[s], report.knownOrders());
        }
        // Java-side query count is constant in order/line volume: the cost
        // is inside SQL (correlated subqueries per cohort order), not N+1
        // round trips. Exact counts pin the current shape.
        for (int s = 1; s < scales.length; s++) {
            assertEquals(dashboardQueries[0], dashboardQueries[s], "dashboard queries");
            assertEquals(rankingsQueries[0], rankingsQueries[s], "rankings queries");
            assertEquals(costQueries[0], costQueries[s], "cost queries");
            assertEquals(financeQueries[0], financeQueries[s], "finance queries");
        }
        System.out.printf("V6F-PERF queries dashboard=%d rankings=%d costReport=%d financeOverview=%d%n",
                dashboardQueries[0], rankingsQueries[0], costQueries[0], financeQueries[0]);

        explain("analyticsWindow",
                "EXPLAIN SELECT COUNT(*) FROM sales_order o WHERE o.merchant_id=? AND o.paid_at>=? AND o.paid_at<? AND o.payment_status='PAID'",
                merchantId, yesterday.atStartOfDay(), yesterday.plusDays(1).atStartOfDay());
        explain("costCohortDeduct",
                "EXPLAIN SELECT o.id,(SELECT COALESCE(SUM(-t.on_hand_delta),0) FROM inventory_txn t WHERE t.merchant_id=o.merchant_id AND t.reference_type='SALES_ORDER' AND t.reference_id=o.id AND t.txn_type='DEDUCT') FROM sales_order o WHERE o.merchant_id=? AND o.paid_at>=? AND o.paid_at<? AND o.payment_status='PAID'",
                merchantId, yesterday.atStartOfDay(), yesterday.plusDays(1).atStartOfDay());
        explain("rankingsItems",
                "EXPLAIN SELECT i.product_id,SUM(i.line_amount) FROM sales_order_item i JOIN sales_order o ON o.merchant_id=i.merchant_id AND o.id=i.order_id WHERE o.merchant_id=? AND o.paid_at>=? AND o.paid_at<? GROUP BY i.product_id",
                merchantId, yesterday.atStartOfDay(), yesterday.plusDays(1).atStartOfDay());
    }

    private long measure(AtomicLong counter, String name, int scale, Runnable run) {
        long queries = -1;
        List<Long> millis = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            counter.set(0);
            long start = System.nanoTime();
            run.run();
            millis.add((System.nanoTime() - start) / 1_000_000);
            queries = counter.get();
        }
        millis.sort(Long::compareTo);
        System.out.printf("V6F-PERF scale=%d orders lines=%d %s queries=%d medianMs=%d runsMs=%s%n",
                scale, scale * 2, name, queries, millis.get(1), millis);
        return queries;
    }

    private void explain(String name, String sql, Object... args) {
        jdbc.query(sql, (org.springframework.jdbc.core.RowCallbackHandler) r -> {
            StringBuilder line = new StringBuilder("V6F-EXPLAIN ").append(name);
            for (int i = 1; i <= r.getMetaData().getColumnCount(); i++)
                line.append(' ').append(r.getMetaData().getColumnLabel(i))
                        .append('=').append(r.getString(i));
            System.out.println(line);
        }, args);
    }

    /** Counts statement preparations through the services' DataSource. */
    private static DataSource counting(DataSource delegate, AtomicLong counter) {
        InvocationHandler dsHandler = (proxy, method, args) -> {
            Object result = method.invoke(delegate, args);
            if (result instanceof Connection connection) {
                InvocationHandler connHandler = (p2, m2, a2) -> {
                    if (m2.getName().startsWith("prepare") || m2.getName().equals("createStatement")
                            || m2.getName().equals("nativeSQL"))
                        counter.incrementAndGet();
                    return m2.invoke(connection, a2);
                };
                return Proxy.newProxyInstance(V6FFinanceSampleMysqlTest.class.getClassLoader(),
                        new Class<?>[]{Connection.class}, connHandler);
            }
            return result;
        };
        return (DataSource) Proxy.newProxyInstance(V6FFinanceSampleMysqlTest.class.getClassLoader(),
                new Class<?>[]{DataSource.class}, dsHandler);
    }

    // ---------- seeding ----------

    private void seedBase() {
        String[] target = jdbcTarget();
        jdbc = new JdbcTemplate(new DriverManagerDataSource(target[0], target[1], target[2]));
        Flyway.configure().dataSource(jdbc.getDataSource())
                .locations("classpath:db/migration").cleanDisabled(false).load().clean();
        Flyway.configure().dataSource(jdbc.getDataSource())
                .locations("classpath:db/migration").load().migrate();
        yesterday = LocalDate.now(ZoneId.of("Asia/Shanghai")).minusDays(1);
        ts = yesterday.atTime(10, 0);
        jdbc.update("INSERT INTO sys_merchant(merchant_code,merchant_name,status) VALUES('v6f','V6F测试商家',1)");
        merchantId = id("SELECT id FROM sys_merchant WHERE merchant_code='v6f'");
        jdbc.update("INSERT INTO sys_staff(merchant_id,username,password_hash,display_name,status,failed_login_count,password_changed_at) VALUES(?,'actor','test-only-hash','actor',1,0,NOW(3))", merchantId);
        staffId = id("SELECT id FROM sys_staff WHERE merchant_id=?", merchantId);
        jdbc.update("INSERT INTO customer(merchant_id,customer_no,wx_openid,display_name,status) VALUES(?,'V6F-CUST','v6f-openid','客户',1)", merchantId);
        customerId = id("SELECT id FROM customer WHERE merchant_id=?", merchantId);
        jdbc.update("INSERT INTO product(merchant_id,style_code,product_name,cover_image_url,status,deleted,base_price,visibility) VALUES(?,'V6F-STYLE','商品','https://img.example/c.png',1,0,0.00,'SHARE_ONLY')", merchantId);
        productId = id("SELECT id FROM product WHERE merchant_id=?", merchantId);
        jdbc.update("INSERT INTO product_sku(merchant_id,product_id,sku_code,color_name,size_name,status) VALUES(?,?,'V6F-SKU','黑色','M',1)", merchantId, productId);
        skuId = id("SELECT id FROM product_sku WHERE merchant_id=?", merchantId);
        jdbc.update("INSERT INTO warehouse(merchant_id,warehouse_code,warehouse_name,status,is_default,sort_order) VALUES(?,'V6F-WH','仓',1,1,0)", merchantId);
        warehouseId = id("SELECT id FROM warehouse WHERE merchant_id=?", merchantId);
        jdbc.update("INSERT INTO share_link(merchant_id,product_id,share_code,title,status,created_by) VALUES(?,?,'V6F-LINK','卡片','ENABLED',?)", merchantId, productId, staffId);
        linkId = id("SELECT id FROM share_link WHERE merchant_id=?", merchantId);
    }

    private void seedSample() {
        // N1 shipped, historical SUCCESS refund
        long n1 = salesOrder("V6F-N1", "SHIPPED", "SHIPPED", "NORMAL", "100.00", null, "60.00");
        long p1 = normalPay(n1, 1, "V6F-N1-PAY", "100.00");
        normalRefund(p1, "V6F-N1-R", "30.00", "SUCCESS", 0);
        shippedTask(n1, "V6F-N1-TRACK");
        // N2 waiting, rebuilt in-flight refund
        long n2 = salesOrder("V6F-N2", "PAID", "UNFULFILLED", "NORMAL", "80.00", null, "40.00");
        long p2 = normalPay(n2, 1, "V6F-N2-PAY", "80.00");
        normalRefund(p2, "V6F-N2-R-OLD", "20.00", "PROCESSING", 1);
        normalRefund(p2, "V6F-N2-R", "20.00", "PROCESSING", 0);
        // N3 waiting, CLOSED refund only
        long n3 = salesOrder("V6F-N3", "PAID", "UNFULFILLED", "NORMAL", "70.00", null, "35.00");
        long p3 = normalPay(n3, 1, "V6F-N3-PAY", "70.00");
        normalRefund(p3, "V6F-N3-R", "70.00", "CLOSED", 0);
        // N6 shipped, in-flight refund
        long n6 = salesOrder("V6F-N6", "SHIPPED", "SHIPPED", "NORMAL", "45.00", null, "20.00");
        long p6 = normalPay(n6, 1, "V6F-N6-PAY", "45.00");
        normalRefund(p6, "V6F-N6-R", "5.00", "PROCESSING", 0);
        shippedTask(n6, "V6F-N6-TRACK");
        // D1 split payment, D2 no payment row, A1 payment review receipt
        long d1 = salesOrder("V6F-D1", "PAID", "UNFULFILLED", "NORMAL", "100.00", null, "55.00");
        normalPay(d1, 1, "V6F-D1-PAY1", "50.00");
        normalPay(d1, 2, "V6F-D1-PAY2", "50.00");
        salesOrder("V6F-D2", "PAID", "UNFULFILLED", "NORMAL", "60.00", null, "30.00");
        long a1 = salesOrder("V6F-A1", "PAYMENT_REVIEW", "UNFULFILLED", "NORMAL", "55.00",
                "关闭后实付待核实", null);
        normalPay(a1, 1, "V6F-A1-PAY", "55.00");

        // S1 converted, price-diff + aftersale SUCCESS
        long s1o = salesOrder("V6F-S1", "PAID", "UNFULFILLED", "SHARE", "90.00", null, "50.00");
        long s1 = shareOrder("v6f-s1", "PAID", "100.00", "90.00", "100.00", s1o);
        long sp1 = sharePay(s1, 1, "INITIAL", "V6F-S1-PAY", "100.00", "WECHAT");
        shareRefund(s1, sp1, "V6F-S1-DIFF", "10.00", "PRICE_DIFF", "SUCCESS", 0);
        shareRefund(s1, sp1, "V6F-S1-AFTER", "30.00", "AFTERSALE", "SUCCESS", 0);
        // S2 converted top-up, in-flight price-diff states
        long s2o = salesOrder("V6F-S2", "PAID", "UNFULFILLED", "SHARE", "100.00", null, "60.00");
        long s2 = shareOrder("v6f-s2", "PAID", "80.00", "100.00", "100.00", s2o);
        long sp2 = sharePay(s2, 1, "INITIAL", "V6F-S2-PAY", "80.00", "WECHAT");
        sharePay(s2, 2, "PRICE_DIFF", "V6F-S2-TOPUP", "20.00", "WECHAT");
        shareRefund(s2, sp2, "V6F-S2-PEND", "4.00", "PRICE_DIFF", "PENDING", 0);
        shareRefund(s2, sp2, "V6F-S2-SUP", "6.00", "PRICE_DIFF", "ABNORMAL", 1);
        shareRefund(s2, sp2, "V6F-S2-CLOSED", "7.00", "PRICE_DIFF", "CLOSED", 0);
        // S5/S8 converted, AFTERSALE CLOSED live; S6 rebuilt; S7 superseded only
        shareConverted("V6F-S5", "50.00", "25.00", "CLOSED", 0, "50.00");
        long s6o = salesOrder("V6F-S6", "PAID", "UNFULFILLED", "SHARE", "40.00", null, "22.00");
        long s6 = shareOrder("v6f-s6", "PAID", "40.00", "40.00", "40.00", s6o);
        long sp6 = sharePay(s6, 1, "INITIAL", "V6F-S6-PAY", "40.00", "WECHAT");
        shareRefund(s6, sp6, "V6F-S6-OLD", "15.00", "AFTERSALE", "PROCESSING", 1);
        shareRefund(s6, sp6, "V6F-S6-R", "15.00", "AFTERSALE", "PROCESSING", 0);
        shareConverted("V6F-S7", "35.00", "18.00", "PROCESSING", 1, "9.00");
        shareConverted("V6F-S8", "33.00", "17.00", "CLOSED", 0, "33.00");
        // S3 rejected real, S4 mock
        long s3 = shareOrder("v6f-s3", "REJECTED", "60.00", null, "60.00", null);
        long sp3 = sharePay(s3, 1, "INITIAL", "V6F-S3-PAY", "60.00", "WECHAT");
        shareRefund(s3, sp3, "V6F-S3-REJECT", "60.00", "REJECT", "SUCCESS", 0);
        long s4 = shareOrder("v6f-s4", "REJECTED", "70.00", null, "70.00", null);
        long sp4 = sharePay(s4, 1, "INITIAL", "V6F-S4-PAY", "70.00", "MOCK");
        shareRefund(s4, sp4, "V6F-S4-REJECT", "59.00", "REJECT", "SUCCESS", 0);
        shareRefund(s4, sp4, "V6F-S4-PEND", "11.00", "REJECT", "PENDING", 0);
    }

    private void shareConverted(String no, String amount, String cost,
                                String refundStatus, int superseded, String refundAmount) {
        long order = salesOrder(no, "PAID", "UNFULFILLED", "SHARE", amount, null, cost);
        long share = shareOrder(no.toLowerCase(), "PAID", amount, amount, amount, order);
        long pay = sharePay(share, 1, "INITIAL", no + "-PAY", amount, "WECHAT");
        shareRefund(share, pay, no + "-R", refundAmount, "AFTERSALE", refundStatus, superseded);
    }

    private void seedPerfOrders(int from, int to) {
        for (int i = from; i < to; i++) {
            String no = "V6F-PERF-" + i;
            long order = salesOrder(no, "PAID", "UNFULFILLED", "NORMAL", "10.00", null, null);
            // second line + deduct of 2 units with known cost 6
            item(order, "5.00");
            deduct(order, 2, "6.00");
            normalPay(order, 1, no + "-PAY", "10.00");
        }
    }

    private long salesOrder(String no, String status, String fulfillment, String source,
                            String amount, String reviewReason, String cost) {
        jdbc.update("""
                INSERT INTO sales_order(merchant_id,order_no,customer_id,address_id,warehouse_id,
                    fulfillment_mode,source,idempotency_key,order_status,payment_status,fulfillment_status,
                    item_amount,shipping_fee,payable_amount,paid_amount,payment_review_reason,
                    recipient_name_snapshot,recipient_phone_snapshot,address_snapshot,
                    created_at,payment_deadline_at,paid_at)
                VALUES(?,?,?,0,?,'SINGLE',?,?,?,?,?, ?,0.00,?,?,?, '张三','13800138000',
                    CAST('{"province":"北京市","city":"北京市","district":"朝阳区","detailAddress":"望京街1号"}' AS JSON),
                    ?,?,?)
                """, merchantId, no, customerId, warehouseId, source, "idem-" + no,
                status, "PAID", fulfillment, new BigDecimal(amount),
                new BigDecimal(amount), new BigDecimal(amount), reviewReason,
                ts, ts.plusMinutes(15), ts);
        long orderId = id("SELECT id FROM sales_order WHERE merchant_id=? AND order_no=?", merchantId, no);
        item(orderId, amount);
        if (cost != null) deduct(orderId, 1, cost);
        return orderId;
    }

    private void item(long orderId, String lineAmount) {
        jdbc.update("""
                INSERT INTO sales_order_item(merchant_id,order_id,product_id,sku_id,
                    product_name_snapshot,style_code_snapshot,sku_code_snapshot,
                    specification_snapshot,unit_price,quantity,line_amount,
                    price_source_snapshot,price_quote_snapshot,created_at)
                VALUES(?,?,?,?, '商品','V6F-STYLE','V6F-SKU',CAST('{}' AS JSON),?,1,?,
                    'BASE',CAST('{}' AS JSON),?)
                """, merchantId, orderId, productId, skuId,
                new BigDecimal(lineAmount), new BigDecimal(lineAmount), ts);
    }

    private void deduct(long orderId, long qty, String cost) {
        jdbc.update("""
                INSERT INTO inventory_txn(merchant_id,warehouse_id,sku_id,txn_type,
                    on_hand_delta,reserved_delta,reference_type,reference_id,created_at)
                VALUES(?,?,?,'DEDUCT',?,0,'SALES_ORDER',?,?)
                """, merchantId, warehouseId, skuId, -qty, orderId, ts);
        long flowId = id("SELECT id FROM inventory_txn WHERE merchant_id=? AND reference_type='SALES_ORDER' AND reference_id=? AND txn_type='DEDUCT'",
                merchantId, orderId);
        jdbc.update("""
                INSERT INTO inventory_cost_flow(flow_id,merchant_id,quantity_before,quantity_after,
                    cost_before,cost_delta,cost_after,basis,created_at)
                VALUES(?,?,100,?,?,?,0,'FIFO',?)
                """, flowId, merchantId, 100 - qty, new BigDecimal(cost),
                new BigDecimal(cost).negate(), ts);
    }

    private void shippedTask(long orderId, String tracking) {
        jdbc.update("""
                INSERT INTO shipping_task(merchant_id,order_id,warehouse_id,status,carrier_code,
                    tracking_no,created_by,shipped_by,shipped_at,created_at)
                VALUES(?,?,?,'SHIPPED','yuantong',?,?,?,?,?)
                """, merchantId, orderId, warehouseId, tracking, staffId, staffId,
                ts.plusHours(2), ts);
    }

    private long normalPay(long orderId, int attempt, String no, String amount) {
        jdbc.update("""
                INSERT INTO payment_transaction(merchant_id,order_id,customer_id,payment_channel,attempt_no,
                    out_trade_no,transaction_id,amount,currency,status,success_time,created_at)
                VALUES(?,?,?,'WECHAT',?,?,?,?,'CNY','SUCCESS',?,?)
                """, merchantId, orderId, customerId, attempt, no, "WX-" + no,
                new BigDecimal(amount), ts, ts);
        return id("SELECT id FROM payment_transaction WHERE out_trade_no=?", no);
    }

    private void normalRefund(long paymentId, String no, String amount, String status, int superseded) {
        jdbc.update("""
                INSERT INTO payment_refund(merchant_id,payment_id,operator_id,idempotency_key,out_refund_no,
                    amount,reason,status,superseded,created_at)
                VALUES(?,?,?,?,?,?,'V6F退款',?,?,?)
                """, merchantId, paymentId, staffId, "key-" + no, no,
                new BigDecimal(amount), status, superseded, ts);
    }

    private long shareOrder(String key, String status, String input, String approved,
                            String paid, Long salesOrderId) {
        jdbc.update("""
                INSERT INTO share_order(merchant_id,share_link_id,customer_id,product_id,sku_id,quantity,
                    amount_input,amount_approved,freight,address_snapshot,status,idempotency_key,
                    sales_order_id,paid_amount,paid_at,created_at)
                VALUES(?,?,?,?,?,1,?,?,0.00,
                    CAST('{"province":"北京市","city":"北京市","district":"朝阳区","detailAddress":"望京街1号"}' AS JSON),
                    ?,?,?,?,?,?)
                """, merchantId, linkId, customerId, productId, skuId,
                new BigDecimal(input), approved == null ? null : new BigDecimal(approved),
                status, key, salesOrderId, new BigDecimal(paid), ts, ts);
        return id("SELECT id FROM share_order WHERE merchant_id=? AND idempotency_key=?", merchantId, key);
    }

    private long sharePay(long shareId, int attempt, String purpose, String no,
                          String amount, String channel) {
        jdbc.update("""
                INSERT INTO share_payment_transaction(merchant_id,share_order_id,customer_id,purpose,attempt_no,
                    out_trade_no,transaction_id,amount,currency,payment_channel,status,success_time,created_at)
                VALUES(?,?,?,?,?,?,?,?, 'CNY',?,'SUCCESS',?,?)
                """, merchantId, shareId, customerId, purpose, attempt, no, "WX-" + no,
                new BigDecimal(amount), channel, ts, ts);
        return id("SELECT id FROM share_payment_transaction WHERE out_trade_no=?", no);
    }

    private void shareRefund(long shareId, long payId, String no, String amount,
                             String type, String status, int superseded) {
        jdbc.update("""
                INSERT INTO share_payment_refund(merchant_id,share_order_id,share_payment_id,out_refund_no,
                    amount,reason,refund_type,status,superseded,created_at)
                VALUES(?,?,?,?,?, 'V6F退款',?,?,?,?)
                """, merchantId, shareId, payId, no, new BigDecimal(amount),
                type, status, superseded, ts);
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
