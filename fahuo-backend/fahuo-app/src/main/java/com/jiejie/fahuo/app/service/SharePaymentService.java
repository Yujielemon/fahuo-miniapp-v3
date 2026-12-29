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
                    SET status='SUCCESS', transaction_id=?, success_time=?, updated_at=NOW(3)
                    WHERE id=? AND merchant_id=?
                    """, transactionId, Timestamp.valueOf(successTime), attempt.id(),
                    attempt.merchantId());
            // Unexpected late/extra receipts belong to this transaction only.
            // The locked SUCCESS check above makes callback replay a no-op.
            if (!attempt.purpose().equals(purposeOf(row))
                    || attempt.amount().compareTo(amountDue(row, attempt.purpose())) != 0) {
                ShareOrderHooks.enqueuePaymentRefund(jdbc, attempt.merchantId(), attempt.shareOrderId(),
                        attempt.customerId(), attempt.id(), attempt.amount(), "订单状态变化或重复到账，原路退回");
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
    // Refund execution (queued by ShareOrderHooks.queueRefund)
    // ------------------------------------------------------------------

    @Scheduled(cron = "${fahuo.share.refund-cron:0 */2 * * * *}", zone = "Asia/Shanghai")
    public int executePendingRefunds() {
        List<Object[]> pending = jdbc.query("""
                SELECT r.id, r.merchant_id, r.share_order_id, r.out_refund_no, r.amount,
                       r.reason, r.status, p.transaction_id, p.amount
                FROM share_payment_refund r
                JOIN share_payment_transaction p ON p.id=r.share_payment_id
                WHERE r.status IN ('PENDING','PROCESSING')
                ORDER BY r.id LIMIT 50
                """, (r, n) -> new Object[]{r.getLong(1), r.getLong(2), r.getLong(3),
                        r.getString(4), r.getBigDecimal(5), r.getString(6), r.getString(7),
                        r.getString(8), r.getBigDecimal(9)});
        int done = 0;
        for (Object[] refund : pending) {
            if (executeRefund(refund)) done++;
        }
        return done;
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

    private boolean executeRefund(Object[] refund) {
        long refundRowId = (Long) refund[0];
        long merchantId = (Long) refund[1];
        long shareOrderId = (Long) refund[2];
        String outRefundNo = (String) refund[3];
        BigDecimal amount = (BigDecimal) refund[4];
        String reason = (String) refund[5];
        String status = (String) refund[6];
        String transactionId = (String) refund[7];
        BigDecimal total = (BigDecimal) refund[8];
        if (transactionId != null && transactionId.startsWith("MOCK-")) {
            // Mock prepayment: no real money moved, close the loop locally.
            Boolean done = inTx(() -> {
                int changed = jdbc.update("""
                        UPDATE share_payment_refund SET status='SUCCESS', updated_at=NOW(3)
                        WHERE id=? AND status IN ('PENDING','PROCESSING')
                        """, refundRowId);
                if (changed == 1)
                    ShareOrderHooks.log(jdbc, merchantId, shareOrderId, null, null,
                            "SYSTEM", null, "REFUND_SUCCESS",
                            reason + " 模拟退款" + amount + " 退款单号" + outRefundNo);
                return changed == 1;
            });
            if (Boolean.TRUE.equals(done))
                notifyRefund(merchantId, shareOrderId, amount, reason, refundRowId);
            return Boolean.TRUE.equals(done);
        }
        if (!refunds.isEnabled() || !refunds.refundCreationEnabled()) {
            log.warn("share refund {} pending: WeChat refund not enabled", outRefundNo);
            return false;
        }
        try {
            WechatRefundGateway.RefundResult result = "PROCESSING".equals(status)
                    ? refunds.queryRefund(outRefundNo)
                    : refunds.createRefund(transactionId, outRefundNo,
                            amount.movePointRight(2).longValueExact(),
                            total.movePointRight(2).longValueExact(), reason);
            String next = switch (result.status() == null ? "" : result.status()) {
                case "SUCCESS" -> "SUCCESS";
                case "CLOSED" -> "CLOSED";
                case "ABNORMAL" -> "ABNORMAL";
                default -> "PROCESSING";
            };
            Boolean done = inTx(() -> {
                int changed = jdbc.update("""
                        UPDATE share_payment_refund
                        SET status=?, refund_id=COALESCE(?,refund_id), updated_at=NOW(3)
                        WHERE id=? AND status IN ('PENDING','PROCESSING')
                        """, next, result.refundId(), refundRowId);
                if (changed == 1)
                    ShareOrderHooks.log(jdbc, merchantId, shareOrderId, null, null,
                            "SYSTEM", null, "REFUND_" + next,
                            reason + " 退款" + amount + " 退款单号" + outRefundNo);
                return changed == 1 && "SUCCESS".equals(next);
            });
            if (Boolean.TRUE.equals(done))
                notifyRefund(merchantId, shareOrderId, amount, reason, refundRowId);
            return Boolean.TRUE.equals(done);
        } catch (WechatRefundGateway.RefundNotFoundException e) {
            // Create never landed; safe to retry with the same number.
            jdbc.update("UPDATE share_payment_refund SET status='PENDING', updated_at=NOW(3) WHERE id=? AND status='PROCESSING'",
                    refundRowId);
            return false;
        } catch (RuntimeException e) {
            log.warn("share refund {} execution deferred: {}", outRefundNo, e.getMessage());
            jdbc.update("""
                    UPDATE share_payment_refund
                    SET status='PROCESSING', failure_message=?, updated_at=NOW(3) WHERE id=? AND status IN ('PENDING','PROCESSING')
                    """, truncate(e.getMessage(), 255), refundRowId);
            return false;
        }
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
            Attempt latest = latestAttempt(row);
            if (latest != null && List.of("PREPAY", "UNKNOWN", "CREATING").contains(latest.status())
                    && wechat.isEnabled()) {
                if ("WAIT".equals(reconcileAttempt(latest, true))) continue;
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
