package com.jiejie.fahuo.app.integration;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jiejie.fahuo.app.logistics.FakeKuaidi100Client;
import com.jiejie.fahuo.app.logistics.Kuaidi100CredentialCipher;
import com.jiejie.fahuo.app.service.AdminLogisticsService;
import com.jiejie.fahuo.app.service.AdminOrderService;
import com.jiejie.fahuo.app.service.Kuaidi100AccountService;
import com.jiejie.fahuo.app.service.Kuaidi100LabelService;
import com.jiejie.fahuo.common.exception.BusinessException;
import com.jiejie.fahuo.system.service.OperationLogService;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.MySQLContainer;

import java.util.Base64;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Issue #101 V6 B group (V6-03 / V6-23): print CLAIMED lost-contact recovery
 * and independent label-order vs print UNKNOWN reconciliation.
 *
 * <p>Recovery is an audited operator attestation after physically checking
 * spool/printer/paper. It must never auto-reprint, auto-ship or turn a fresh
 * claim UNKNOWN on a timer; a late claimer receipt must not overwrite the
 * manual disposition. Label-application UNKNOWN stays on the reconcile path
 * (same provider orderId, no duplicate order) while print UNKNOWN gets its
 * own manual resolution, mirroring the package-waybill flow.
 */
class V6BPrintLogisticsRecoveryTest {

    // Isolated MySQL only: either an explicit scratch instance given by
    // -Dv6b.test.jdbc.url (Apollo private mysqld, own datadir/port), or a
    // Testcontainers MySQL where Docker is available. Never a business DB.
    private static MySQLContainer<?> container;

    private static String jdbcUrl() {
        String url = System.getProperty("v6b.test.jdbc.url");
        if (url != null && !url.isBlank()) return url;
        try {
            if (container == null) {
                container = new MySQLContainer<>("mysql:8.4")
                        .withDatabaseName("fahuo_v6b_it")
                        .withUsername("test")
                        .withPassword("test")
                        .withEnv("MYSQL_ROOT_HOST", "%");
                container.start();
            }
            return container.getJdbcUrl();
        } catch (RuntimeException | LinkageError ex) {
            Assumptions.abort("No isolated MySQL: set -Dv6b.test.jdbc.url or provide Docker");
            return null;
        }
    }

    private JdbcTemplate jdbc;
    private AdminLogisticsService logistics;
    private Kuaidi100LabelService labels;
    private FakeKuaidi100Client labelClient;
    private long merchantId;
    private long otherMerchantId;
    private long warehouseId;
    private long taskId;
    private long waybillId;
    private final long creator = 11L;
    private final long claimer = 12L;
    private final long operator = 13L;

    @BeforeEach
    void setUp() {
        jdbc = new JdbcTemplate(new DriverManagerDataSource(jdbcUrl(),
                System.getProperty("v6b.test.jdbc.user", "test"),
                System.getProperty("v6b.test.jdbc.password", "test")));
        Flyway.configure().dataSource(jdbc.getDataSource()).locations("classpath:db/migration")
                .cleanDisabled(false).load().clean();
        Flyway.configure().dataSource(jdbc.getDataSource()).locations("classpath:db/migration")
                .load().migrate();
        DataSourceTransactionManager tm = new DataSourceTransactionManager(jdbc.getDataSource());
        OperationLogService logs = new OperationLogService(jdbc);
        AdminOrderService adminOrders = new AdminOrderService(jdbc, tm, null, logs);
        logistics = new AdminLogisticsService(jdbc, tm, adminOrders, logs);
        Kuaidi100CredentialCipher cipher = new Kuaidi100CredentialCipher(
                Base64.getEncoder().encodeToString(new byte[32]));
        Kuaidi100AccountService accounts = new Kuaidi100AccountService(
                jdbc, tm, logs, cipher, new ObjectMapper());
        labelClient = new FakeKuaidi100Client();
        labels = new Kuaidi100LabelService(jdbc, tm, adminOrders, accounts, labelClient, cipher,
                logs, new ObjectMapper(), "v6b", "https://test.example/print-callback", "v6b-salt");

        jdbc.update("INSERT INTO sys_merchant(merchant_code,merchant_name) VALUES('v6b','V6B test')");
        merchantId = id("SELECT id FROM sys_merchant WHERE merchant_code='v6b'");
        jdbc.update("INSERT INTO sys_merchant(merchant_code,merchant_name) VALUES('v6bb','V6B other')");
        otherMerchantId = id("SELECT id FROM sys_merchant WHERE merchant_code='v6bb'");
        for (long staffId : new long[]{creator, claimer, operator}) {
            jdbc.update("INSERT INTO sys_staff(id,merchant_id,username,password_hash,display_name)"
                    + " VALUES(?,?,?,'test-only-hash',?)",
                    staffId, merchantId, "staff" + staffId, "staff" + staffId);
        }
        jdbc.update("INSERT INTO warehouse(merchant_id,warehouse_code,warehouse_name,status,is_default)"
                + " VALUES(?,'MAIN','主仓',1,1)", merchantId);
        warehouseId = id("SELECT id FROM warehouse WHERE merchant_id=?", merchantId);
        jdbc.update("INSERT INTO customer(merchant_id,customer_no,wx_openid,display_name,status)"
                + " VALUES(?,'v6b-buyer','v6b-buyer','buyer',1)", merchantId);
        long customerId = id("SELECT id FROM customer WHERE merchant_id=?", merchantId);
        jdbc.update("""
                INSERT INTO sales_order(merchant_id,order_no,customer_id,address_id,warehouse_id,
                    idempotency_key,order_status,payment_status,fulfillment_status,
                    item_amount,shipping_fee,payable_amount,paid_amount,
                    recipient_name_snapshot,recipient_phone_snapshot,address_snapshot,
                    created_at,payment_deadline_at,paid_at)
                VALUES(?,'V6B-ORDER-1',?,1,?,'v6b-order-key-1','PAID','PAID','UNFULFILLED',
                    50.00,0.00,50.00,50.00,'测试收件人','13900139000','{}',
                    NOW(3),NOW(3)+INTERVAL 15 MINUTE,NOW(3))
                """, merchantId, customerId, warehouseId);
        long orderId = id("SELECT id FROM sales_order WHERE merchant_id=?", merchantId);
        jdbc.update("""
                INSERT INTO payment_transaction(merchant_id,order_id,customer_id,attempt_no,
                    out_trade_no,amount,status,success_time)
                VALUES(?,?,?,1,'V6BTRADE0000000000000000000001',50.00,'SUCCESS',NOW(3))
                """, merchantId, orderId, customerId);
        jdbc.update("INSERT INTO product(merchant_id,style_code,product_name,status,deleted,base_price)"
                + " VALUES(?,'V6B-STYLE','V6B商品',1,0,50.00)", merchantId);
        long productId = id("SELECT id FROM product WHERE merchant_id=?", merchantId);
        jdbc.update("INSERT INTO product_sku(merchant_id,product_id,sku_code,color_name,size_name,status)"
                + " VALUES(?,?,'V6B-SKU','black','M',1)", merchantId, productId);
        long skuId = id("SELECT id FROM product_sku WHERE merchant_id=?", merchantId);
        jdbc.update("""
                INSERT INTO sales_order_item(merchant_id,order_id,product_id,sku_id,
                    product_name_snapshot,style_code_snapshot,sku_code_snapshot,
                    specification_snapshot,unit_price,quantity,line_amount,
                    price_source_snapshot,price_quote_snapshot)
                VALUES(?,?,?,?, 'V6B商品','V6B-STYLE','V6B-SKU','{}',50.00,1,50.00,'BASE','{}')
                """, merchantId, orderId, productId, skuId);
        long itemId = id("SELECT id FROM sales_order_item WHERE merchant_id=?", merchantId);
        jdbc.update("""
                INSERT INTO sales_order_item_reservation(merchant_id,order_id,order_item_id,
                    sku_id,warehouse_id,quantity,status)
                VALUES(?,?,?,?,?,1,'DEDUCTED')
                """, merchantId, orderId, itemId, skuId, warehouseId);
        jdbc.update("""
                INSERT INTO shipping_task(merchant_id,order_id,warehouse_id,status,created_by,packed_by,packed_at)
                VALUES(?,?,?,'PACKED',?,?,NOW(3))
                """, merchantId, orderId, warehouseId, creator, creator);
        taskId = id("SELECT id FROM shipping_task WHERE merchant_id=?", merchantId);
        jdbc.update("""
                INSERT INTO logistics_waybill(merchant_id,task_id,provider,provider_order_no,
                    carrier_code,tracking_no,status,label_sha256,created_by)
                VALUES(?,?,'EXTERNAL','ext-v6b-1','shunfeng','SF123456789','ACTIVE',?,?)
                """, merchantId, taskId, "a".repeat(64), creator);
        waybillId = id("SELECT id FROM logistics_waybill WHERE merchant_id=?", merchantId);
    }

    private long id(String sql, Object... args) {
        return jdbc.queryForObject(sql, Long.class, args);
    }

    private long claimedJob(String mode, String requestKey, int claimAgeMinutes) {
        jdbc.update("""
                INSERT INTO logistics_print_job(merchant_id,waybill_id,request_key,mode,status,
                    label_sha256,reason,created_by,claimed_by,claim_at)
                VALUES(?,?,?,?,'CLAIMED',?,'测试打印',?,?,NOW(3)-INTERVAL ? MINUTE)
                """, merchantId, waybillId, requestKey, mode, "a".repeat(64),
                creator, claimer, claimAgeMinutes);
        return id("SELECT id FROM logistics_print_job WHERE merchant_id=? AND request_key=?",
                merchantId, requestKey);
    }

    private String jobStatus(long job) {
        return jdbc.queryForObject("SELECT status FROM logistics_print_job WHERE id=?",
                String.class, job);
    }

    // ---- V6-03: stuck CLAIMED ----

    @Test
    void stuckClaimedBlocksEnqueueAndVoidUntilManuallyRecovered() {
        long job = claimedJob("CLOUD", "v6b-print-key-0001", 30);
        // Baseline defect: nobody but the claimer can close the job, CANCELLED
        // is not accepted from CLAIMED, enqueue and void stay blocked, and
        // the list gives no stale-claim reminder.
        assertThrows(BusinessException.class, () -> logistics.finish(merchantId, job, operator, "CLOUD",
                new AdminLogisticsService.Finish("UNKNOWN", "代理已中断")));
        assertThrows(BusinessException.class, () -> logistics.finish(merchantId, job, claimer, "CLOUD",
                new AdminLogisticsService.Finish("CANCELLED", "确认未打印")));
        BusinessException pending = assertThrows(BusinessException.class, () ->
                logistics.enqueue(merchantId, operator, new AdminLogisticsService.PrintCommand(
                        waybillId, "CLOUD", "v6b-print-key-0002", "补打")));
        assertEquals("LOGISTICS_PRINT_PENDING", pending.getCode());
        BusinessException inProgress = assertThrows(BusinessException.class, () ->
                logistics.voidExternal(merchantId, waybillId, operator, "外部已取消"));
        assertEquals("LOGISTICS_PRINT_IN_PROGRESS", inProgress.getCode());
        var listed = logistics.jobs(merchantId, "CLOUD", "CLAIMED", 1, 20).items();
        assertEquals(1, listed.size());
        assertTrue(listed.get(0).claimStale(), "30-minute-old claim must be flagged stale");

        // Manual recovery after physical verification: outcome UNKNOWN.
        var recovered = logistics.recoverClaimed(merchantId, job, operator,
                new AdminLogisticsService.RecoverPrint("UNKNOWN", "已查打印队列与纸面，无输出记录，结果未知"));
        assertEquals("UNKNOWN", recovered.status());
        assertEquals(claimer, recovered.claimedBy());
        assertNotNull(recovered.finishedAt());
        assertFalse(recovered.claimStale());
        // Idempotent retry of the same attestation (lost response) is safe
        // and does not write a second audit row.
        assertEquals("UNKNOWN", logistics.recoverClaimed(merchantId, job, operator,
                new AdminLogisticsService.RecoverPrint("UNKNOWN", "已查打印队列与纸面，无输出记录，结果未知")).status());
        assertEquals(1, jdbc.queryForObject("""
                SELECT COUNT(*) FROM sys_operation_log
                WHERE merchant_id=? AND action='PRINT_RECOVER' AND target_id=?
                """, Integer.class, merchantId, job));
        // A different outcome afterwards is a conflict, not a silent rewrite.
        assertThrows(BusinessException.class, () -> logistics.recoverClaimed(merchantId, job, operator,
                new AdminLogisticsService.RecoverPrint("CANCELLED", "改口确认未打印")));
        // The original claimer/agent late receipt cannot overwrite it either.
        assertThrows(BusinessException.class, () -> logistics.finish(merchantId, job, claimer, "CLOUD",
                new AdminLogisticsService.Finish("SUBMITTED", "迟到的回写")));
        assertEquals("UNKNOWN", jobStatus(job));
        // Audit trail records who recovered, with the original claimer.
        String audit = jdbc.queryForObject("""
                SELECT description FROM sys_operation_log
                WHERE merchant_id=? AND action='PRINT_RECOVER' AND target_id=?
                """, String.class, merchantId, job);
        assertTrue(audit.contains("UNKNOWN"), audit);
        assertTrue(audit.contains(String.valueOf(claimer)), audit);

        // After recovery a fresh print job may be enqueued (new request key);
        // recovery itself never enqueued/reprinted anything.
        var fresh = logistics.enqueue(merchantId, operator, new AdminLogisticsService.PrintCommand(
                waybillId, "CLOUD", "v6b-print-key-0003", "人工核实后补打"));
        assertEquals("QUEUED", fresh.status());
        assertEquals(2, jdbc.queryForObject(
                "SELECT COUNT(*) FROM logistics_print_job WHERE merchant_id=?",
                Integer.class, merchantId));
    }

    @Test
    void freshClaimCannotBeRecoveredAndConfirmedNotPrintedCancels() {
        long fresh = claimedJob("LOCAL", "v6b-print-key-0010", 1);
        assertFalse(logistics.jobs(merchantId, "LOCAL", "CLAIMED", 1, 20).items().get(0).claimStale());
        BusinessException tooFresh = assertThrows(BusinessException.class, () ->
                logistics.recoverClaimed(merchantId, fresh, operator,
                        new AdminLogisticsService.RecoverPrint("UNKNOWN", "刚领取就想恢复")));
        assertEquals("LOGISTICS_PRINT_CLAIM_FRESH", tooFresh.getCode());
        assertEquals("CLAIMED", jobStatus(fresh));

        jdbc.update("UPDATE logistics_print_job SET claim_at=NOW(3)-INTERVAL 30 MINUTE WHERE id=?", fresh);
        var cancelled = logistics.recoverClaimed(merchantId, fresh, operator,
                new AdminLogisticsService.RecoverPrint("CANCELLED", "已查队列与打印机，确认未输出，旧面单不存在"));
        assertEquals("CANCELLED", cancelled.status());
        // Voiding the waybill is no longer blocked by this job.
        assertEquals("VOID", logistics.voidExternal(merchantId, waybillId, operator, "外部已取消").status());
    }

    @Test
    void recoveryValidatesOutcomeNoteStateAndMerchant() {
        long job = claimedJob("CLOUD", "v6b-print-key-0020", 30);
        assertThrows(BusinessException.class, () -> logistics.recoverClaimed(merchantId, job, operator,
                new AdminLogisticsService.RecoverPrint("QUEUED", "直接重排")));
        assertThrows(BusinessException.class, () -> logistics.recoverClaimed(merchantId, job, operator,
                new AdminLogisticsService.RecoverPrint("UNKNOWN", " ")));
        assertThrows(BusinessException.class, () -> logistics.recoverClaimed(otherMerchantId, job, operator,
                new AdminLogisticsService.RecoverPrint("UNKNOWN", "跨商户")));
        assertEquals("CLAIMED", jobStatus(job));

        var submitted = logistics.recoverClaimed(merchantId, job, operator,
                new AdminLogisticsService.RecoverPrint("SUBMITTED", "已在打印机旁确认纸质面单已输出"));
        assertEquals("SUBMITTED", submitted.status());
    }

    @Test
    void concurrentRecoveryAndLateReceiptExactlyOneWins() throws Exception {
        long job = claimedJob("CLOUD", "v6b-print-key-0030", 30);
        List<String> outcomes = race(List.of(
                () -> logistics.recoverClaimed(merchantId, job, operator,
                        new AdminLogisticsService.RecoverPrint("UNKNOWN", "并发人工核实结果未知")).status(),
                () -> logistics.finish(merchantId, job, claimer, "CLOUD",
                        new AdminLogisticsService.Finish("SUBMITTED", "并发迟到回执已提交")).status()));
        assertEquals(1, outcomes.stream().filter(o -> !o.startsWith("ERR:")).count(), outcomes.toString());
        String winner = outcomes.stream().filter(o -> !o.startsWith("ERR:")).findFirst().orElseThrow();
        assertEquals(winner, jobStatus(job));
        // Whichever disposition won, the other side cannot rewrite it now.
        assertThrows(BusinessException.class, () -> logistics.recoverClaimed(merchantId, job, operator,
                new AdminLogisticsService.RecoverPrint(
                        "UNKNOWN".equals(winner) ? "CANCELLED" : "UNKNOWN", "赛后改口")));
        assertEquals(winner, jobStatus(job));
    }

    @Test
    void concurrentRecoveriesWithDifferentOutcomesExactlyOneWins() throws Exception {
        long job = claimedJob("LOCAL", "v6b-print-key-0040", 30);
        List<String> outcomes = race(List.of(
                () -> logistics.recoverClaimed(merchantId, job, operator,
                        new AdminLogisticsService.RecoverPrint("UNKNOWN", "甲核实结果未知")).status(),
                () -> logistics.recoverClaimed(merchantId, job, creator,
                        new AdminLogisticsService.RecoverPrint("CANCELLED", "乙核实确认未输出")).status()));
        assertEquals(1, outcomes.stream().filter(o -> !o.startsWith("ERR:")).count(), outcomes.toString());
        assertEquals(1, jdbc.queryForObject("""
                SELECT COUNT(*) FROM sys_operation_log
                WHERE merchant_id=? AND action='PRINT_RECOVER' AND target_id=?
                """, Integer.class, merchantId, job));
    }

    private List<String> race(List<Callable<String>> calls) throws Exception {
        var pool = Executors.newFixedThreadPool(calls.size());
        try {
            CountDownLatch ready = new CountDownLatch(calls.size());
            CountDownLatch go = new CountDownLatch(1);
            List<Future<String>> futures = calls.stream().map(call -> pool.submit(() -> {
                ready.countDown();
                if (!go.await(10, TimeUnit.SECONDS)) return "ERR:timeout";
                try {
                    return call.call();
                } catch (BusinessException ex) {
                    return "ERR:" + ex.getCode();
                }
            })).toList();
            assertTrue(ready.await(10, TimeUnit.SECONDS));
            go.countDown();
            return futures.stream().map(f -> {
                try {
                    return f.get(30, TimeUnit.SECONDS);
                } catch (Exception ex) {
                    throw new AssertionError(ex);
                }
            }).toList();
        } finally {
            pool.shutdownNow();
        }
    }

    // ---- V6-23: label UNKNOWN vs print UNKNOWN ----

    private long kuaidi100Waybill(String labelStatus, String printStatus) {
        jdbc.update("""
                INSERT INTO logistics_carrier_account(merchant_id,warehouse_id,carrier_code,
                    account_name,credentials_ciphertext,enabled,created_by,updated_by)
                VALUES(?,?,'shunfeng','V6B网点','ciphertext',1,?,?)
                """, merchantId, warehouseId, creator, creator);
        long accountId = id("SELECT id FROM logistics_carrier_account WHERE merchant_id=?", merchantId);
        jdbc.update("""
                INSERT INTO logistics_label_order(merchant_id,task_id,request_key,order_id,
                    carrier_code,account_id,status,tracking_no,kuaidi100_task_id,
                    request_snapshot,created_by)
                VALUES(?,?,'v6b-label-key-1','V6B-LABEL-ORDER-1','shunfeng',?,?,?,
                    'V6B-PRINT-TASK-1',CAST(? AS JSON),?)
                """, merchantId, taskId, accountId, labelStatus, "SF987654321",
                "{\"printType\":\"CLOUD\",\"printerSiid\":\"siid-1\"}", creator);
        jdbc.update("UPDATE logistics_waybill SET status='VOID' WHERE merchant_id=? AND id=?",
                merchantId, waybillId);
        jdbc.update("""
                INSERT INTO logistics_waybill(merchant_id,task_id,provider,provider_order_no,
                    account_id,kuaidi100_task_id,carrier_code,tracking_no,status,
                    label_order_status,print_status,created_by)
                VALUES(?,?,'KUAIDI100','V6B-LABEL-ORDER-1',?,'V6B-PRINT-TASK-1',
                    'shunfeng','SF987654321','ACTIVE',?,?,?)
                """, merchantId, taskId, accountId, labelStatus, printStatus, creator);
        return id("SELECT id FROM logistics_waybill WHERE merchant_id=? AND provider='KUAIDI100'",
                merchantId);
    }

    private String printStatus(long id) {
        return jdbc.queryForObject("SELECT print_status FROM logistics_waybill WHERE id=?",
                String.class, id);
    }

    @Test
    void printUnknownReconciledIndependentlyThenReprintAllowed() {
        long wb = kuaidi100Waybill("SUCCESS", "UNKNOWN");
        // Print UNKNOWN blocks platform reprint; no provider call is made.
        BusinessException blocked = assertThrows(BusinessException.class,
                () -> labels.reprint(merchantId, operator, wb));
        assertEquals("KUAIDI100_REPRINT_IN_PROGRESS", blocked.getCode());
        assertEquals(0, labelClient.reprintCalls());

        // Evidence is mandatory for the manual print resolution.
        assertThrows(BusinessException.class, () -> labels.reconcilePrint(
                merchantId, operator, wb, "CONFIRMED_NOT_PRINTED", "x", "短"));
        assertEquals("UNKNOWN", printStatus(wb));

        var resolved = labels.reconcilePrint(merchantId, operator, wb,
                "CONFIRMED_NOT_PRINTED", "SF-CHECK-001", "已查快递100打印记录与纸面，确认未输出");
        assertEquals("FAILED", resolved.printStatus());
        // Idempotent retry of the same decision; opposite decision conflicts.
        assertEquals("FAILED", labels.reconcilePrint(merchantId, operator, wb,
                "CONFIRMED_NOT_PRINTED", "SF-CHECK-001", "已查快递100打印记录与纸面，确认未输出").printStatus());
        assertThrows(BusinessException.class, () -> labels.reconcilePrint(
                merchantId, operator, wb, "CONFIRMED_PRINTED", "SF-CHECK-002", "改口确认已打印输出"));
        assertEquals(1, jdbc.queryForObject("""
                SELECT COUNT(*) FROM sys_operation_log
                WHERE merchant_id=? AND action='LABEL_PRINT_RECONCILED' AND target_id=?
                """, Integer.class, merchantId, wb));
        // Label application itself was never touched by the print resolution.
        assertEquals("SUCCESS", jdbc.queryForObject(
                "SELECT status FROM logistics_label_order WHERE merchant_id=?",
                String.class, merchantId));
        assertEquals(0, labelClient.orderCalls());

        // Only after the resolution may the operator explicitly reprint.
        var reprinted = labels.reprint(merchantId, operator, wb);
        assertEquals("PENDING", reprinted.printStatus());
        assertEquals(1, labelClient.reprintCalls());
    }

    @Test
    void printUnknownConfirmedPrintedAndLateCallbackCannotDowngrade() {
        long wb = kuaidi100Waybill("SUCCESS", "UNKNOWN");
        var resolved = labels.reconcilePrint(merchantId, operator, wb,
                "CONFIRMED_PRINTED", "SF-CHECK-101", "已在打印机旁确认纸质面单完整输出");
        assertEquals("SUCCESS", resolved.printStatus());

        // A stale provider callback (failure / unparseable) arriving after the
        // manual disposition must not overwrite SUCCESS.
        assertTrue(labels.applyLabelCallback("V6B-PRINT-TASK-1",
                "{\"status\":\"201\",\"message\":\"stale failure\"}", null, null));
        assertEquals("SUCCESS", printStatus(wb));
        assertTrue(labels.applyLabelCallback("V6B-PRINT-TASK-1",
                "not-json", null, null));
        assertEquals("SUCCESS", printStatus(wb));
    }

    @Test
    void labelUnknownIsNotResolvedByPrintReconciliation() {
        long wb = kuaidi100Waybill("UNKNOWN", "UNKNOWN");
        // Print resolution refuses while the label application itself is
        // UNKNOWN: that state only clears via label reconcile (same provider
        // orderId), never by attesting a print outcome or re-ordering.
        assertThrows(BusinessException.class, () -> labels.reconcilePrint(
                merchantId, operator, wb, "CONFIRMED_NOT_PRINTED",
                "SF-CHECK-201", "试图用打印核实绕过面单未知"));
        assertEquals("UNKNOWN", printStatus(wb));
        assertEquals("UNKNOWN", jdbc.queryForObject(
                "SELECT status FROM logistics_label_order WHERE merchant_id=?",
                String.class, merchantId));
        assertThrows(BusinessException.class, () -> labels.reprint(merchantId, operator, wb));
        assertEquals(0, labelClient.orderCalls());
        assertEquals(0, labelClient.reprintCalls());
    }

    @Test
    void concurrentReprintsSubmitToProviderExactlyOnce() throws Exception {
        long wb = kuaidi100Waybill("SUCCESS", "FAILED");
        List<String> outcomes = race(List.of(
                () -> labels.reprint(merchantId, operator, wb).printStatus(),
                () -> labels.reprint(merchantId, creator, wb).printStatus()));
        assertEquals(1, outcomes.stream().filter(o -> !o.startsWith("ERR:")).count(), outcomes.toString());
        assertEquals(1, labelClient.reprintCalls());
        assertEquals("PENDING", printStatus(wb));
    }
}
