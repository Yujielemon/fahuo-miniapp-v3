package com.jiejie.fahuo.app.service;

import com.jiejie.fahuo.auth.model.ConsumerPrincipal;
import com.jiejie.fahuo.common.exception.BusinessException;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.transaction.PlatformTransactionManager;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/**
 * V4-C F06/F11: the consumer share list joins the converted formal
 * order's real category in one scoped query and pages past the legacy
 * latest-50 cap. Captures SQL/args only; no database is touched.
 */
class ShareOrderMineListTest {
    private static final class CapturingJdbc extends JdbcTemplate {
        String sql;
        Object[] args;
        int calls;

        @Override
        public <T> List<T> query(String sql, RowMapper<T> rowMapper, Object... args) {
            this.sql = sql;
            this.args = args;
            this.calls++;
            return List.of();
        }
    }

    private final CapturingJdbc jdbc = new CapturingJdbc();
    private final ShareOrderService service = new ShareOrderService(jdbc,
            mock(PlatformTransactionManager.class), null, null, null);
    private final ConsumerPrincipal principal = new ConsumerPrincipal(42L, 9L, "Test", 3L);

    @Test
    void legacyMineKeepsLatestFiftyWithoutCursor() {
        service.mine(principal);
        assertEquals(1, jdbc.calls, "one query, no per-row lookup");
        assertArrayEquals(new Object[]{9L, 42L, 50}, jdbc.args);
        assertFalse(jdbc.sql.contains("so.id<?"));
        assertTrue(jdbc.sql.contains("ORDER BY so.id DESC LIMIT ?"));
    }

    @Test
    void pagedMineUsesCursorAndSizeWithMerchantCustomerScope() {
        service.mine(principal, 100L, 21);
        assertEquals(1, jdbc.calls);
        assertArrayEquals(new Object[]{9L, 42L, 100L, 21}, jdbc.args);
        assertTrue(jdbc.sql.contains("so.merchant_id=? AND so.customer_id=?"));
        assertTrue(jdbc.sql.contains("so.id<?"));
    }

    @Test
    void convertedRowsCarryFormalCategoryFromScopedJoin() {
        service.mine(principal, null, 20);
        assertTrue(jdbc.sql.contains("LEFT JOIN sales_order o"));
        assertTrue(jdbc.sql.contains("o.merchant_id=so.merchant_id"));
        assertTrue(jdbc.sql.contains("o.customer_id=so.customer_id"));
        assertTrue(jdbc.sql.contains("o.id=so.sales_order_id"));
        assertTrue(jdbc.sql.contains("AS formal_category"));
        assertTrue(jdbc.sql.contains("AS formal_order_status"));
        assertTrue(jdbc.sql.contains("AS formal_fulfillment_status"));
        // Same category expression as the formal order list.
        assertTrue(jdbc.sql.contains("'SHIPPED'"));
        assertTrue(jdbc.sql.contains("'AFTERSALE'"));
    }

    @Test
    void invalidPaginationIsRejectedBeforeQuerying() {
        assertThrows(BusinessException.class, () -> service.mine(principal, null, 0));
        assertThrows(BusinessException.class, () -> service.mine(principal, null, 51));
        assertThrows(BusinessException.class, () -> service.mine(principal, 0L, 20));
        assertThrows(BusinessException.class, () -> service.mine(null, null, 20));
        assertEquals(0, jdbc.calls);
    }
}
