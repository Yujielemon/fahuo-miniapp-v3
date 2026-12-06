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

    public PaymentPage list(long merchantId, String orderNo, String status, boolean reviewOnly, int page, int pageSize) {
        if (page < 1 || pageSize < 1 || pageSize > 100 || page > 100000
                || (orderNo != null && orderNo.length() > 32)
                || (status != null && !status.isBlank() && !STATES.contains(status))) {
            throw BusinessException.badRequest("PAYMENT_QUERY_INVALID", "支付查询参数无效");
        }
        StringBuilder from = new StringBuilder("""
                FROM payment_transaction p
                JOIN sales_order o ON o.merchant_id=p.merchant_id AND o.id=p.order_id
                WHERE p.merchant_id=?
                """);
        List<Object> args = new ArrayList<>();
        args.add(merchantId);
        if (orderNo != null && !orderNo.isBlank()) {
            from.append(" AND o.order_no=?");
            args.add(orderNo.trim());
        }
        if (status != null && !status.isBlank()) {
            from.append(" AND p.status=?");
            args.add(status);
        }
        if (reviewOnly) from.append(" AND o.order_status='PAYMENT_REVIEW'");
        Long total = jdbc.queryForObject("SELECT COUNT(*) " + from, Long.class, args.toArray());
        args.add(pageSize);
        args.add((long)(page - 1) * pageSize);
        List<PaymentView> items = jdbc.query("""
                SELECT o.order_no,o.order_status,o.payment_status,o.payment_review_reason,
                       o.payable_amount,o.paid_amount,p.out_trade_no,p.transaction_id,p.attempt_no,
                       p.amount,p.currency,p.status,p.failure_code,p.created_at,p.success_time
                """ + from + " ORDER BY p.created_at DESC,p.id DESC LIMIT ? OFFSET ?",
                (rs, n) -> new PaymentView(
                        rs.getString("order_no"), rs.getString("order_status"), rs.getString("payment_status"),
                        rs.getString("payment_review_reason"), rs.getBigDecimal("payable_amount"),
                        rs.getBigDecimal("paid_amount"), rs.getString("out_trade_no"), rs.getString("transaction_id"),
                        rs.getInt("attempt_no"), rs.getBigDecimal("amount"), rs.getString("currency"),
                        rs.getString("status"), rs.getString("failure_code"),
                        rs.getObject("created_at", LocalDateTime.class), rs.getObject("success_time", LocalDateTime.class)),
                args.toArray());
        return new PaymentPage(items, total == null ? 0 : total, page, pageSize);
    }

    public record PaymentPage(List<PaymentView> items, long total, int page, int pageSize) {}
    public record PaymentView(String orderNo, String orderStatus, String paymentStatus, String reviewReason,
                              BigDecimal payableAmount, BigDecimal paidAmount, String outTradeNo, String transactionId,
                              int attemptNo, BigDecimal amount, String currency, String status, String failureCode,
                              LocalDateTime createdAt, LocalDateTime successTime) {}
}
