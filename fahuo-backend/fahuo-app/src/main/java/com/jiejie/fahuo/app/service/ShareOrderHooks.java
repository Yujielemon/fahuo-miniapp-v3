package com.jiejie.fahuo.app.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

/**
 * Lifecycle hooks connecting share orders / temporary customer numbers to the
 * existing sales-order chain. Static JDBC helpers in the same style as
 * {@link OrderFulfillmentTaskGenerator}: every method must run inside the
 * caller's business transaction (payment settlement, order close, review),
 * so a share-order transition can never commit without the order transition
 * that caused it, and vice versa. All transitions are idempotent and write
 * share_order_log rows; staff-initiated actions additionally land in
 * sys_operation_log at their call sites.
 */
final class ShareOrderHooks {
    private static final Logger log = LoggerFactory.getLogger(ShareOrderHooks.class);

    private ShareOrderHooks() {}

    static void log(JdbcTemplate jdbc, long merchantId, Long shareOrderId, Long shareLinkId,
                    Long customerId, String actorType, Long actorId, String action, String detail) {
        jdbc.update("""
                INSERT INTO share_order_log
                    (merchant_id, share_order_id, share_link_id, customer_id,
                     actor_type, actor_id, action, detail)
                VALUES (?,?,?,?,?,?,?,?)
                """, merchantId, shareOrderId, shareLinkId, customerId,
                actorType, actorId, action, detail == null ? null
                        : detail.substring(0, Math.min(500, detail.length())));
    }

    /**
     * Payment succeeded and the sales order is PAID: the linked share order
     * (if any) becomes PAID and the customer's temporary number is
     * formalised. Called from OrderFulfillmentTaskGenerator, which every
     * settlement path (first settlement, duplicate callback, PAYMENT_REVIEW
     * repair, manual task regeneration) passes through with the order row
     * already locked and verified PAID/PAID.
     */
    static void onOrderPaid(JdbcTemplate jdbc, long merchantId, long salesOrderId) {
        List<long[]> shareOrders = jdbc.query("""
                SELECT id, customer_id FROM share_order
                WHERE merchant_id=? AND sales_order_id=? AND status='APPROVED'
                FOR UPDATE
                """, (r, n) -> new long[]{r.getLong(1), r.getLong(2)}, merchantId, salesOrderId);
        for (long[] row : shareOrders) {
            jdbc.update("""
                    UPDATE share_order SET status='PAID', updated_at=NOW(3)
                    WHERE merchant_id=? AND id=? AND status='APPROVED'
                    """, merchantId, row[0]);
            log(jdbc, merchantId, row[0], null, row[1], "SYSTEM", null, "PAID",
                    "正式订单付款成功，分享单完成");
            log.info("share order {} paid via sales order {}", row[0], salesOrderId);
        }
        Long customerId = jdbc.query(
                "SELECT customer_id FROM sales_order WHERE merchant_id=? AND id=?",
                r -> r.next() ? r.getLong(1) : null, merchantId, salesOrderId);
        if (customerId != null) formalizeCustomerCode(jdbc, merchantId, customerId, salesOrderId);
    }

    /**
     * An unpaid sales order was closed (payment deadline expired, or the
     * consumer cancelled it): the linked share order ends EXPIRED/CANCELLED
     * and the temporary number is voided when the customer has no paid order
     * and no other live share order. Called from
     * ConsumerOrderService.closeExpiredOrderInternal, the single close path
     * for expiry job, admin close and consumer cancel.
     */
    static void onOrderClosedUnpaid(JdbcTemplate jdbc, long merchantId, long salesOrderId,
                                    boolean expired) {
        List<long[]> shareOrders = jdbc.query("""
                SELECT id, customer_id FROM share_order
                WHERE merchant_id=? AND sales_order_id=? AND status='APPROVED'
                FOR UPDATE
                """, (r, n) -> new long[]{r.getLong(1), r.getLong(2)}, merchantId, salesOrderId);
        String next = expired ? "EXPIRED" : "CANCELLED";
        for (long[] row : shareOrders) {
            jdbc.update("""
                    UPDATE share_order SET status=?, updated_at=NOW(3)
                    WHERE merchant_id=? AND id=? AND status='APPROVED'
                    """, next, merchantId, row[0]);
            log(jdbc, merchantId, row[0], null, row[1], "SYSTEM", null, next,
                    expired ? "正式订单未付款超时关闭，分享单过期"
                            : "正式订单未付款取消，分享单取消");
            log.info("share order {} {} via closed sales order {}", row[0], next, salesOrderId);
            voidCustomerCodeIfOrphaned(jdbc, merchantId, row[1]);
        }
    }

    /**
     * First successful payment formalises the temporary number in place.
     * A VOIDED number is never revived: a fresh number is allocated from the
     * same sequence (the voided one stays in previous_customer_no for audit)
     * and immediately formalised.
     */
    static void formalizeCustomerCode(JdbcTemplate jdbc, long merchantId, long customerId,
                                      long salesOrderId) {
        String[] row = jdbc.query("""
                SELECT customer_no, code_status FROM customer
                WHERE merchant_id=? AND id=? FOR UPDATE
                """, r -> r.next() ? new String[]{r.getString(1), r.getString(2)} : null,
                merchantId, customerId);
        if (row == null || "FORMAL".equals(row[1])) return;
        if ("VOIDED".equals(row[1])) {
            String fresh = new CustomerNumberService(jdbc).nextCustomerNo(merchantId);
            jdbc.update("""
                    UPDATE customer
                    SET previous_customer_no=customer_no, customer_no=?,
                        code_status='FORMAL', code_assigned_at=NOW(3),
                        code_formalized_at=NOW(3), code_voided_at=NULL
                    WHERE merchant_id=? AND id=?
                    """, fresh, merchantId, customerId);
            log(jdbc, merchantId, null, null, customerId, "SYSTEM", null, "CODE_FORMALIZED",
                    "作废编号" + row[0] + "不复用，付款后分配正式编号" + fresh
                            + (salesOrderId > 0 ? "（订单ID=" + salesOrderId + "）" : "（分享单预付）"));
            log.info("customer {} voided code {} replaced by formal code {} after payment",
                    customerId, row[0], fresh);
        } else {
            jdbc.update("""
                    UPDATE customer
                    SET code_status='FORMAL', code_formalized_at=NOW(3)
                    WHERE merchant_id=? AND id=? AND code_status='TEMPORARY'
                    """, merchantId, customerId);
            log(jdbc, merchantId, null, null, customerId, "SYSTEM", null, "CODE_FORMALIZED",
                    "临时编号" + row[0] + "付款转正"
                            + (salesOrderId > 0 ? "（订单ID=" + salesOrderId + "）" : "（分享单预付）"));
            log.info("customer {} temporary code {} formalised after payment",
                    customerId, row[0]);
        }
    }

    /**
     * Voids a TEMPORARY number when nothing keeps it alive: no paid sales
     * order, no live share order (pending review / price confirming /
     * approved awaiting payment) and no unpaid normal order in flight.
     * The number itself is retained on the row for audit until the customer
     * returns and is allocated a fresh one; it is never reissued because
     * allocation always draws the next sequence value.
     *
     * @return true when the number was voided by this call
     */
    static boolean voidCustomerCodeIfOrphaned(JdbcTemplate jdbc, long merchantId, long customerId) {
        String[] row = jdbc.query("""
                SELECT customer_no, code_status FROM customer
                WHERE merchant_id=? AND id=? FOR UPDATE
                """, r -> r.next() ? new String[]{r.getString(1), r.getString(2)} : null,
                merchantId, customerId);
        if (row == null || !"TEMPORARY".equals(row[1])) return false;
        Integer keepers = jdbc.queryForObject("""
                SELECT
                  (SELECT COUNT(*) FROM sales_order
                    WHERE merchant_id=? AND customer_id=?
                      AND (payment_status='PAID' OR order_status='PENDING_PAYMENT'))
                + (SELECT COUNT(*) FROM share_order
                    WHERE merchant_id=? AND customer_id=?
                      AND status IN ('PENDING_PAYMENT','PENDING_REVIEW','PRICE_CONFIRMING','APPROVED','PAID'))
                """, Integer.class, merchantId, customerId, merchantId, customerId);
        if (keepers != null && keepers > 0) return false;
        jdbc.update("""
                UPDATE customer
                SET code_status='VOIDED', code_voided_at=NOW(3)
                WHERE merchant_id=? AND id=? AND code_status='TEMPORARY'
                """, merchantId, customerId);
        log(jdbc, merchantId, null, null, customerId, "SYSTEM", null, "CODE_VOIDED",
                "临时编号" + row[0] + "作废不复用（无已付款订单且无进行中分享单）");
        log.info("customer {} temporary code {} voided", customerId, row[0]);
        return true;
    }

    static String enqueuePaymentRefund(JdbcTemplate jdbc, long merchantId, long shareOrderId,
                                     Long customerId, long paymentId, BigDecimal part, String reason,
                                     String refundType) {
        return enqueueRefundRow(jdbc, merchantId, shareOrderId, customerId, paymentId, part,
                reason, refundType, null, null, null);
    }

    /** Aftersale refund leg against one original share payment (V55). */
    static String enqueueAftersaleRefund(JdbcTemplate jdbc, long merchantId, long shareOrderId,
                                         Long customerId, long paymentId, BigDecimal part,
                                         String reason, long aftersaleCaseId, long operatorId,
                                         String idempotencyKey) {
        return enqueueRefundRow(jdbc, merchantId, shareOrderId, customerId, paymentId, part,
                reason, "AFTERSALE", aftersaleCaseId, operatorId, idempotencyKey);
    }

    private static String enqueueRefundRow(JdbcTemplate jdbc, long merchantId, long shareOrderId,
                                           Long customerId, long paymentId, BigDecimal part,
                                           String reason, String refundType, Long aftersaleCaseId,
                                           Long operatorId, String idempotencyKey) {
        String outRefundNo = "SHR" + shareOrderId + "-"
                + UUID.randomUUID().toString().replace("-", "").substring(0, 16).toUpperCase();
        jdbc.update("""
                INSERT INTO share_payment_refund
                    (merchant_id, share_order_id, share_payment_id, out_refund_no,
                     amount, reason, refund_type, aftersale_case_id, operator_id,
                     idempotency_key, status)
                VALUES (?,?,?,?,?,?,?,?,?,?,'PENDING')
                """, merchantId, shareOrderId, paymentId, outRefundNo, part, reason,
                refundType, aftersaleCaseId, operatorId, idempotencyKey);
        log(jdbc, merchantId, shareOrderId, null, customerId, "SYSTEM", null,
                "REFUND_QUEUED", reason + " 退款" + part + " 退款单号" + outRefundNo);
        return outRefundNo;
    }

    static boolean hasOpenAttempt(JdbcTemplate jdbc, long merchantId, long id) {
        return Boolean.TRUE.equals(jdbc.query("""
                SELECT id FROM share_payment_transaction
                WHERE merchant_id=? AND share_order_id=? AND status IN ('CREATING','PREPAY','UNKNOWN')
                LIMIT 1 FOR UPDATE
                """, (org.springframework.jdbc.core.ResultSetExtractor<Boolean>) r -> r.next(), merchantId, id));
    }

    /**
     * V52: queues a refund of {@code amount} against the share order's
     * successful prepayments (latest payment first, split across payments
     * when the refund spans the initial prepay and a price-difference
     * top-up). Runs inside the caller's transaction (review reject /
     * price lowered / consumer rejects the raised price) so the state
     * change and the refund obligation commit together; actual WeChat
     * execution happens outside the transaction in SharePaymentService.
     * Idempotent per (share order, reason): a replayed transition does
     * not queue a second refund for the same reason.
     */
    static void queueRefund(JdbcTemplate jdbc, long merchantId, long shareOrderId,
                            Long customerId, BigDecimal amount, String reason, String refundType) {
        if (amount == null || amount.signum() <= 0) return;
        // reason is the refund-obligation identity (stable constant, never
        // embed amounts/notes). Reconcile totals instead of silently
        // returning: equal = replay, less = queue only the shortfall
        // (e.g. part CLOSED), more = data inconsistency, fail loudly.
        // ABNORMAL/CLOSED rows keep occupying quota until superseded by a
        // verified rebuild, so an unverified state can never double-refund.
        BigDecimal existing = jdbc.queryForObject("""
                SELECT COALESCE(SUM(amount),0) FROM share_payment_refund
                WHERE merchant_id=? AND share_order_id=? AND reason=? AND superseded=0
                """, BigDecimal.class, merchantId, shareOrderId, reason);
        if (existing == null) existing = BigDecimal.ZERO;
        if (existing.compareTo(amount) == 0) return;
        if (existing.compareTo(amount) > 0)
            throw new IllegalStateException("分享单已排队退款超过应退金额: 已排队"
                    + existing + " 应退" + amount + " 原因" + reason);
        amount = amount.subtract(existing);
        List<Object[]> payments = jdbc.query("""
                SELECT p.id, p.amount - COALESCE((
                    SELECT SUM(r.amount) FROM share_payment_refund r
                    WHERE r.share_payment_id=p.id AND r.superseded=0),0)
                FROM share_payment_transaction p
                WHERE p.merchant_id=? AND p.share_order_id=? AND p.status='SUCCESS'
                ORDER BY p.id DESC FOR UPDATE
                """, (r, n) -> new Object[]{r.getLong(1), r.getBigDecimal(2)},
                merchantId, shareOrderId);
        BigDecimal remaining = amount;
        for (Object[] payment : payments) {
            if (remaining.signum() <= 0) break;
            BigDecimal refundable = (BigDecimal) payment[1];
            if (refundable.signum() <= 0) continue;
            BigDecimal part = remaining.min(refundable);
            enqueuePaymentRefund(jdbc, merchantId, shareOrderId, customerId, (Long) payment[0], part, reason, refundType);
            remaining = remaining.subtract(part);
        }
        if (remaining.signum() > 0)
            throw new IllegalStateException("分享单可退金额不足，退款排队失败: " + remaining);
    }

    /**
     * Ensures the customer holds a live (TEMPORARY or FORMAL) number before
     * submitting a share order. Login already allocated a number; a customer
     * whose number was voided after an earlier failed share order gets a
     * fresh TEMPORARY number here. Returns the current customer_no.
     */
    static String ensureLiveCustomerCode(JdbcTemplate jdbc, long merchantId, long customerId) {
        String[] row = jdbc.query("""
                SELECT customer_no, code_status FROM customer
                WHERE merchant_id=? AND id=? FOR UPDATE
                """, r -> r.next() ? new String[]{r.getString(1), r.getString(2)} : null,
                merchantId, customerId);
        if (row == null) throw new IllegalStateException("客户不存在");
        if (!"VOIDED".equals(row[1])) return row[0];
        String fresh = new CustomerNumberService(jdbc).nextCustomerNo(merchantId);
        jdbc.update("""
                UPDATE customer
                SET previous_customer_no=customer_no, customer_no=?,
                    code_status='TEMPORARY', code_assigned_at=NOW(3),
                    code_formalized_at=NULL, code_voided_at=NULL
                WHERE merchant_id=? AND id=?
                """, fresh, merchantId, customerId);
        log(jdbc, merchantId, null, null, customerId, "CUSTOMER", customerId, "CODE_ASSIGNED",
                "旧编号" + row[0] + "已作废，重新分配临时编号" + fresh);
        log.info("customer {} reallocated temporary code {} (voided {})",
                customerId, fresh, row[0]);
        return fresh;
    }
}

