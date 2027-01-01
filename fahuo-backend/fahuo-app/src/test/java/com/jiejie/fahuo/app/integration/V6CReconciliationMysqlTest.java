package com.jiejie.fahuo.app.integration;

import com.jiejie.fahuo.app.service.PaymentReconciliationService;
import com.jiejie.fahuo.app.service.TradeBillFixtures;
import com.jiejie.fahuo.app.wechat.WechatBillGateway;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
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
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Issue #101 V6 C group: reconciliation alerting / missing-run / dedup
 * totals / bad-row location / refund settlement fields / amount bounds /
 * same-merchant same-day concurrency. Isolated MySQL only.
 */
@Testcontainers
class V6CReconciliationMysqlTest {
    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.4")
            .withDatabaseName("fahuo_test").withUsername("test").withPassword("test")
            .withEnv("MYSQL_ROOT_HOST", "%");

    private JdbcTemplate jdbc;
    private DataSourceTransactionManager manager;
    private long merchantId, staffId, customerId, warehouseId;
    private LocalDate yesterday;
    private LocalDateTime ts;

    @BeforeEach
    void seed() {
        jdbc = new JdbcTemplate(new DriverManagerDataSource(
                MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword()));
        Flyway.configure().dataSource(jdbc.getDataSource())
                .locations("classpath:db/migration").cleanDisabled(false).load().clean();
        Flyway.configure().dataSource(jdbc.getDataSource())
                .locations("classpath:db/migration").load().migrate();
        manager = new DataSourceTransactionManager(jdbc.getDataSource());
        yesterday = LocalDate.now(ZoneId.of("Asia/Shanghai")).minusDays(1);
        ts = yesterday.atTime(10, 0);
        jdbc.update("INSERT INTO sys_merchant(merchant_code,merchant_name,status) VALUES('v6c','V6C对账测试商家',1)");
        merchantId = id("SELECT id FROM sys_merchant WHERE merchant_code='v6c'");
        jdbc.update("""
                INSERT INTO sys_staff(merchant_id,username,password_hash,display_name,status,failed_login_count,password_changed_at)
                VALUES(?,'actor','test-only-hash','actor',1,0,NOW(3))""", merchantId);
        staffId = id("SELECT id FROM sys_staff WHERE merchant_id=?", merchantId);
        jdbc.update("INSERT INTO customer(merchant_id,customer_no,wx_openid,display_name,status) VALUES(?,'V6C-CUST','v6c-openid','客户',1)", merchantId);
        customerId = id("SELECT id FROM customer WHERE merchant_id=?", merchantId);
        jdbc.update("INSERT INTO warehouse(merchant_id,warehouse_code,warehouse_name,status,is_default,sort_order) VALUES(?,'V6C-WH','仓',1,1,0)", merchantId);
        warehouseId = id("SELECT id FROM warehouse WHERE merchant_id=?", merchantId);
    }

    // ---------- V6-04: scheduled failure must actively notify, dedupe, recover ----------
    @Test
    void scheduledFailureAlertsOnceAndRecoveryResolves() {
        var bill = new AtomicReference<WechatBillGateway.VerifiedBill>(null);
        var fail = new AtomicReference<>(true);
        var recon = service(() -> {
            if (fail.get()) throw new IllegalStateException("账单下载失败");
            return bill.get();
        });
        recon.daily();
        recon.daily(); // same merchant+date failure again: dedupe, not a second open alert
        assertEquals(2, count("SELECT COUNT(*) FROM payment_reconciliation_run WHERE merchant_id=? AND status='FAILED'"));
        assertEquals(1, count("SELECT COUNT(*) FROM payment_reconciliation_alert WHERE merchant_id=? AND bill_date=? AND alert_type='RUN_FAILED' AND status='OPEN'", yesterday));
        assertEquals(2, count("SELECT occurrence_count FROM payment_reconciliation_alert WHERE merchant_id=? AND alert_type='RUN_FAILED'"));

        // Recovery: bill now downloads and matches (empty bill, no local rows).
        fail.set(false);
        bill.set(TradeBillFixtures.verified(TradeBillFixtures.header() + "\n" + TradeBillFixtures.summary(0, "0.00", "0.00")));
        recon.daily();
        assertEquals(0, count("SELECT COUNT(*) FROM payment_reconciliation_alert WHERE merchant_id=? AND alert_type='RUN_FAILED' AND status='OPEN'"));
        assertEquals(1, count("SELECT COUNT(*) FROM payment_reconciliation_alert WHERE merchant_id=? AND alert_type='RECOVERED'"));
    }

    @Test
    void missingRunIsDetectedAndDistinguishedFromFailureAndDifferences() {
        var recon = service(() -> TradeBillFixtures.verified(
                TradeBillFixtures.header() + "\n" + TradeBillFixtures.summary(0, "0.00", "0.00")));
        // No run at all for yesterday yet.
        recon.checkMissingRuns();
        assertEquals(1, count("SELECT COUNT(*) FROM payment_reconciliation_alert WHERE merchant_id=? AND bill_date=? AND alert_type='RUN_MISSING' AND status='OPEN'", yesterday));
        var states = recon.dailyStates(merchantId, yesterday.minusDays(2), yesterday);
        assertEquals("MISSING", states.get(2).state());
        // After a successful matched run the missing alert resolves.
        recon.run(merchantId, yesterday);
        // Yesterday's missing alert resolves; older lookback dates stay open.
        assertEquals(0, count("SELECT COUNT(*) FROM payment_reconciliation_alert WHERE merchant_id=? AND bill_date=? AND alert_type='RUN_MISSING' AND status='OPEN'", yesterday));
        assertEquals("MATCHED", recon.dailyStates(merchantId, yesterday, yesterday).get(0).state());
    }

    // ---------- transient retry, bounded ----------
    @Test
    void transientDownloadFailureRetriesBoundedThenSucceeds() {
        var calls = new AtomicInteger();
        var recon = service(() -> {
            if (calls.incrementAndGet() < 3) throw new IllegalStateException("账单下载失败");
            return TradeBillFixtures.verified(TradeBillFixtures.header() + "\n" + TradeBillFixtures.summary(0, "0.00", "0.00"));
        });
        var run = recon.run(merchantId, yesterday);
        assertEquals("MATCHED", run.status());
        assertEquals(3, calls.get());
        assertEquals(3, count("SELECT attempt_count FROM payment_reconciliation_run WHERE id=?", run.id()));
    }

    @Test
    void permanentValidationFailureIsNotRetriedAndBadRowIsLocatedDesensitized() {
        // Row 2 (file line 3) has a 3-decimal amount; trade no must not leak.
        String good = TradeBillFixtures.row(yesterday, "V6C-OK", "WX-OK", null, null, "SUCCESS", "10.00");
        String bad = TradeBillFixtures.row(yesterday, "V6C-SECRET-TRADE", "WX-BAD", null, null, "SUCCESS", "10.001");
        String raw = TradeBillFixtures.header() + "\n" + good + "\n" + bad + "\n" + TradeBillFixtures.summary(2, "20.00", "0.00");
        var calls = new AtomicInteger();
        var recon = service(() -> { calls.incrementAndGet(); return TradeBillFixtures.verified(raw); });
        var run = recon.run(merchantId, yesterday);
        assertEquals("FAILED", run.status());
        assertEquals(1, calls.get(), "bad bill must not be retried immediately");
        String detail = jdbc.queryForObject("SELECT error_detail FROM payment_reconciliation_run WHERE id=?", String.class, run.id());
        assertNotNull(detail);
        assertTrue(detail.contains("line=3"), detail);
        assertTrue(detail.contains("订单金额"), detail);
        assertFalse(detail.contains("V6C-SECRET-TRADE"), detail);
        assertFalse(detail.contains("WX-BAD"), detail);
    }

    // ---------- V6-08: raw vs deduped totals ----------
    @Test
    void duplicateRowsKeepRawAndDedupedTotalsSeparate() {
        payment("V6C-P1", "WX-1", "100.00", ts);
        String row = TradeBillFixtures.row(yesterday, "V6C-P1", "WX-1", null, null, "SUCCESS", "100.00");
        String raw = TradeBillFixtures.header() + "\n" + row + "\n" + row + "\n" + TradeBillFixtures.summary(2, "200.00", "0.00");
        var run = service(() -> TradeBillFixtures.verified(raw)).run(merchantId, yesterday);
        assertEquals("DIFFERENCES", run.status());
        assertEquals(2, run.paymentCount(), "raw count includes the duplicate");
        assertMoney("200.00", run.paymentAmount());
        assertEquals(1, count("SELECT deduped_payment_count FROM payment_reconciliation_run WHERE id=?", run.id()));
        assertMoney("100.00", jdbc.queryForObject("SELECT deduped_payment_amount FROM payment_reconciliation_run WHERE id=?", BigDecimal.class, run.id()));
        assertEquals(1, count("SELECT duplicate_count FROM payment_reconciliation_run WHERE id=?", run.id()));
    }

    // ---------- V6-10: refund requested vs settled checked separately (review only) ----------
    @Test
    void refundRequestedAndSettledAmountsAreCheckedSeparately() {
        long pay = payment("V6C-P2", "WX-2", "100.00", ts);
        refund(pay, "V6C-R2", "WXR-2", "100.00");
        // 申请退款 100, 退款金额（到账）90, 充值券退款 10. Local refund is 100.
        String payRow = TradeBillFixtures.row(yesterday, "V6C-P2", "WX-2", null, null, "SUCCESS", "100.00");
        String refundRow = "`" + yesterday + " 11:00:00,`wx-payment-test,`1900000001,`WX-2,`V6C-P2,`JSAPI,`REFUND,`CNY,`WXR-2,`V6C-R2,`SUCCESS,`0.00,`100.00,`0.00,`90.00,`10.00,`0.00";
        String summary = "总交易单数,应结订单总金额,退款总金额,充值券退款总金额,手续费总金额,订单总金额,申请退款总金额\n`2,`100.00,`90.00,`10.00,`0.00,`100.00,`100.00";
        String raw = TradeBillFixtures.header() + "\n" + payRow + "\n" + refundRow + "\n" + summary;
        var recon = service(() -> TradeBillFixtures.verified(raw));
        var run = recon.run(merchantId, yesterday);
        assertEquals("DIFFERENCES", run.status(),
                () -> recon.differences(merchantId, run.id(), 1, 50).toString());
        assertTrue(recon.differences(merchantId, run.id(), 1, 50).stream()
                .anyMatch(d -> d.code().equals("REFUND_SETTLED_AMOUNT_REVIEW") && d.referenceNo().equals("V6C-R2")));
    }

    // ---------- V6-28: cumulative refund cap + amount bounds ----------
    @Test
    void cumulativeBillRefundsExceedingPaymentAreFlagged() {
        long pay = payment("V6C-P3", "WX-3", "100.00", ts);
        refund(pay, "V6C-R3A", "WXR-3A", "60.00");
        refund(pay, "V6C-R3B", "WXR-3B", "60.00");
        String raw = TradeBillFixtures.header() + "\n"
                + TradeBillFixtures.row(yesterday, "V6C-P3", "WX-3", null, null, "SUCCESS", "100.00") + "\n"
                + TradeBillFixtures.row(yesterday, "V6C-P3", "WX-3", "V6C-R3A", "WXR-3A", "SUCCESS", "60.00") + "\n"
                + TradeBillFixtures.row(yesterday, "V6C-P3", "WX-3", "V6C-R3B", "WXR-3B", "SUCCESS", "60.00") + "\n"
                + TradeBillFixtures.summary(3, "100.00", "120.00");
        var recon = service(() -> TradeBillFixtures.verified(raw));
        var run = recon.run(merchantId, yesterday);
        assertEquals("DIFFERENCES", run.status(),
                () -> recon.differences(merchantId, run.id(), 1, 50).toString());
        assertTrue(recon.differences(merchantId, run.id(), 1, 50).stream()
                .anyMatch(d -> d.code().equals("REFUND_TOTAL_EXCEEDS_PAYMENT")));
    }

    @Test
    void compareFailureStillRecordsFailedRunInsteadOfThrowing() {
        // Two near-DECIMAL(18,2)-max payments: raw sum overflows the run row.
        String big = "9999999999999999.99";
        String raw = TradeBillFixtures.header() + "\n"
                + TradeBillFixtures.row(yesterday, "V6C-BIG1", "WX-BIG1", null, null, "SUCCESS", big) + "\n"
                + TradeBillFixtures.row(yesterday, "V6C-BIG2", "WX-BIG2", null, null, "SUCCESS", big) + "\n"
                + TradeBillFixtures.summary(2, "19999999999999999.98", "0.00");
        var recon = service(() -> TradeBillFixtures.verified(raw));
        var run = recon.run(merchantId, yesterday);
        assertEquals("FAILED", run.status());
        assertEquals(1, count("SELECT COUNT(*) FROM payment_reconciliation_run WHERE merchant_id=? AND status='FAILED'"));
    }

    // ---------- V6-09: cross-day boundaries stable under DB session timezone ----------
    @Test
    void dayBoundariesAreStableAcrossSessionTimezones() {
        payment("V6C-START", "WX-S", "10.00", yesterday.atStartOfDay());
        payment("V6C-END", "WX-E", "20.00", yesterday.atTime(23, 59, 59));
        payment("V6C-NEXT", "WX-N", "30.00", yesterday.plusDays(1).atStartOfDay());
        String raw = TradeBillFixtures.header() + "\n"
                + rowAt(yesterday + " 00:00:00", "V6C-START", "WX-S", "10.00") + "\n"
                + rowAt(yesterday + " 23:59:59", "V6C-END", "WX-E", "20.00") + "\n"
                + TradeBillFixtures.summary(2, "30.00", "0.00");
        for (String tz : List.of("+00:00", "-05:00", "+08:00")) {
            // Single physical connection so SET SESSION time_zone really
            // applies to every query the service makes (V6-09).
            var single = new org.springframework.jdbc.datasource.SingleConnectionDataSource(
                    MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword(), true);
            try {
                var tzJdbc = new JdbcTemplate(single);
                tzJdbc.execute("SET SESSION time_zone='" + tz + "'");
                var gateway = new WechatBillGateway() {
                    public boolean billEnabled() { return true; }
                    public String appId() { return "wx-payment-test"; }
                    public String merchantId() { return "1900000001"; }
                    public VerifiedBill downloadTradeBill(LocalDate ignored) {
                        return TradeBillFixtures.verified(raw);
                    }
                };
                var recon = new PaymentReconciliationService(tzJdbc, gateway,
                        new DataSourceTransactionManager(single), "v6c");
                var run = recon.run(merchantId, yesterday);
                assertEquals("MATCHED", run.status(),
                        () -> tz + " " + recon.differences(merchantId, run.id(), 1, 50));
            } finally { single.destroy(); }
        }
    }

    // ---------- V6-25: same merchant+date concurrency, manual rerun trace ----------
    @Test
    void concurrentSameMerchantSameDayOnlyOneRunsAndRerunIsTraced() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var recon = service(() -> {
            entered.countDown();
            try { release.await(10, TimeUnit.SECONDS); } catch (InterruptedException e) { throw new IllegalStateException(e); }
            return TradeBillFixtures.verified(TradeBillFixtures.header() + "\n" + TradeBillFixtures.summary(0, "0.00", "0.00"));
        });
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<String> first = pool.submit(() -> recon.run(merchantId, yesterday, staffId).status());
            assertTrue(entered.await(10, TimeUnit.SECONDS));
            Future<String> second = pool.submit(() -> {
                try { return recon.run(merchantId, yesterday, staffId).status(); }
                catch (RuntimeException e) { return "REJECTED:" + e.getMessage(); }
            });
            String secondResult = second.get(15, TimeUnit.SECONDS);
            release.countDown();
            assertEquals("MATCHED", first.get(15, TimeUnit.SECONDS));
            assertTrue(secondResult.startsWith("REJECTED"), secondResult);
        } finally { pool.shutdownNow(); }
        // Manual rerun after completion is allowed and leaves operator trace.
        var rerun = recon.run(merchantId, yesterday, staffId);
        assertEquals("MATCHED", rerun.status());
        assertEquals(2, count("SELECT COUNT(*) FROM payment_reconciliation_run WHERE merchant_id=? AND trigger_source='MANUAL' AND operator_id=?", staffId));
        assertTrue(count("SELECT COUNT(*) FROM sys_operation_log WHERE merchant_id=? AND module='FINANCE' AND action='RECONCILIATION_RUN'") >= 2);
    }

    // ---------- helpers ----------
    private PaymentReconciliationService service(Supplier<WechatBillGateway.VerifiedBill> download) {
        var gateway = new WechatBillGateway() {
            public boolean billEnabled() { return true; }
            public String appId() { return "wx-payment-test"; }
            public String merchantId() { return "1900000001"; }
            public VerifiedBill downloadTradeBill(LocalDate ignored) { return download.get(); }
        };
        return new PaymentReconciliationService(jdbc, gateway, manager, "v6c");
    }

    private String rowAt(String time, String trade, String txn, String amount) {
        return "`" + time + ",`wx-payment-test,`1900000001,`" + txn + ",`" + trade
                + ",`JSAPI,`SUCCESS,`CNY,`0,`0,`,`" + amount + ",`0.00,`" + amount + ",`0.00,`0.00,`0.00";
    }

    private long payment(String outTradeNo, String txn, String amount, LocalDateTime successTime) {
        jdbc.update("""
                INSERT INTO sales_order(merchant_id,order_no,customer_id,address_id,warehouse_id,
                    fulfillment_mode,source,idempotency_key,order_status,payment_status,fulfillment_status,
                    item_amount,shipping_fee,payable_amount,paid_amount,recipient_name_snapshot,
                    recipient_phone_snapshot,address_snapshot,created_at,payment_deadline_at,paid_at)
                VALUES(?,?,?,0,?,'SINGLE','NORMAL',?,'PAID','PAID','UNFULFILLED',?,0.00,?,?, '张三','13800138000',
                    CAST('{"province":"北京市","city":"北京市","district":"朝阳区","detailAddress":"望京街1号"}' AS JSON),?,?,?)""",
                merchantId, "ORD-" + outTradeNo, customerId, warehouseId, "idem-" + outTradeNo,
                new BigDecimal(amount), new BigDecimal(amount), new BigDecimal(amount), ts, ts.plusMinutes(15), ts);
        long orderId = id("SELECT id FROM sales_order WHERE merchant_id=? AND order_no=?", merchantId, "ORD-" + outTradeNo);
        jdbc.update("""
                INSERT INTO payment_transaction(merchant_id,order_id,customer_id,payment_channel,attempt_no,
                    out_trade_no,transaction_id,amount,currency,status,success_time,created_at)
                VALUES(?,?,?,'WECHAT',1,?,?,?,'CNY','SUCCESS',?,?)""",
                merchantId, orderId, customerId, outTradeNo, txn, new BigDecimal(amount), successTime, ts);
        return id("SELECT id FROM payment_transaction WHERE merchant_id=? AND out_trade_no=?", merchantId, outTradeNo);
    }

    private void refund(long paymentId, String outRefundNo, String refundId, String amount) {
        jdbc.update("""
                INSERT INTO payment_refund(merchant_id,payment_id,operator_id,idempotency_key,out_refund_no,
                    refund_id,amount,reason,status,superseded,created_at)
                VALUES(?,?,?,?,?,?,?,'V6C测试退款','SUCCESS',0,?)""",
                merchantId, paymentId, staffId, "idem-" + outRefundNo, outRefundNo, refundId,
                new BigDecimal(amount), ts);
    }

    private long id(String sql, Object... args) {
        Long v = jdbc.queryForObject(sql, Long.class, args);
        assertNotNull(v);
        return v;
    }

    private long count(String sql, Object... args) {
        // Convenience: single ? bound to merchantId when args empty.
        Long v = args.length == 0
                ? jdbc.queryForObject(sql, Long.class, merchantId)
                : jdbc.queryForObject(sql, Long.class, args.length == 1 && sql.contains("merchant_id=?") && !sql.contains("bill_date=?")
                        ? new Object[]{merchantId, args[0]} : prependMerchantIfNeeded(sql, args));
        assertNotNull(v);
        return v;
    }

    private Object[] prependMerchantIfNeeded(String sql, Object[] args) {
        long marks = sql.chars().filter(c -> c == '?').count();
        if (marks == args.length) return args;
        Object[] out = new Object[args.length + 1];
        out[0] = merchantId;
        System.arraycopy(args, 0, out, 1, args.length);
        return out;
    }

    private static void assertMoney(String expected, BigDecimal actual) {
        assertNotNull(actual);
        assertEquals(0, new BigDecimal(expected).compareTo(actual),
                () -> "expected " + expected + " but was " + actual);
    }
}
