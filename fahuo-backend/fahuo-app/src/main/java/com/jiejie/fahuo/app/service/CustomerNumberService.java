package com.jiejie.fahuo.app.service;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Locale;

@Service
public class CustomerNumberService {
    private final JdbcTemplate jdbc;

    public CustomerNumberService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Allocates one merchant-scoped, monotonically increasing customer number.
     * The sequence row is locked in the same transaction as the increment so
     * concurrent first-time WeChat logins cannot receive the same number.
     */
    @Transactional
    public String nextCustomerNo(long merchantId) {
        if (merchantId <= 0) {
            throw new IllegalArgumentException("商家 ID 无效");
        }

        jdbc.update("""
                INSERT IGNORE INTO customer_no_sequence (merchant_id, next_number)
                VALUES (?, 1)
                """, merchantId);

        Long next = jdbc.queryForObject("""
                SELECT next_number
                FROM customer_no_sequence
                WHERE merchant_id=?
                FOR UPDATE
                """, Long.class, merchantId);

        if (next == null || next <= 0 || next == Long.MAX_VALUE) {
            throw new IllegalStateException("客户编号序列不可用");
        }

        int updated = jdbc.update("""
                UPDATE customer_no_sequence
                SET next_number=next_number+1
                WHERE merchant_id=? AND next_number=?
                """, merchantId, next);
        if (updated != 1) {
            throw new IllegalStateException("客户编号分配失败");
        }

        return "KH" + String.format(Locale.ROOT, "%06d", next);
    }
}
