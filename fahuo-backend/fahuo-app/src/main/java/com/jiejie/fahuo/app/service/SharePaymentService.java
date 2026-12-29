package com.jiejie.fahuo.app.service;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jiejie.fahuo.app.wechat.WechatPayGateway;
import com.jiejie.fahuo.app.wechat.WechatPayGateway.PaymentInvocation;
import com.jiejie.fahuo.app.wechat.WechatRefundGateway;
import com.jiejie.fahuo.auth.model.ConsumerPrincipal;
import com.jiejie.fahuo.common.exception.BusinessException;
import com.wechat.pay.java.core.exception.ServiceException;
import com.wechat.pay.java.service.payments.model.Transaction;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * V52 share-order prepayment: the consumer pays the entered amount before
 * merchant review, and pays the difference after confirming a raised
 * reviewed total. Attempts live in share_payment_transaction because no
 * sales_order exists until review conversion; the sales-order payment
 * chain (ConsumerPaymentService, incl. PAYMENT_REVIEW) is untouched and
 * notifications are routed here by out_trade_no lookup.
 *
 * Settlement is only ever driven by a verified WeChat notification or a
 * server-side query, never by the miniapp callback.
 * Late or extra receipts with no matching payable state are refunded
 * against the exact transaction without reopening a cancelled order.
 *
 * Mock payment (fahuo.share.mock-payment-enabled, default false) exists
 * for the test environment while WeChat Pay is not yet integrated; it
 * runs the exact same settlement transition and is logged as MOCK.
 */
@Service
public class SharePaymentService {
    private static final Logger log = LoggerFactory.getLogger(SharePaymentService.class);
    private static final ZoneOffset CHINA_OFFSET = ZoneOffset.ofHours(8);

    private final JdbcTemplate jdbc;
    private final WechatPayGateway wechat;
    private final WechatRefundGateway refunds;
    private final ShareOrderService shareOrders;
    private final WechatSubscribeMessageService subscribeNotify;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate tx;
    private final String merchantCode;
    private final boolean mockEnabled;

    public SharePaymentService(JdbcTemplate jdbc, WechatPayGateway wechat,
                               WechatRefundGateway refunds, ShareOrderService shareOrders,
                               WechatSubscribeMessageService subscribeNotify,
                               ObjectMapper objectMapper,
                               PlatformTransactionManager transactionManager,
                               @Value("${fahuo.consumer.merchant-code:fahuo}") String merchantCode,
                               @Value("${fahuo.share.mock-payment-enabled:false}")
                               boolean mockEnabled) {
        this.jdbc = jdbc;
        this.wechat = wechat;
        this.refunds = refunds;
        this.shareOrders = shareOrders;
        this.subscribeNotify = subscribeNotify;
        this.objectMapper = objectMapper;
        this.tx = new TransactionTemplate(transactionManager);
        this.tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.merchantCode = merchantCode;
        this.mockEnabled = mockEnabled;
    }

    public record SharePaymentLaunchView(long shareOrderId, String status, String purpose,
                                         BigDecimal amountDue, BigDecimal paidAmount,
                                         LocalDateTime paymentDeadlineAt, boolean paymentReady,
                                         boolean mock, String message,
                                         String appId, String timeStamp, String nonceStr,
                                         @JsonProperty("package") String packageValue,
                                         String signType, String paySign) {}

    public record SharePaymentStatusView(long shareOrderId, String status, String purpose,
                                         BigDecimal amountDue, BigDecimal paidAmount,
                                         LocalDateTime paymentDeadlineAt, long remainingSeconds,
                                         boolean paymentEnabled, boolean canPay, boolean mock) {}

    private record ShareRow(long id, long merchantId, long customerId, String status,
                            BigDecimal amountInput, BigDecimal amountApproved, BigDecimal freight,
                            BigDecimal paidAmount, LocalDateTime paymentDeadlineAt,
                            LocalDateTime priceConfirmedAt, Long salesOrderId) {}

    private record Attempt(long id, long merchantId, long shareOrderId, long customerId,
                           String purpose, String outTradeNo, BigDecimal amount, String status,
                           String payloadJson, String transactionId, LocalDateTime createdAt) {}

    // ------------------------------------------------------------------
    // Consumer: start / status / mock
    // ------------------------------------------------------------------

    public SharePaymentLaunchView startPayment(ConsumerPrincipal principal, long shareOrderId) {
        requireActiveCustomer(principal);
        ShareRow row = loadOwned(principal, shareOrderId);
        String purpose = purposeOf(row);
        if (purpose == null)
            return launch(row, null, false, "当前状态不需要付款", null);
        if (row.paymentDeadlineAt() == null || !row.paymentDeadlineAt().isAfter(now())) {
            expireIfUnpaid(row);
            return launch(loadOwned(principal, shareOrderId), purpose, false,
                    "付款期限已到，请刷新订单状态", null);
        }
        if (mockEnabled && !wechat.isEnabled())
            return launch(row, purpose, false, "测试环境模拟支付", null);
        if (!wechat.isEnabled())
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "微信支付尚未配置，请联系商家");
        if (!wechat.newPaymentsEnabled())
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "新支付已暂停，请稍后再试");

        // Reconcile any unresolved attempt before creating/reusing one.
        Attempt latest = latestAttempt(row);
        if (latest != null && List.of("PREPAY", "UNKNOWN", "CREATING").contains(latest.status())) {
            String outcome = reconcileAttempt(latest);
            row = loadOwned(principal, shareOrderId);
            if ("PAID".equals(outcome) || purposeOf(row) == null)
                return launch(row, purpose, false, "付款已确认", null);
            if ("WAIT".equals(outcome))
                return launch(row, purpose, false, "支付结果正在核实，请稍后刷新", null);
            latest = latestAttempt(row);
            if (latest != null && "PREPAY".equals(latest.status()) && latest.payloadJson() != null
                    && latest.purpose().equals(purpose)
                    && latest.amount().compareTo(amountDue(row, purpose)) == 0) {
                final Attempt reuse = latest;
                return inTx(() -> {
                    ShareRow current = lockShare(reuse.merchantId(), shareOrderId);
                    if (!purpose.equals(purposeOf(current)) || current.paymentDeadlineAt() == null
                            || !current.paymentDeadlineAt().isAfter(now())
                            || !"PREPAY".equals(lockAttempt(reuse.id()).status()))
                        return launch(current, null, false, "请刷新订单", null);
                    shareOrders.checkPaymentStock(reuse.merchantId(), shareOrderId);
                    return launch(current, purpose, true, "请继续完成微信支付", readParams(reuse.payloadJson()));
                });
            }
        }

        Attempt attempt = inTx(() -> createAttempt(principal, shareOrderId, purpose));
        if (attempt == null) // state changed under us
            return launch(loadOwned(principal, shareOrderId), purpose, false,
                    "订单状态已变化，请刷新", null);
        return createPrepay(principal, attempt);
    }

    public SharePaymentStatusView paymentStatus(ConsumerPrincipal principal, long shareOrderId) {
        requireActiveCustomer(principal);
        ShareRow row = loadOwned(principal, shareOrderId);
        String purpose = purposeOf(row);
        if (purpose != null && wechat.isEnabled()) {
            Attempt latest = latestAttempt(row);
            if (latest != null && List.of("PREPAY", "UNKNOWN", "CREATING").contains(latest.status())) {
                reconcileAttempt(latest);
                row = loadOwned(principal, shareOrderId);
                purpose = purposeOf(row);
            }
        }
        if (purpose != null && row.paymentDeadlineAt() != null
                && !row.paymentDeadlineAt().isAfter(now())) {
            expireIfUnpaid(row);
            row = loadOwned(principal, shareOrderId);
            purpose = purposeOf(row);
        }
        long seconds = row.paymentDeadlineAt() == null ? 0
                : Math.max(0, java.time.Duration.between(now(), row.paymentDeadlineAt()).toSeconds());
        boolean enabled = mockEnabled || (wechat.isEnabled() && wechat.newPaymentsEnabled());
        return new SharePaymentStatusView(row.id(), row.status(), purpose,
                purpose == null ? null : amountDue(row, purpose), row.paidAmount(),
                row.paymentDeadlineAt(), seconds, enabled,
                purpose != null && seconds > 0 && enabled, mockEnabled && !wechat.isEnabled());
    }

    /**
     * Test-environment only (mock flag on, WeChat not configured): settles
     * the amount due through the same transition as a verified payment.
     */
    public SharePaymentStatusView mockPaySuccess(ConsumerPrincipal principal, long shareOrderId) {
        if (!mockEnabled || wechat.isEnabled())
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "模拟支付未开启");
        requireActiveCustomer(principal);
        ShareRow row = loadOwned(principal, shareOrderId);
        String purpose = purposeOf(row);
        if (purpose == null)
            throw BusinessException.conflict("SHARE_ORDER_STATE", "当前状态不需要付款");
        if (row.paymentDeadlineAt() == null || !row.paymentDeadlineAt().isAfter(now())) {
            expireIfUnpaid(row);
            throw BusinessException.conflict("SHARE_ORDER_STATE", "付款期限已到");
        }
        Attempt attempt = inTx(() -> createAttempt(principal, shareOrderId, purpose));
        if (attempt == null)
            throw BusinessException.conflict("SHARE_ORDER_STATE", "订单状态已变化，请刷新");
        settle(attempt, "MOCK-" + attempt.outTradeNo(), now(), true);
        return paymentStatus(principal, shareOrderId);
    }

    /**
     * Before a consumer cancel: verify/close remote attempts so a paid
     * attempt settles instead of being cancelled underneath. Mirrors the
     * sales-order unpaid-cancel guard.
     */
    public void verifyBeforeCancel(ConsumerPrincipal principal, long shareOrderId) {
        requireActiveCustomer(principal);
        ShareRow row = loadOwned(principal, shareOrderId);
        if (!List.of("PENDING_PAYMENT", "PRICE_CONFIRMING").contains(row.status())) return;
        List<Attempt> attempts = jdbc.query("""
                SELECT id, merchant_id, share_order_id, customer_id, purpose, out_trade_no,
                       amount, status, request_payment_payload, transaction_id, created_at
                FROM share_payment_transaction
                WHERE merchant_id=? AND share_order_id=? ORDER BY attempt_no
                """, (r, n) -> mapAttempt(r), row.merchantId(), shareOrderId);
        for (Attempt attempt : attempts) {
            if (List.of("CLOSED", "FAILED").contains(attempt.status())) continue;
            // Prior settled amounts are refunded by cancel() under the order lock.
            if ("PRICE_CONFIRMING".equals(row.status()) && "SUCCESS".equals(attempt.status())) continue;
            if ("SUCCESS".equals(attempt.status()))
                throw BusinessException.conflict("SHARE_ORDER_STATE", "已付款，请刷新后重试");
            if (!wechat.isEnabled()) {
                if (mockEnabled) { markAttemptClosed(attempt); continue; }
                throw BusinessException.conflict("SHARE_ORDER_STATE",
                        "支付状态待核实，暂不能取消，请稍后再试");
            }
            String outcome = reconcileAttempt(attempt, true);
            if ("PAID".equals(outcome))
                throw BusinessException.conflict("SHARE_ORDER_STATE", "已付款，请刷新后重试");
            if ("WAIT".equals(outcome))
                throw BusinessException.conflict("SHARE_ORDER_STATE",
                        "支付状态待核实，暂不能取消，请稍后再试");
        }
    }

    // ------------------------------------------------------------------
    // Notification / settlement
    // ------------------------------------------------------------------

    /** Returns true when the notification belongs to a share payment. */
    public boolean handleVerifiedNotification(Transaction transaction) {
        if (transaction == null || transaction.getOutTradeNo() == null) return false;
        Attempt attempt = findByOutTradeNo(transaction.getOutTradeNo());
        if (attempt == null) return false;
        if (transaction.getTradeState() != Transaction.TradeStateEnum.SUCCESS)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "微信支付交易状态不是 SUCCESS");
        validateRemote(transaction, attempt);
        settle(attempt, transaction.getTransactionId(),
                parseSuccessTime(transaction.getSuccessTime()), false);
        return true;
    }

    private void settle(Attempt attempt, String transactionId, LocalDateTime successTime,
                        boolean mock) {
        // 0 duplicate, 1 initial paid, 2 price-diff paid
        Integer settled = inTx(() -> {
            ShareRow row = lockShare(attempt.merchantId(), attempt.shareOrderId());
            Attempt current = lockAttempt(attempt.id());
            if ("SUCCESS".equals(current.status())) {
                if (!transactionId.equals(current.transactionId()))
                    throw new ResponseStatusException(HttpStatus.CONFLICT,
                            "已成功支付单的微信交易号不一致");
                return 0;
            }
            jdbc.update("""
                    UPDATE share_payment_transaction
                    SET status='SUCCESS', transaction_id=?, success_time=?,
                        payment_channel=?, updated_at=NOW(3)
                    WHERE id=? AND merchant_id=?
                    """, transactionId, Timestamp.valueOf(successTime),
                    mock ? "MOCK" : "WECHAT", attempt.id(), attempt.merchantId());
            // Unexpected late/extra receipts belong to this transaction only.
            // The locked SUCCESS check above makes callback replay a no-op.
            if (!attempt.purpose().equals(purposeOf(row))
                    || attempt.amount().compareTo(amountDue(row, attempt.purpose())) != 0) {
                ShareOrderHooks.enqueuePaymentRefund(jdbc, attempt.merchantId(), attempt.shareOrderId(),
                        attempt.customerId(), attempt.id(), attempt.amount(), "订单状态变化或重复到账，原路退回",
                        "DUPLICATE");
                return 0;
            }
            BigDecimal paidBefore = row.paidAmount() == null ? BigDecimal.ZERO : row.paidAmount();
            BigDecimal paidAfter = paidBefore.add(attempt.amount());
            String next;
            String detail;
            if ("INITIAL".equals(attempt.purpose())) {
                next = "PENDING_REVIEW";
                detail = (mock ? "模拟支付成功" : "微信支付成功") + " 预付" + attempt.amount() + "，进入待审核";
            } else {
                next = row.status();
                detail = (mock ? "模拟支付成功" : "微信支付成功") + " 补差" + attempt.amount()
                        + "，累计已付" + paidAfter;
            }
            jdbc.update("""
                    UPDATE share_order
                    SET status=?, paid_amount=?, paid_at=COALESCE(paid_at,?),
                        payment_deadline_at=NULL, updated_at=NOW(3)
                    WHERE merchant_id=? AND id=?
                    """, next, paidAfter, Timestamp.valueOf(successTime),
                    attempt.merchantId(), attempt.shareOrderId());
            ShareOrderHooks.log(jdbc, attempt.merchantId(), attempt.shareOrderId(), null,
                    attempt.customerId(), "SYSTEM", null,
                    "INITIAL".equals(attempt.purpose()) ? "PAID_PENDING_REVIEW" : "PRICE_DIFF_PAID",
                    detail + " 支付单号" + attempt.outTradeNo());
            ShareOrderHooks.formalizeCustomerCode(jdbc, attempt.merchantId(),
                    attempt.customerId(), 0);
            log.info("share order {} {} paid {} mock={}", attempt.shareOrderId(),
                    attempt.purpose(), attempt.amount(), mock);
            return "PRICE_DIFF".equals(attempt.purpose()) ? 2 : 1;
        });
        if (settled != null && settled == 1)
            subscribeNotify.notify("PAID", attempt.merchantId(), attempt.shareOrderId(),
                    attempt.customerId(), "付款成功", "商家审核后发货",
                    attempt.amount(), String.valueOf(attempt.shareOrderId()));
        if (settled != null && settled == 2)
            shareOrders.convertAfterPriceDiff(attempt.merchantId(), attempt.shareOrderId());
    }

    // ------------------------------------------------------------------
    // Refund execution (queued by ShareOrderHooks.queueRefund /
    // enqueueAftersaleRefund). V55: share refunds are a first-class channel
    // with the same state machine as payment_refund (AdminRefundService):
    // PENDING is CAS-claimed then created at WeChat; PROCESSING only ever
    // queries the original number (same-number resend only when WeChat has
    // never seen it and no refund_id was ever acknowledged); ABNORMAL is
    // queried, flagged manual_required and NEVER auto-rebuilt (staff confirm
    // via confirmRebuildShareRefund); CLOSED is verified by query first and
    // only a confirmed CLOSED auto-rebuilds under a new number, the old row
    // superseded. Mock payments close the loop locally.
    // ------------------------------------------------------------------

    private record ShareRefundRow(long id, long merchantId, long shareOrderId, long paymentId,
                                  String outRefundNo, String refundId, BigDecimal amount,
                                  String reason, String refundType, Long aftersaleCaseId,
                                  Long operatorId, String idempotencyKey, String status,
                                  int retryCount, boolean manualRequired, boolean superseded,
                                  String outTradeNo, String transactionId, BigDecimal total,
                                  String currency, String paymentChannel, long customerId) {}

    private record ShareRefundOutcome(String outRefundNo, String status) {}

    private static final String SHARE_REFUND_SELECT = """
            SELECT r.id, r.merchant_id, r.share_order_id, r.share_payment_id,
                   r.out_refund_no, r.refund_id, r.amount, r.reason, r.refund_type,
                   r.aftersale_case_id, r.operator_id, r.idempotency_key, r.status,
                   r.retry_count, r.manual_required, r.superseded,
                   p.out_trade_no, p.transaction_id, p.amount AS total, p.currency,
                   p.payment_channel, so.customer_id
            FROM share_payment_refund r
            JOIN share_payment_transaction p ON p.id=r.share_payment_id
            JOIN share_order so ON so.merchant_id=r.merchant_id AND so.id=r.share_order_id
            """;

    private ShareRefundRow mapShareRefund(java.sql.ResultSet r) throws java.sql.SQLException {
        return new ShareRefundRow(r.getLong(1), r.getLong(2), r.getLong(3), r.getLong(4),
                r.getString(5), r.getString(6), r.getBigDecimal(7), r.getString(8),
                r.getString(9), r.getObject(10, Long.class), r.getObject(11, Long.class),
                r.getString(12), r.getString(13), r.getInt(14), r.getInt(15) == 1,
                r.getInt(16) == 1, r.getString(17), r.getString(18), r.getBigDecimal(19),
                r.getString(20), r.getString(21), r.getLong(22));
    }

    private ShareRefundRow findShareRefund(long merchantId, String no, boolean lock) {
        return jdbc.query(SHARE_REFUND_SELECT
                        + " WHERE r.merchant_id=? AND r.out_refund_no=?"
                        + (lock ? " FOR UPDATE OF r" : ""),
                r -> r.next() ? mapShareRefund(r) : null, merchantId, no);
    }

    private ShareRefundRow requireShareRefund(long merchantId, String no) {
        ShareRefundRow row = findShareRefund(merchantId, no, false);
        if (row == null)
            throw BusinessException.notFound("REFUND_NOT_FOUND", "退款单不存在");
        return row;
    }

    private AdminRefundService.RefundView shareView(ShareRefundRow r) {
        return new AdminRefundService.RefundView(r.outRefundNo(), r.outTradeNo(),
                r.refundId(), r.amount(), r.reason(), r.status());
    }

    /** True when this refund number belongs to the share channel. */
    public boolean isShareRefund(long merchantId, String no) {
        if (no == null) return false;
        Integer count = jdbc.queryForObject("""
                SELECT COUNT(*) FROM share_payment_refund
                WHERE merchant_id=? AND out_refund_no=?
                """, Integer.class, merchantId, no);
        return count != null && count > 0;
    }

    /** Merchant owning a share refund number, or null (notification routing). */
    public Long shareRefundMerchantId(String no) {
        if (no == null) return null;
        return jdbc.query("SELECT merchant_id FROM share_payment_refund WHERE out_refund_no=?",
                r -> r.next() ? r.getLong(1) : null, no);
    }

    public AdminRefundService.RefundView shareRefundView(long merchantId, String no) {
        return shareView(requireShareRefund(merchantId, no));
    }

    public List<AdminRefundService.RefundView> listShareRefunds(long merchantId,
                                                                String tradeNo, int limit) {
        String sql = SHARE_REFUND_SELECT + " WHERE r.merchant_id=?"
                + (tradeNo == null || tradeNo.isBlank() ? "" : " AND p.out_trade_no=?")
                + " ORDER BY r.id DESC LIMIT ?";
        List<ShareRefundRow> rows = tradeNo == null || tradeNo.isBlank()
                ? jdbc.query(sql, (r, n) -> mapShareRefund(r), merchantId, limit)
                : jdbc.query(sql, (r, n) -> mapShareRefund(r), merchantId, tradeNo, limit);
        return rows.stream().map(this::shareView).toList();
    }

    @Scheduled(cron = "${fahuo.share.refund-cron:0 */2 * * * *}", zone = "Asia/Shanghai")
    public int executePendingRefunds() {
        // PENDING runs immediately; PROCESSING/ABNORMAL/CLOSED back off
        // exponentially (1,2,4,8,16 minutes by retry_count). Manual rows are
        // left to staff; superseded rows only move via sync/notification.
        List<Object[]> pending = jdbc.query("""
                SELECT merchant_id, out_refund_no FROM share_payment_refund
                WHERE (superseded=0 OR status IN ('PROCESSING','ABNORMAL'))
                  AND (manual_required=0 OR status IN ('PROCESSING','ABNORMAL')) AND (
                    status='PENDING'
                    OR (status IN ('PROCESSING','ABNORMAL','CLOSED')
                        AND updated_at < DATE_SUB(NOW(3),
                            INTERVAL (1 << LEAST(retry_count,4)) MINUTE)))
                ORDER BY updated_at, id LIMIT 50
                """, (r, n) -> new Object[]{r.getLong(1), r.getString(2)});
        int done = 0;
        for (Object[] row : pending) {
            try {
                ShareRefundOutcome outcome =
                        processShareRefund((Long) row[0], (String) row[1], false);
                if (outcome != null && "SUCCESS".equals(outcome.status())) done++;
            } catch (RuntimeException e) {
                // Touch updated_at so the exponential backoff actually applies
                // to query failures instead of rescanning every round.
                jdbc.update("""
                        UPDATE share_payment_refund SET updated_at=NOW(3)
                        WHERE merchant_id=? AND out_refund_no=? AND superseded=0
                        """, row[0], row[1]);
                log.warn("share refund {} scan deferred: {}", row[1], e.getMessage());
            }
        }
        return done;
    }

    // Review/cancel only queue refunds; executing them must not ride the
    // HTTP thread nor sweep other merchants' refunds. A small bounded pool
    // runs just this share order's pending rows right away, and anything it
    // drops (queue full, process restart) is picked up by the scheduled
    // executePendingRefunds sweep within two minutes.
    private static final java.util.concurrent.ExecutorService REFUND_TRIGGER_POOL =
            new java.util.concurrent.ThreadPoolExecutor(1, 2, 60, java.util.concurrent.TimeUnit.SECONDS,
                    new java.util.concurrent.ArrayBlockingQueue<>(200),
                    runnable -> {
                        Thread thread = new Thread(runnable, "share-refund-trigger");
                        thread.setDaemon(true);
                        return thread;
                    },
                    new java.util.concurrent.ThreadPoolExecutor.DiscardPolicy());

    /** Fire-and-forget execution of one share order's queued refunds. */
    public void triggerPendingRefunds(long merchantId, long shareOrderId) {
        REFUND_TRIGGER_POOL.execute(() -> {
            List<String> pending;
            try {
                pending = jdbc.query("""
                        SELECT out_refund_no FROM share_payment_refund
                        WHERE merchant_id=? AND share_order_id=? AND status='PENDING'
                          AND superseded=0 AND manual_required=0
                        ORDER BY id LIMIT 10
                        """, (r, n) -> r.getString(1), merchantId, shareOrderId);
            } catch (RuntimeException e) {
                log.warn("share refund trigger lookup deferred merchant={} shareOrder={}: {}",
                        merchantId, shareOrderId, e.getMessage());
                return;
            }
            for (String no : pending) {
                try {
                    processShareRefund(merchantId, no, false);
                } catch (RuntimeException e) {
                    // The scheduled sweep retries with backoff.
                    log.warn("share refund {} trigger deferred: {}", no, e.getMessage());
                }
            }
        });
    }

    /** Staff sync (查单) for one share refund; dispatches from AdminRefundService. */
    public AdminRefundService.RefundView syncShareRefund(long merchantId, String no) {
        ShareRefundRow row = requireShareRefund(merchantId, no);
        if ("SUCCESS".equals(row.status()) && !row.superseded()) return shareView(row);
        ShareRefundOutcome outcome = processShareRefund(merchantId, no, true);
        return shareRefundView(merchantId,
                outcome == null ? no : outcome.outRefundNo());
    }

    /**
     * Staff-confirmed rebuild. Per WeChat refund rules only a remote CLOSED
     * refund may be re-applied under a new out_refund_no: SUCCESS is done,
     * PROCESSING may still succeed, and ABNORMAL is non-terminal (funds in
     * the intermediate account; must go through the abnormal-refund API or
     * the merchant console), so rebuilding any of those double-refunds.
     * Not-found / network / identity mismatch also block: the original is
     * re-queried outside locks and applied with strict identity checks
     * before any new number is created.
     */
    public AdminRefundService.RefundView confirmRebuildShareRefund(long merchantId,
                                                                   long operatorId,
                                                                   String no) {
        ShareRefundRow row = requireShareRefund(merchantId, no);
        if (row.superseded() || !List.of("ABNORMAL", "CLOSED").contains(row.status()))
            throw BusinessException.conflict("REFUND_NOT_ABNORMAL",
                    "仅ABNORMAL/CLOSED退款可人工核实重建");
        if (isMockRefund(row))
            throw BusinessException.conflict("REFUND_REBUILD_BLOCKED",
                    "模拟退款无真实资金，无需重建");
        if (!refunds.isEnabled())
            throw BusinessException.conflict("REFUND_DISABLED",
                    "微信退款尚未启用，无法查单核实原退款");
        WechatRefundGateway.RefundResult remote;
        try {
            remote = refunds.queryRefund(no);
        } catch (WechatRefundGateway.RefundNotFoundException e) {
            flagShareManual(row, "人工重建前查无原退款，禁止换号重建");
            throw BusinessException.conflict("REFUND_REBUILD_BLOCKED",
                    "微信查无原退款单，禁止换号重建，请人工核对");
        } catch (RuntimeException e) {
            throw BusinessException.conflict("REFUND_REBUILD_BLOCKED",
                    "查询微信原退款失败，结果未知，禁止重建：" + e.getMessage());
        }
        // Strict identity validation + record remote truth (lock order inside).
        ShareRefundOutcome applied = applyShareRefund(merchantId, no, remote);
        if (!"CLOSED".equals(applied.status()))
            throw BusinessException.conflict("REFUND_REBUILD_BLOCKED",
                    "原退款微信状态为" + applied.status()
                            + ("ABNORMAL".equals(applied.status())
                                ? "（退款异常，资金在微信中间账户，须走发起异常退款或商户平台处理，禁止换号重建）"
                                : "，禁止重建防重复退款"));
        row = requireShareRefund(merchantId, no);
        log.info("share refund {} remote CLOSED verified, rebuild confirmed by operator={} amount={}",
                no, operatorId, row.amount());
        String fresh = rebuildShareRefund(merchantId, no, true);
        if (fresh == null)
            throw BusinessException.conflict("REFUND_REBUILD_BLOCKED",
                    "退款重建被阻断（已达重试上限或状态变化），请人工处理");
        return shareRefundView(merchantId, fresh);
    }

    /**
     * Executes every live aftersale leg of an approved SHARE case and returns
     * the current leg views (a CLOSED leg may have been rebuilt meanwhile).
     */
    public List<AdminRefundService.RefundView> executeApprovedShareRefunds(long merchantId,
                                                                           long caseId) {
        String[] caseState = jdbc.query("""
                SELECT status, refund_channel FROM aftersale_case
                WHERE merchant_id=? AND id=?
                """, r -> r.next() ? new String[]{r.getString(1), r.getString(2)} : null,
                merchantId, caseId);
        if (caseState == null)
            throw BusinessException.notFound("AFTERSALE_NOT_FOUND", "售后单不存在");
        if (!"APPROVED".equals(caseState[0]) || !"SHARE".equals(caseState[1]))
            throw BusinessException.conflict("REFUND_APPROVAL_REQUIRED", "尚未批准退款");
        List<String> legs = jdbc.query("""
                SELECT out_refund_no FROM share_payment_refund
                WHERE merchant_id=? AND aftersale_case_id=? AND refund_type='AFTERSALE'
                  AND superseded=0 ORDER BY id
                """, (r, n) -> r.getString(1), merchantId, caseId);
        if (legs.isEmpty())
            throw BusinessException.conflict("REFUND_NOT_FOUND", "退款记录缺失");
        for (String no : legs) processShareRefund(merchantId, no, false);
        return jdbc.query(SHARE_REFUND_SELECT + """
                        WHERE r.merchant_id=? AND r.aftersale_case_id=?
                          AND r.refund_type='AFTERSALE' AND r.superseded=0 ORDER BY r.id
                        """, (r, n) -> mapShareRefund(r), merchantId, caseId)
                .stream().map(this::shareView).toList();
    }

    private void notifyRefund(long merchantId, long shareOrderId, BigDecimal amount,
                              String reason, long refundRowId) {
        Long customerId = jdbc.query(
                "SELECT customer_id FROM share_order WHERE merchant_id=? AND id=?",
                r -> r.next() ? r.getLong(1) : null, merchantId, shareOrderId);
        if (customerId != null)
            subscribeNotify.notify("REFUND", merchantId, shareOrderId, customerId,
                    "退款成功", reason, amount, "refund-" + refundRowId);
    }

    private static boolean isMockRefund(ShareRefundRow row) {
        return "MOCK".equals(row.paymentChannel())
                || (row.transactionId() != null && row.transactionId().startsWith("MOCK-"));
    }

    /**
     * One step of the share refund state machine. {@code staffSync} allows
     * manual rows to be queried (and a confirmed CLOSED to rebuild) and makes
     * PENDING query-first like the normal channel sync; automatic execution
     * never touches manual rows. Returns the live refund number + status.
     */
    private ShareRefundOutcome processShareRefund(long merchantId, String no,
                                                  boolean staffSync) {
        ShareRefundRow row = findShareRefund(merchantId, no, false);
        if (row == null) return null;
        if ("SUCCESS".equals(row.status()) && !row.superseded())
            return new ShareRefundOutcome(no, "SUCCESS");
        // Manual / superseded PROCESSING and ABNORMAL rows stay query-only
        // tracked: the remote result can still turn SUCCESS (ABNORMAL funds
        // sit in WeChat's intermediate account), and staff must see it.
        // Querying never creates or rebuilds a refund.
        if (row.superseded() && !staffSync
                && !List.of("PROCESSING", "ABNORMAL").contains(row.status()))
            return new ShareRefundOutcome(no, row.status());
        if (row.manualRequired() && !staffSync
                && !List.of("PROCESSING", "ABNORMAL").contains(row.status()))
            return new ShareRefundOutcome(no, row.status());

        if (isMockRefund(row)) {
            // Mock prepayment: no real money moved, close the loop locally.
            Boolean done = inTx(() -> {
                int changed = jdbc.update("""
                        UPDATE share_payment_refund
                        SET status='SUCCESS', manual_required=0, updated_at=NOW(3)
                        WHERE id=? AND superseded=0
                          AND status IN ('PENDING','PROCESSING','ABNORMAL','CLOSED')
                        """, row.id());
                if (changed == 1)
                    ShareOrderHooks.log(jdbc, merchantId, row.shareOrderId(), null, null,
                            "SYSTEM", null, "REFUND_SUCCESS",
                            row.reason() + " 模拟退款" + row.amount() + " 退款单号" + no);
                return changed == 1;
            });
            if (Boolean.TRUE.equals(done))
                notifyRefund(merchantId, row.shareOrderId(), row.amount(), row.reason(),
                        row.id());
            return new ShareRefundOutcome(no,
                    Boolean.TRUE.equals(done) ? "SUCCESS" : row.status());
        }

        if (!refunds.isEnabled()) {
            if (staffSync)
                throw BusinessException.conflict("REFUND_DISABLED",
                        "微信退款尚未启用，无法查单");
            // Rotate the scan queue so disabled rows cannot starve newer ones.
            jdbc.update("UPDATE share_payment_refund SET updated_at=NOW(3) WHERE id=?",
                    row.id());
            log.warn("share refund {} pending: WeChat refund not enabled", no);
            return new ShareRefundOutcome(no, row.status());
        }

        switch (row.status()) {
            case "PENDING" -> {
                if (staffSync) {
                    // Query first (normal-channel sync semantics): a create
                    // that actually landed is applied, never duplicated.
                    try {
                        return applyShareRefund(merchantId, no, refunds.queryRefund(no));
                    } catch (WechatRefundGateway.RefundNotFoundException e) {
                        return resendShareRefund(row);
                    }
                }
                return createShareRefund(row);
            }
            case "PROCESSING" -> {
                try {
                    return applyShareRefund(merchantId, no, refunds.queryRefund(no));
                } catch (WechatRefundGateway.RefundNotFoundException e) {
                    return resendShareRefund(row);
                }
            }
            case "ABNORMAL" -> {
                // Query + flag manual + log; NEVER auto-rebuild. Only a staff
                // confirm (confirmRebuildShareRefund) creates a new number.
                flagShareManual(row, "退款ABNORMAL转人工确认重建");
                try {
                    return applyShareRefund(merchantId, no, refunds.queryRefund(no));
                } catch (WechatRefundGateway.RefundNotFoundException e) {
                    flagShareManual(row, "微信曾受理ABNORMAL后查无此单，禁止自动重建");
                    log.error("share refund {} ABNORMAL but not found at WeChat; "
                            + "manual handling required amount={}", no, row.amount());
                    return new ShareRefundOutcome(no, "ABNORMAL");
                }
            }
            case "CLOSED" -> {
                WechatRefundGateway.RefundResult remote;
                try {
                    remote = refunds.queryRefund(no);
                } catch (WechatRefundGateway.RefundNotFoundException e) {
                    flagShareManual(row, "本地CLOSED但微信查无此单，禁止自动重建");
                    log.error("share refund {} local CLOSED but not found at WeChat; "
                            + "manual handling required amount={}", no, row.amount());
                    return new ShareRefundOutcome(no, "CLOSED");
                }
                if (remote != null && "CLOSED".equals(remote.status())) {
                    // Verified closed at WeChat: the automatic scan may rebuild
                    // under a new number. Staff sync is read-only query; the
                    // rebuild itself goes through confirmRebuildShareRefund.
                    applyShareRefund(merchantId, no, remote);
                    if (staffSync) return new ShareRefundOutcome(no, "CLOSED");
                    String fresh = rebuildShareRefund(merchantId, no, false);
                    if (fresh == null) return new ShareRefundOutcome(no, "CLOSED");
                    ShareRefundRow freshRow = findShareRefund(merchantId, fresh, false);
                    return new ShareRefundOutcome(fresh,
                            freshRow == null ? "PENDING" : freshRow.status());
                }
                // WeChat disagrees with local CLOSED: record the truth, flag
                // manual, never rebuild (would double-refund).
                return applyShareRefund(merchantId, no, remote);
            }
            default -> {
                return new ShareRefundOutcome(no, row.status());
            }
        }
    }

    /** PENDING -> PROCESSING CAS claim, then create at WeChat exactly once. */
    private ShareRefundOutcome createShareRefund(ShareRefundRow row) {
        if (!refunds.refundCreationEnabled())
            throw BusinessException.conflict("REFUND_DISABLED", "微信退款尚未启用");
        int claimed = jdbc.update("""
                UPDATE share_payment_refund SET status='PROCESSING', updated_at=NOW(3)
                WHERE id=? AND status='PENDING' AND superseded=0 AND manual_required=0
                """, row.id());
        if (claimed != 1) {
            ShareRefundRow current = findShareRefund(row.merchantId(), row.outRefundNo(),
                    false);
            return new ShareRefundOutcome(row.outRefundNo(),
                    current == null ? row.status() : current.status());
        }
        try {
            return applyShareRefund(row.merchantId(), row.outRefundNo(),
                    refunds.createRefund(row.transactionId(), row.outRefundNo(),
                            row.amount().movePointRight(2).longValueExact(),
                            row.total().movePointRight(2).longValueExact(), row.reason()));
        } catch (WechatRefundGateway.RefundNotFoundException e) {
            return resendShareRefund(findShareRefund(row.merchantId(), row.outRefundNo(),
                    false));
        } catch (RuntimeException e) {
            // Uncertain outcome: stay PROCESSING and query the original
            // number next round; never create a second refund.
            log.warn("share refund {} create deferred: {}", row.outRefundNo(),
                    e.getMessage());
            jdbc.update("""
                    UPDATE share_payment_refund SET failure_message=?, updated_at=NOW(3)
                    WHERE id=? AND status='PROCESSING'
                    """, truncate(e.getMessage(), 255), row.id());
            return new ShareRefundOutcome(row.outRefundNo(), "PROCESSING");
        }
    }

    /**
     * WeChat has no refund under this number: the create never landed, so the
     * SAME number is resent (idempotent at WeChat), capped at 3. A row WeChat
     * already acknowledged (refund_id present) is never resent.
     */
    private ShareRefundOutcome resendShareRefund(ShareRefundRow row) {
        if (row == null) return null;
        if (row.superseded() || row.manualRequired())
            return new ShareRefundOutcome(row.outRefundNo(), row.status());
        if (!refunds.refundCreationEnabled()) {
            log.warn("share refund {} not found at WeChat but refund creation disabled; "
                    + "cannot resend", row.outRefundNo());
            return new ShareRefundOutcome(row.outRefundNo(), row.status());
        }
        if (row.refundId() != null && !row.refundId().isBlank()) {
            flagShareManual(row, "微信曾受理后查无此单，禁止自动重发");
            return new ShareRefundOutcome(row.outRefundNo(), row.status());
        }
        if (row.retryCount() >= 3) {
            flagShareManual(row, "微信查无此单且同号重发已达3次");
            return new ShareRefundOutcome(row.outRefundNo(), row.status());
        }
        int changed = jdbc.update("""
                UPDATE share_payment_refund
                SET status='PENDING', retry_count=retry_count+1, updated_at=NOW(3)
                WHERE id=? AND status IN ('PENDING','PROCESSING')
                  AND superseded=0 AND manual_required=0
                """, row.id());
        if (changed != 1)
            return new ShareRefundOutcome(row.outRefundNo(), row.status());
        log.warn("share refund {} not found at WeChat; resending same out_refund_no "
                + "attempt={} amount={}", row.outRefundNo(), row.retryCount() + 1,
                row.amount());
        ShareRefundRow fresh = findShareRefund(row.merchantId(), row.outRefundNo(), false);
        return createShareRefund(fresh);
    }

    /**
     * Rebuilds an ABNORMAL (staff-confirmed only) or verified-CLOSED share
     * refund under a new number: old row superseded, aftersale_case_id /
     * refund_type / operator_id copied, retry_count+1 (cap 3, then manual).
     * The fresh row is executed immediately. Returns the new number or null.
     */
    private String rebuildShareRefund(long merchantId, String no, boolean manualConfirmed) {
        String freshNo = inTx(() -> {
            ShareRefundRow probe = findShareRefund(merchantId, no, false);
            if (probe == null) return null;
            // Lock share order -> payment -> refund, mirroring settle/approve.
            jdbc.query("SELECT id FROM share_order WHERE merchant_id=? AND id=? FOR UPDATE",
                    r -> r.next() ? r.getLong(1) : null, merchantId, probe.shareOrderId());
            jdbc.query("SELECT id FROM share_payment_transaction WHERE id=? FOR UPDATE",
                    r -> r.next() ? r.getLong(1) : null, probe.paymentId());
            ShareRefundRow row = findShareRefund(merchantId, no, true);
            if (row == null || row.superseded()
                    || (row.manualRequired() && !manualConfirmed)
                    || !"CLOSED".equals(row.status()))
                return null;
            if (row.retryCount() >= 3) {
                jdbc.update("""
                        UPDATE share_payment_refund
                        SET manual_required=1, updated_at=NOW(3) WHERE id=?
                        """, row.id());
                log.error("share refund {} {} after {} rebuilds, manual handling "
                        + "required amount={}", no, row.status(), row.retryCount(),
                        row.amount());
                ShareOrderHooks.log(jdbc, merchantId, row.shareOrderId(), null, null,
                        "SYSTEM", null, "REFUND_MANUAL",
                        row.reason() + " 退款重试3次转人工 退款单号" + no);
                if (row.aftersaleCaseId() != null)
                    jdbc.update("""
                            INSERT INTO aftersale_event
                                (merchant_id,case_id,actor_type,actor_id,action)
                            VALUES(?,?,'SYSTEM',0,'REFUND_MANUAL')
                            """, merchantId, row.aftersaleCaseId());
                return null;
            }
            String fresh = "SHR" + row.shareOrderId() + "-"
                    + UUID.randomUUID().toString().replace("-", "")
                            .substring(0, 16).toUpperCase();
            jdbc.update("""
                    INSERT INTO share_payment_refund
                        (merchant_id, share_order_id, share_payment_id, out_refund_no,
                         amount, reason, refund_type, aftersale_case_id, operator_id,
                         idempotency_key, retry_count, status)
                    VALUES (?,?,?,?,?,?,?,?,?,?,?,'PENDING')
                    """, merchantId, row.shareOrderId(), row.paymentId(), fresh,
                    row.amount(), row.reason(), row.refundType(), row.aftersaleCaseId(),
                    row.operatorId(), "retry-" + no + "-" + (row.retryCount() + 1),
                    row.retryCount() + 1);
            jdbc.update("""
                    UPDATE share_payment_refund SET superseded=1, updated_at=NOW(3)
                    WHERE id=?
                    """, row.id());
            ShareOrderHooks.log(jdbc, merchantId, row.shareOrderId(), null, null,
                    "SYSTEM", null, "REFUND_RETRY",
                    row.reason() + " 退款重建 原单号" + no + " 新单号" + fresh
                            + " 第" + (row.retryCount() + 1) + "次");
            if (row.aftersaleCaseId() != null)
                jdbc.update("""
                        INSERT INTO aftersale_event
                            (merchant_id,case_id,actor_type,actor_id,action)
                        VALUES(?,?,'SYSTEM',0,'REFUND_RETRY')
                        """, merchantId, row.aftersaleCaseId());
            log.info("share refund rebuilt old={} new={} retry={} amount={} type={}",
                    no, fresh, row.retryCount() + 1, row.amount(), row.refundType());
            return fresh;
        });
        if (freshNo != null) {
            try {
                processShareRefund(merchantId, freshNo, false);
            } catch (RuntimeException e) {
                log.warn("share refund {} rebuilt execution deferred: {}", freshNo,
                        e.getMessage());
            }
        }
        return freshNo;
    }

    private void flagShareManual(ShareRefundRow row, String why) {
        int changed = jdbc.update("""
                UPDATE share_payment_refund SET manual_required=1, updated_at=NOW(3)
                WHERE id=? AND manual_required=0
                """, row.id());
        if (changed != 1) return;
        log.error("share refund {} flagged manual_required: {} amount={} status={} "
                + "retry={} type={}", row.outRefundNo(), why, row.amount(), row.status(),
                row.retryCount(), row.refundType());
        ShareOrderHooks.log(jdbc, row.merchantId(), row.shareOrderId(), null, null,
                "SYSTEM", null, "REFUND_MANUAL",
                row.reason() + " " + why + " 退款单号" + row.outRefundNo());
        if (row.aftersaleCaseId() != null)
            jdbc.update("""
                    INSERT INTO aftersale_event
                        (merchant_id,case_id,actor_type,actor_id,action)
                    VALUES(?,?,'SYSTEM',0,'REFUND_MANUAL')
                    """, row.merchantId(), row.aftersaleCaseId());
    }

    /**
     * Applies a verified WeChat refund result after strict identity checks
     * (outRefundNo/outTradeNo/transactionId/refundFen/totalFen/currency/
     * refundId), mirroring AdminRefundService.apply.
     */
    private ShareRefundOutcome applyShareRefund(long merchantId, String no,
                                                WechatRefundGateway.RefundResult remote) {
        ShareRefundRow before = findShareRefund(merchantId, no, false);
        String applied = inTx(() -> {
            if (before == null)
                throw BusinessException.conflict("REFUND_RESULT_MISMATCH",
                        "微信退款结果与本地记录不一致");
            jdbc.query("SELECT id FROM share_order WHERE merchant_id=? AND id=? FOR UPDATE",
                    r -> r.next() ? r.getLong(1) : null, merchantId, before.shareOrderId());
            jdbc.query("SELECT id FROM share_payment_transaction WHERE id=? FOR UPDATE",
                    r -> r.next() ? r.getLong(1) : null, before.paymentId());
            ShareRefundRow row = findShareRefund(merchantId, no, true);
            if (row == null || remote == null || !no.equals(remote.outRefundNo())
                    || !row.outTradeNo().equals(remote.outTradeNo())
                    || row.transactionId() == null
                    || !row.transactionId().equals(remote.transactionId())
                    || remote.refundId() == null || remote.refundId().isBlank()
                    || remote.refundFen() == null
                    || remote.refundFen() != row.amount().movePointRight(2).longValueExact()
                    || remote.totalFen() == null
                    || remote.totalFen() != row.total().movePointRight(2).longValueExact()
                    || !"CNY".equals(remote.currency()) || remote.status() == null
                    || !List.of("PROCESSING", "SUCCESS", "CLOSED", "ABNORMAL")
                            .contains(remote.status())
                    || (row.refundId() != null && !row.refundId().equals(remote.refundId()))) {
                log.error("share refund {} result mismatch remote={}", no, remote);
                throw BusinessException.conflict("REFUND_RESULT_MISMATCH",
                        "微信退款结果与本地记录不一致");
            }
            if ("SUCCESS".equals(row.status()) && !row.superseded())
                return "SUCCESS";
            if (row.superseded()) {
                // A superseded row turning SUCCESS means the replacement may
                // also succeed: record the truth, flag manual, shout.
                jdbc.update("""
                        UPDATE share_payment_refund
                        SET status=?, refund_id=?, manual_required=1, updated_at=NOW(3)
                        WHERE id=?
                        """, remote.status(), remote.refundId(), row.id());
                log.error("superseded share refund {} turned {} after rebuild; "
                        + "check for double refund amount={}", no, remote.status(),
                        row.amount());
                ShareOrderHooks.log(jdbc, merchantId, row.shareOrderId(), null, null,
                        "SYSTEM", null, "REFUND_MANUAL",
                        row.reason() + " 已重建替代的退款单微信为" + remote.status()
                                + "，须人工核实是否重复退款 退款单号" + no);
                if (row.aftersaleCaseId() != null)
                    jdbc.update("""
                            INSERT INTO aftersale_event
                                (merchant_id,case_id,actor_type,actor_id,action)
                            VALUES(?,?,'SYSTEM',0,'REFUND_MANUAL')
                            """, merchantId, row.aftersaleCaseId());
                if ("SUCCESS".equals(remote.status())) {
                    // Possible double refund: freeze every other live refund
                    // on this payment until staff reconcile.
                    int frozen = jdbc.update("""
                            UPDATE share_payment_refund SET manual_required=1, updated_at=NOW(3)
                            WHERE merchant_id=? AND share_payment_id=? AND id<>?
                              AND superseded=0
                              AND status IN ('PENDING','PROCESSING','ABNORMAL','CLOSED')
                            """, merchantId, row.paymentId(), row.id());
                    if (frozen > 0)
                        log.error("share refund {} superseded SUCCESS froze {} sibling refunds on payment {}",
                                no, frozen, row.paymentId());
                }
                return remote.status();
            }
            if ("CLOSED".equals(row.status()) && !"CLOSED".equals(remote.status())) {
                // Local CLOSED but WeChat says otherwise: record the truth and
                // flag manual; rebuilding would double-refund.
                jdbc.update("""
                        UPDATE share_payment_refund
                        SET status=?, refund_id=?, manual_required=1, updated_at=NOW(3)
                        WHERE id=?
                        """, remote.status(), remote.refundId(), row.id());
                log.error("share refund {} local CLOSED but remote {}; recorded truth, "
                        + "manual handling required, rebuild blocked amount={}",
                        no, remote.status(), row.amount());
                ShareOrderHooks.log(jdbc, merchantId, row.shareOrderId(), null, null,
                        "SYSTEM", null, "REFUND_MANUAL",
                        row.reason() + " 本地已关闭但微信为" + remote.status()
                                + "，记录真相转人工 退款单号" + no);
                if (row.aftersaleCaseId() != null)
                    jdbc.update("""
                            INSERT INTO aftersale_event
                                (merchant_id,case_id,actor_type,actor_id,action)
                            VALUES(?,?,'SYSTEM',0,'REFUND_MANUAL')
                            """, merchantId, row.aftersaleCaseId());
                return remote.status();
            }
            if ("ABNORMAL".equals(row.status()) && "PROCESSING".equals(remote.status())) {
                // Record the remote truth: keeping local ABNORMAL hid a
                // still-processing refund behind the rebuild entry point.
                jdbc.update("""
                        UPDATE share_payment_refund
                        SET status='PROCESSING', refund_id=?, manual_required=1,
                            updated_at=NOW(3) WHERE id=?
                        """, remote.refundId(), row.id());
                return "PROCESSING";
            }
            // Once WeChat acknowledges the refund, same-number resend attempts
            // no longer count against the rebuild budget; a rebuilt row keeps
            // its rebuild count so the 3-rebuild cap stays reachable.
            boolean rebuilt = row.idempotencyKey() != null
                    && row.idempotencyKey().startsWith("retry-");
            jdbc.update("""
                    UPDATE share_payment_refund
                    SET status=?, refund_id=?,
                        manual_required=CASE WHEN ?='ABNORMAL' THEN 1
                                             WHEN ?='SUCCESS' THEN 0
                                             ELSE manual_required END,
                        retry_count=IF(? IN ('PROCESSING','SUCCESS') AND ?=0,0,retry_count),
                        failure_message=CASE WHEN ? IN ('PROCESSING','SUCCESS')
                                             THEN NULL ELSE failure_message END,
                        updated_at=NOW(3)
                    WHERE id=?
                    """, remote.status(), remote.refundId(), remote.status(),
                    remote.status(), remote.status(), rebuilt ? 1 : 0, remote.status(),
                    row.id());
            if (!remote.status().equals(row.status()))
                ShareOrderHooks.log(jdbc, merchantId, row.shareOrderId(), null, null,
                        "SYSTEM", null, "REFUND_" + remote.status(),
                        row.reason() + " 退款" + row.amount() + " 退款单号" + no);
            if ("ABNORMAL".equals(remote.status()))
                log.error("share refund {} ABNORMAL flagged manual_required, awaiting "
                        + "staff confirm-rebuild amount={}", no, row.amount());
            return remote.status();
        });
        if ("SUCCESS".equals(applied) && before != null
                && !"SUCCESS".equals(before.status()) && !before.superseded())
            notifyRefund(merchantId, before.shareOrderId(), before.amount(),
                    before.reason(), before.id());
        return new ShareRefundOutcome(no, applied);
    }

    // ------------------------------------------------------------------
    // Settlement commits before conversion. Recover after a restart between those steps.
    @Scheduled(cron = "${fahuo.share.conversion-cron:30 * * * * *}", zone = "Asia/Shanghai")
    public void retryPaidConversions() {
        var rows = jdbc.query("""
                SELECT merchant_id, id FROM share_order
                WHERE status='PRICE_CONFIRMING' AND sales_order_id IS NULL
                  AND price_confirmed_at IS NOT NULL AND paid_amount=amount_approved+freight
                  AND updated_at < DATE_SUB(NOW(3), INTERVAL 1 MINUTE)
                ORDER BY updated_at, id LIMIT 50
                """, (r, n) -> new long[]{r.getLong(1), r.getLong(2)});
        for (long[] row : rows) {
            try {
                shareOrders.convertAfterPriceDiff(row[0], row[1]);
            } catch (RuntimeException e) {
                log.error("Paid share order {} could not be converted", row[1], e);
            }
        }
    }

    // Expiry sweep
    // ------------------------------------------------------------------

    @Scheduled(cron = "${fahuo.share.payment-expiry-cron:0 * * * * *}", zone = "Asia/Shanghai")
    public int expireOverdueSharePayments() {
        List<ShareRow> overdue = jdbc.query("""
                SELECT id, merchant_id, customer_id, status, amount_input, amount_approved,
                       freight, paid_amount, payment_deadline_at, price_confirmed_at,
                       sales_order_id
                FROM share_order
                WHERE ((status='PENDING_PAYMENT')
                    OR (status='PRICE_CONFIRMING' AND price_confirmed_at IS NOT NULL))
                  AND payment_deadline_at IS NOT NULL AND payment_deadline_at<=NOW(3)
                ORDER BY payment_deadline_at, id LIMIT 100
                """, (r, n) -> mapShare(r));
        int changed = 0;
        for (ShareRow row : overdue) {
            // Verify every open attempt with WeChat before expiring and
            // releasing the stock hold, not just the latest: an older
            // unresolved attempt could still settle, and expireIfUnpaid
            // refuses while any attempt is open, so checking only the
            // latest could pin the reservation forever.
            List<Attempt> open = jdbc.query("""
                    SELECT id, merchant_id, share_order_id, customer_id, purpose, out_trade_no,
                           amount, status, request_payment_payload, transaction_id, created_at
                    FROM share_payment_transaction
                    WHERE merchant_id=? AND share_order_id=?
                      AND status IN ('CREATING','PREPAY','UNKNOWN')
                    ORDER BY attempt_no
                    """, (r, n) -> mapAttempt(r), row.merchantId(), row.id());
            if (!open.isEmpty() && wechat.isEnabled()) {
                boolean waiting = false;
                for (Attempt attempt : open) {
                    if ("WAIT".equals(reconcileAttempt(attempt, true))) {
                        waiting = true;
                        break;
                    }
                }
                if (waiting) continue;
                ShareRow fresh = loadShare(row.merchantId(), row.id());
                if (fresh == null || purposeOf(fresh) == null) { changed++; continue; }
                if (expireIfUnpaid(fresh)) changed++;
            } else if (expireIfUnpaid(row)) {
                changed++;
            }
        }
        return changed;
    }

    /** PENDING_PAYMENT past deadline -> EXPIRED; confirmed price-diff past
     *  deadline -> back to awaiting confirmation (paid amount retained). */
    private boolean expireIfUnpaid(ShareRow row) {
        return Boolean.TRUE.equals(inTx(() -> {
            ShareRow current = lockShare(row.merchantId(), row.id());
            if (current.paymentDeadlineAt() == null
                    || current.paymentDeadlineAt().isAfter(now())) return false;
            if (ShareOrderHooks.hasOpenAttempt(jdbc, current.merchantId(), current.id())) return false;
            if ("PENDING_PAYMENT".equals(current.status())) {
                jdbc.update("""
                        UPDATE share_order SET status='EXPIRED', updated_at=NOW(3)
                        WHERE merchant_id=? AND id=? AND status='PENDING_PAYMENT'
                        """, row.merchantId(), row.id());
                // Payment state was verified above (no open attempt), so
                // the hold can return to the sellable pool. A receipt that
                // still lands afterwards is refunded by settle() without
                // reopening the order or re-reserving.
                ShareStockReservation.release(jdbc, row.merchantId(), row.id(),
                        "待付款超时释放预占", "SYSTEM", null);
                ShareOrderHooks.log(jdbc, row.merchantId(), row.id(), null, row.customerId(),
                        "SYSTEM", null, "EXPIRED", "待付款超时未支付，分享单过期");
                ShareOrderHooks.voidCustomerCodeIfOrphaned(jdbc, row.merchantId(),
                        row.customerId());
                return true;
            }
            if ("PRICE_CONFIRMING".equals(current.status())
                    && current.priceConfirmedAt() != null) {
                jdbc.update("""
                        UPDATE share_order
                        SET price_confirmed_at=NULL, payment_deadline_at=NULL, updated_at=NOW(3)
                        WHERE merchant_id=? AND id=? AND status='PRICE_CONFIRMING'
                        """, row.merchantId(), row.id());
                ShareOrderHooks.log(jdbc, row.merchantId(), row.id(), null, row.customerId(),
                        "SYSTEM", null, "PRICE_DIFF_EXPIRED",
                        "补差付款超时，回到改价待确认，已付金额保留");
                return true;
            }
            return false;
        }));
    }

    // ------------------------------------------------------------------
    // Attempt plumbing
    // ------------------------------------------------------------------

    private String purposeOf(ShareRow row) {
        if ("PENDING_PAYMENT".equals(row.status())) return "INITIAL";
        if ("PRICE_CONFIRMING".equals(row.status()) && row.priceConfirmedAt() != null
                && row.paidAmount() != null
                && row.amountApproved().add(row.freight()).compareTo(row.paidAmount()) > 0) return "PRICE_DIFF";
        return null;
    }

    private BigDecimal amountDue(ShareRow row, String purpose) {
        if ("INITIAL".equals(purpose)) return row.amountInput();
        return row.amountApproved().add(row.freight()).subtract(row.paidAmount());
    }

    private Attempt createAttempt(ConsumerPrincipal principal, long shareOrderId, String purpose) {
        ShareRow row = lockShare(principal.merchantId(), shareOrderId);
        if (row.customerId() != principal.customerId())
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "分享单不存在");
        if (!purpose.equals(purposeOf(row))
                || row.paymentDeadlineAt() == null || !row.paymentDeadlineAt().isAfter(now()))
            return null;
        if (ShareOrderHooks.hasOpenAttempt(jdbc, row.merchantId(), shareOrderId)) return null;
        shareOrders.checkPaymentStock(row.merchantId(), shareOrderId);
        BigDecimal due = ShareOrderService.validateAmount(amountDue(row, purpose));
        if (due.signum() <= 0) return null;
        String openid = jdbc.query("""
                SELECT wx_openid FROM customer WHERE merchant_id=? AND id=? AND status=1
                """, r -> r.next() ? r.getString(1) : null,
                principal.merchantId(), principal.customerId());
        if ((openid == null || openid.isBlank()) && !mockEnabled)
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "当前微信客户身份未绑定 OpenID，请重新微信登录");
        Integer nextAttempt = jdbc.queryForObject("""
                SELECT COALESCE(MAX(attempt_no),0)+1 FROM share_payment_transaction
                WHERE merchant_id=? AND share_order_id=?
                """, Integer.class, principal.merchantId(), shareOrderId);
        String outTradeNo = "SH" + shareOrderId + "A" + nextAttempt + "-"
                + UUID.randomUUID().toString().replace("-", "").substring(0, 12).toUpperCase();
        jdbc.update("""
                INSERT INTO share_payment_transaction
                    (merchant_id, share_order_id, customer_id, purpose, attempt_no,
                     out_trade_no, amount, status)
                VALUES (?,?,?,?,?,?,?,'CREATING')
                """, principal.merchantId(), shareOrderId, principal.customerId(), purpose,
                nextAttempt, outTradeNo, due);
        Long id = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
        ShareOrderHooks.log(jdbc, principal.merchantId(), shareOrderId, null,
                principal.customerId(), "CUSTOMER", principal.customerId(), "PAYMENT_STARTED",
                ("INITIAL".equals(purpose) ? "发起预付" : "发起补差付款") + due
                        + " 支付单号" + outTradeNo);
        return new Attempt(id, principal.merchantId(), shareOrderId, principal.customerId(),
                purpose, outTradeNo, due, "CREATING", null, null, now());
    }

    private SharePaymentLaunchView createPrepay(ConsumerPrincipal principal, Attempt attempt) {
        ShareRow row = loadOwned(principal, attempt.shareOrderId());
        String openid = jdbc.query("SELECT wx_openid FROM customer WHERE merchant_id=? AND id=?",
                r -> r.next() ? r.getString(1) : null, attempt.merchantId(), attempt.customerId());
        try {
            PaymentInvocation invocation = wechat.createPrepay(attempt.outTradeNo(),
                    attempt.amount().movePointRight(2).intValueExact(), openid,
                    "分享单" + ("INITIAL".equals(attempt.purpose()) ? "预付" : "补差")
                            + " #" + attempt.shareOrderId(),
                    toWechatTimeExpire(row.paymentDeadlineAt()));
            String prepayId = invocation.packageValue() != null
                    && invocation.packageValue().startsWith("prepay_id=")
                    ? invocation.packageValue().substring("prepay_id=".length()) : null;
            if (prepayId == null) throw new IllegalStateException("微信支付未返回有效 prepay_id");
            String payload = objectMapper.writeValueAsString(invocation);
            boolean stored = Boolean.TRUE.equals(inTx(() -> {
                ShareRow current = lockShare(attempt.merchantId(), attempt.shareOrderId());
                if (!attempt.purpose().equals(purposeOf(current))
                        || current.paymentDeadlineAt() == null
                        || !current.paymentDeadlineAt().isAfter(now())) return false;
                return jdbc.update("""
                        UPDATE share_payment_transaction
                        SET status='PREPAY', prepay_id=?, request_payment_payload=?,
                            updated_at=NOW(3)
                        WHERE id=? AND status IN ('CREATING','UNKNOWN')
                        """, prepayId, payload, attempt.id()) == 1;
            }));
            if (!stored)
                return launch(loadOwned(principal, attempt.shareOrderId()), attempt.purpose(),
                        false, "支付状态已变化，请刷新", null);
            return launch(row, attempt.purpose(), true, "请完成微信支付", invocation);
        } catch (Exception e) {
            log.error("share prepay uncertain shareOrder={} outTradeNo={}",
                    attempt.shareOrderId(), attempt.outTradeNo(), e);
            jdbc.update("""
                    UPDATE share_payment_transaction
                    SET status='UNKNOWN', failure_code=?, updated_at=NOW(3) WHERE id=? AND status='CREATING'
                    """, truncate(e.getClass().getSimpleName(), 64), attempt.id());
            return launch(loadOwned(principal, attempt.shareOrderId()), attempt.purpose(),
                    false, "支付结果正在核实，请稍后刷新", null);
        }
    }

    /** PAID / RETRY (attempt closed, may create a new one) / WAIT. */
    private String reconcileAttempt(Attempt attempt) {
        return reconcileAttempt(attempt, false);
    }

    private String reconcileAttempt(Attempt attempt, boolean closeNotPay) {
        if (!wechat.isEnabled()) return "WAIT";
        if ("CREATING".equals(attempt.status()) && attempt.createdAt().plusMinutes(2).isAfter(now()))
            return "WAIT";
        Transaction remote;
        try {
            remote = wechat.query(attempt.outTradeNo());
        } catch (ServiceException e) {
            if ("ORDER_NOT_EXIST".equals(e.getErrorCode())) {
                markAttemptClosed(attempt);
                return "RETRY";
            }
            log.warn("share payment query failed outTradeNo={} code={}",
                    attempt.outTradeNo(), e.getErrorCode());
            return "WAIT";
        } catch (RuntimeException e) {
            log.warn("share payment query unavailable outTradeNo={}", attempt.outTradeNo());
            return "WAIT";
        }
        if (remote == null || remote.getTradeState() == null
                || !attempt.outTradeNo().equals(remote.getOutTradeNo())
                || !wechat.merchantId().equals(remote.getMchid())
                || !wechat.appId().equals(remote.getAppid())) return "WAIT";
        switch (remote.getTradeState()) {
            case SUCCESS -> {
                validateRemote(remote, attempt);
                settle(attempt, remote.getTransactionId(),
                        parseSuccessTime(remote.getSuccessTime()), false);
                return "PAID";
            }
            case NOTPAY -> {
                if (!closeNotPay && "PREPAY".equals(attempt.status()) && attempt.payloadJson() != null) return "RETRY";
                try {
                    wechat.close(attempt.outTradeNo());
                    markAttemptClosed(attempt);
                    return "RETRY";
                } catch (ServiceException e) {
                    if ("ORDERPAID".equals(e.getErrorCode())
                            || "ORDER_PAID".equals(e.getErrorCode())) {
                        Transaction latest = wechat.query(attempt.outTradeNo());
                        if (latest != null
                                && latest.getTradeState() == Transaction.TradeStateEnum.SUCCESS) {
                            validateRemote(latest, attempt);
                            settle(attempt, latest.getTransactionId(),
                                    parseSuccessTime(latest.getSuccessTime()), false);
                            return "PAID";
                        }
                    }
                    return "WAIT";
                } catch (RuntimeException e) {
                    return "WAIT";
                }
            }
            case CLOSED, REVOKED, PAYERROR -> {
                markAttemptClosed(attempt);
                return "RETRY";
            }
            default -> {
                return "WAIT";
            }
        }
    }

    private void validateRemote(Transaction transaction, Attempt attempt) {
        if (!attempt.outTradeNo().equals(transaction.getOutTradeNo()))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "微信支付单号不匹配");
        if (!wechat.merchantId().equals(transaction.getMchid())
                || !wechat.appId().equals(transaction.getAppid()))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "微信支付商户号或小程序 AppID 不匹配");
        if (transaction.getTradeType() != Transaction.TradeTypeEnum.JSAPI)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "微信支付交易类型不是小程序 JSAPI");
        if (transaction.getAmount() == null || transaction.getAmount().getTotal() == null
                || !"CNY".equals(transaction.getAmount().getCurrency())
                || attempt.amount().movePointRight(2).intValueExact()
                        != transaction.getAmount().getTotal())
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "微信支付实付金额与分享单金额不一致");
        if (transaction.getTransactionId() == null || transaction.getTransactionId().isBlank()
                || transaction.getSuccessTime() == null || transaction.getSuccessTime().isBlank())
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "微信支付成功通知缺少交易号或成功时间");
        String expectedOpenid = jdbc.query(
                "SELECT wx_openid FROM customer WHERE merchant_id=? AND id=?",
                r -> r.next() ? r.getString(1) : null, attempt.merchantId(), attempt.customerId());
        if (expectedOpenid == null || transaction.getPayer() == null
                || !expectedOpenid.equals(transaction.getPayer().getOpenid()))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "微信支付付款人身份与分享单客户不匹配");
    }

    // ------------------------------------------------------------------
    // Rows / helpers
    // ------------------------------------------------------------------

    private ShareRow mapShare(java.sql.ResultSet r) throws java.sql.SQLException {
        return new ShareRow(r.getLong(1), r.getLong(2), r.getLong(3), r.getString(4),
                r.getBigDecimal(5), r.getBigDecimal(6), r.getBigDecimal(7), r.getBigDecimal(8),
                r.getObject(9, LocalDateTime.class), r.getObject(10, LocalDateTime.class),
                r.getObject(11, Long.class));
    }

    private static final String SHARE_SELECT = """
            SELECT id, merchant_id, customer_id, status, amount_input, amount_approved,
                   freight, paid_amount, payment_deadline_at, price_confirmed_at, sales_order_id
            FROM share_order WHERE merchant_id=? AND id=?
            """;

    private ShareRow loadShare(long merchantId, long shareOrderId) {
        return jdbc.query(SHARE_SELECT, r -> r.next() ? mapShare(r) : null,
                merchantId, shareOrderId);
    }

    private ShareRow lockShare(long merchantId, long shareOrderId) {
        ShareRow row = jdbc.query(SHARE_SELECT + " FOR UPDATE",
                r -> r.next() ? mapShare(r) : null, merchantId, shareOrderId);
        if (row == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "分享单不存在");
        return row;
    }

    private ShareRow loadOwned(ConsumerPrincipal principal, long shareOrderId) {
        ShareRow row = loadShare(principal.merchantId(), shareOrderId);
        if (row == null || row.customerId() != principal.customerId())
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "分享单不存在");
        return row;
    }

    private Attempt mapAttempt(java.sql.ResultSet r) throws java.sql.SQLException {
        return new Attempt(r.getLong(1), r.getLong(2), r.getLong(3), r.getLong(4),
                r.getString(5), r.getString(6), r.getBigDecimal(7), r.getString(8),
                r.getString(9), r.getString(10), r.getObject(11, LocalDateTime.class));
    }

    private Attempt latestAttempt(ShareRow row) {
        List<Attempt> rows = jdbc.query("""
                SELECT id, merchant_id, share_order_id, customer_id, purpose, out_trade_no,
                       amount, status, request_payment_payload, transaction_id, created_at
                FROM share_payment_transaction
                WHERE merchant_id=? AND share_order_id=? ORDER BY attempt_no DESC LIMIT 1
                """, (r, n) -> mapAttempt(r), row.merchantId(), row.id());
        return rows.isEmpty() ? null : rows.get(0);
    }

    private Attempt findByOutTradeNo(String outTradeNo) {
        List<Attempt> rows = jdbc.query("""
                SELECT id, merchant_id, share_order_id, customer_id, purpose, out_trade_no,
                       amount, status, request_payment_payload, transaction_id, created_at
                FROM share_payment_transaction WHERE out_trade_no=?
                """, (r, n) -> mapAttempt(r), outTradeNo);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private Attempt lockAttempt(long attemptId) {
        List<Attempt> rows = jdbc.query("""
                SELECT id, merchant_id, share_order_id, customer_id, purpose, out_trade_no,
                       amount, status, request_payment_payload, transaction_id, created_at
                FROM share_payment_transaction WHERE id=? FOR UPDATE
                """, (r, n) -> mapAttempt(r), attemptId);
        if (rows.isEmpty()) throw new IllegalStateException("分享支付单不存在");
        return rows.get(0);
    }

    private void markAttemptClosed(Attempt attempt) {
        jdbc.update("""
                UPDATE share_payment_transaction
                SET status='CLOSED', closed_at=NOW(3), updated_at=NOW(3)
                WHERE id=? AND status IN ('CREATING','PREPAY','UNKNOWN')
                """, attempt.id());
    }

    private SharePaymentLaunchView launch(ShareRow row, String purpose, boolean ready,
                                          String message, PaymentInvocation params) {
        return new SharePaymentLaunchView(row.id(), row.status(), purpose,
                purpose == null ? null : amountDue(row, purpose), row.paidAmount(),
                row.paymentDeadlineAt(), ready, mockEnabled && !wechat.isEnabled(), message,
                params == null ? null : params.appId(),
                params == null ? null : params.timeStamp(),
                params == null ? null : params.nonceStr(),
                params == null ? null : params.packageValue(),
                params == null ? null : params.signType(),
                params == null ? null : params.paySign());
    }

    private PaymentInvocation readParams(String json) {
        try {
            return objectMapper.readValue(json, PaymentInvocation.class);
        } catch (Exception e) {
            throw new IllegalStateException("微信支付调起参数读取失败", e);
        }
    }

    private void requireActiveCustomer(ConsumerPrincipal principal) {
        if (principal == null || principal.customerId() < 1 || principal.merchantId() < 1)
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "请先微信登录");
        Integer count = jdbc.queryForObject("""
                SELECT COUNT(*) FROM customer c
                JOIN sys_merchant m ON m.id=c.merchant_id
                WHERE c.merchant_id=? AND c.id=? AND c.status=1
                  AND m.status=1 AND m.merchant_code=?
                """, Integer.class, principal.merchantId(), principal.customerId(), merchantCode);
        if (count == null || count != 1)
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "当前客户账户不可用");
    }

    private LocalDateTime now() {
        return jdbc.queryForObject("SELECT NOW(3)",
                (r, n) -> r.getTimestamp(1).toLocalDateTime());
    }

    private String toWechatTimeExpire(LocalDateTime deadline) {
        Integer offset = jdbc.queryForObject(
                "SELECT TIMESTAMPDIFF(SECOND, UTC_TIMESTAMP(3), NOW(3))", Integer.class);
        ZoneOffset dbOffset = ZoneOffset.ofTotalSeconds(
                offset == null ? CHINA_OFFSET.getTotalSeconds() : offset);
        return deadline.atOffset(dbOffset).withOffsetSameInstant(CHINA_OFFSET)
                .format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
    }

    private LocalDateTime parseSuccessTime(String successTime) {
        Integer offset = jdbc.queryForObject(
                "SELECT TIMESTAMPDIFF(SECOND, UTC_TIMESTAMP(3), NOW(3))", Integer.class);
        ZoneOffset dbOffset = ZoneOffset.ofTotalSeconds(
                offset == null ? CHINA_OFFSET.getTotalSeconds() : offset);
        return OffsetDateTime.parse(successTime).withOffsetSameInstant(dbOffset).toLocalDateTime();
    }

    private static String truncate(String value, int max) {
        if (value == null) return null;
        return value.substring(0, Math.min(max, value.length()));
    }

    private <T> T inTx(Supplier<T> work) {
        return tx.execute(status -> work.get());
    }
}
