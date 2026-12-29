package com.jiejie.fahuo.app.service;

import com.jiejie.fahuo.common.exception.BusinessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

@Service
public class AdminPaymentQueryService {
    private static final Set<String> STATES = Set.of("CREATING", "PREPAY", "UNKNOWN", "SUCCESS", "CLOSED", "FAILED");
    private final JdbcTemplate jdbc;

    public AdminPaymentQueryService(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    /**
     * Every payment attempt, normal and share alike. Share prepayments live
     * in share_payment_transaction (no sales order exists until review
     * conversion), so the share branch LEFT JOINs the converted sales order
     * and falls back to a synthetic SHARE-{id} order number, the share-order
     * status and its approved/input amount before conversion. Mock share
     * attempts stay visible for support but carry paymentChannel=MOCK.
     * reviewOnly keeps its meaning (sales orders in PAYMENT_REVIEW), which
     * share attempts never enter, so the share branch drops out then.
     */
    public PaymentPage list(long merchantId, String orderNo, String status, boolean reviewOnly, int page, int pageSize) {
        if (page < 1 || pageSize < 1 || pageSize > 100 || page > 100000
                || (orderNo != null && orderNo.length() > 32)
                || (status != null && !status.isBlank() && !STATES.contains(status))) {
            throw BusinessException.badRequest("PAYMENT_QUERY_INVALID", "支付查询参数无效");
        }
        boolean hasOrderNo = orderNo != null && !orderNo.isBlank();
        boolean hasStatus = status != null && !status.isBlank();

        StringBuilder normal = new StringBuilder("""
                SELECT o.order_no AS order_no,o.order_status AS order_status,
                       o.payment_status AS payment_status,o.payment_review_reason AS review_reason,
                       o.payable_amount AS payable_amount,o.paid_amount AS paid_amount,
                       p.out_trade_no AS out_trade_no,p.transaction_id AS transaction_id,
                       p.attempt_no AS attempt_no,p.amount AS amount,p.currency AS currency,
                       p.status AS status,p.failure_code AS failure_code,
                       p.created_at AS created_at,p.success_time AS success_time,
                       'NORMAL' AS source,p.payment_channel AS payment_channel,p.id AS attempt_id
                FROM payment_transaction p
                JOIN sales_order o ON o.merchant_id=p.merchant_id AND o.id=p.order_id
                WHERE p.merchant_id=?
                """);
        List<Object> args = new ArrayList<>();
        args.add(merchantId);
        if (hasOrderNo) { normal.append(" AND o.order_no=?"); args.add(orderNo.trim()); }
        if (hasStatus) { normal.append(" AND p.status=?"); args.add(status); }
        if (reviewOnly) normal.append(" AND o.order_status='PAYMENT_REVIEW'");

        StringBuilder share = new StringBuilder("""
                SELECT COALESCE(o.order_no,CONCAT('SHARE-',so.id)) AS order_no,
                       COALESCE(o.order_status,so.status) AS order_status,
                       COALESCE(o.payment_status,so.status) AS payment_status,
                       o.payment_review_reason AS review_reason,
                       COALESCE(o.payable_amount,
                           CASE WHEN so.amount_approved IS NOT NULL
                                THEN so.amount_approved+COALESCE(so.freight,0)
                                ELSE so.amount_input END) AS payable_amount,
                       COALESCE(o.paid_amount,so.paid_amount,0) AS paid_amount,
                       sp.out_trade_no AS out_trade_no,sp.transaction_id AS transaction_id,
                       sp.attempt_no AS attempt_no,sp.amount AS amount,sp.currency AS currency,
                       sp.status AS status,sp.failure_code AS failure_code,
                       sp.created_at AS created_at,sp.success_time AS success_time,
                       'SHARE' AS source,sp.payment_channel AS payment_channel,sp.id AS attempt_id
                FROM share_payment_transaction sp
                JOIN share_order so ON so.merchant_id=sp.merchant_id AND so.id=sp.share_order_id
                LEFT JOIN sales_order o ON o.merchant_id=so.merchant_id AND o.id=so.sales_order_id
                WHERE sp.merchant_id=?
                """);
        args.add(merchantId);
        if (hasOrderNo) {
            share.append(" AND (o.order_no=? OR CONCAT('SHARE-',so.id)=?)");
            args.add(orderNo.trim());
            args.add(orderNo.trim());
        }
        if (hasStatus) { share.append(" AND sp.status=?"); args.add(status); }
        if (reviewOnly) share.append(" AND 1=0");

        String union = normal + " UNION ALL " + share;
        Long total = jdbc.queryForObject(
                "SELECT COUNT(*) FROM (" + union + ") attempts", Long.class, args.toArray());
        args.add(pageSize);
        args.add((long) (page - 1) * pageSize);
        List<PaymentView> items = jdbc.query(
                "SELECT * FROM (" + union + ") attempts"
                        + " ORDER BY created_at DESC,source,attempt_id DESC LIMIT ? OFFSET ?",
                (rs, n) -> new PaymentView(
                        rs.getString("order_no"), rs.getString("order_status"), rs.getString("payment_status"),
                        rs.getString("review_reason"), rs.getBigDecimal("payable_amount"),
                        rs.getBigDecimal("paid_amount"), rs.getString("out_trade_no"), rs.getString("transaction_id"),
                        rs.getInt("attempt_no"), rs.getBigDecimal("amount"), rs.getString("currency"),
                        rs.getString("status"), rs.getString("failure_code"),
                        rs.getObject("created_at", LocalDateTime.class), rs.getObject("success_time", LocalDateTime.class),
                        rs.getString("source"), rs.getString("payment_channel")),
                args.toArray());
        return new PaymentPage(items, total == null ? 0 : total, page, pageSize);
    }

    public record PaymentPage(List<PaymentView> items, long total, int page, int pageSize) {}
    public record PaymentView(String orderNo, String orderStatus, String paymentStatus, String reviewReason,
                              BigDecimal payableAmount, BigDecimal paidAmount, String outTradeNo, String transactionId,
                              int attemptNo, BigDecimal amount, String currency, String status, String failureCode,
                              LocalDateTime createdAt, LocalDateTime successTime,
                              String source, String paymentChannel) {}
}
