package com.jiejie.fahuo.app.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;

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
                            + "（订单ID=" + salesOrderId + "）");
            log.info("customer {} voided code {} replaced by formal code {} after payment",
                    customerId, row[0], fresh);
        } else {
            jdbc.update("""
                    UPDATE customer
                    SET code_status='FORMAL', code_formalized_at=NOW(3)
                    WHERE merchant_id=? AND id=? AND code_status='TEMPORARY'
                    """, merchantId, customerId);
            log(jdbc, merchantId, null, null, customerId, "SYSTEM", null, "CODE_FORMALIZED",
                    "临时编号" + row[0] + "付款转正（订单ID=" + salesOrderId + "）");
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
                      AND status IN ('PENDING_REVIEW','PRICE_CONFIRMING','APPROVED','PAID'))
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
