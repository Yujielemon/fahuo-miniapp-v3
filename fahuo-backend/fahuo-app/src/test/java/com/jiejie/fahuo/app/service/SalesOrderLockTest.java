package com.jiejie.fahuo.app.service;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ResultSetExtractor;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class SalesOrderLockTest {
    private static final String PREFIX="SELECT id FROM sales_order FORCE INDEX (uk_sales_order_merchant_no)"
            +" WHERE merchant_id=? AND order_no=?";

    @Test
    void allExistingOrderLockPathsUseTheSameIndex() {
        RecordingJdbc jdbc=new RecordingJdbc();
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            SalesOrderLock.idByNumber(jdbc,7,"ORDER-1");
            SalesOrderLock.byId(jdbc,7,11,"id",r->null);
            SalesOrderLock.byCustomerNumber(jdbc,7,19,"ORDER-1","id",r->null);
            SalesOrderLock.byNumberSkipLocked(jdbc,7,"ORDER-1","id",r->null);
            String fence="SELECT id FROM sys_merchant WHERE id=? FOR SHARE";
            assertEquals(List.of(fence,
                    PREFIX+" FOR UPDATE",fence,
                    "SELECT order_no FROM sales_order WHERE merchant_id=? AND id=?",
                    PREFIX+" AND id=? FOR UPDATE",fence,
                    PREFIX+" AND customer_id=? FOR UPDATE",fence,
                    PREFIX+" FOR UPDATE SKIP LOCKED"),jdbc.sql);
            assertEquals(List.of(List.of(7L),List.of(7L,"ORDER-1"),List.of(7L),List.of(7L,11L),
                    List.of(7L,"ORDER-1",11L),List.of(7L),List.of(7L,"ORDER-1",19L),
                    List.of(7L),List.of(7L,"ORDER-1")),jdbc.args);
        } finally {
            TransactionSynchronizationManager.setActualTransactionActive(false);
        }
    }

    @Test
    void rejectsLockOutsideTransactionBeforeExecutingSql() {
        RecordingJdbc jdbc=new RecordingJdbc();
        assertThrows(IllegalStateException.class,()->SalesOrderLock.idByNumber(jdbc,7,"ORDER-1"));
        assertThrows(IllegalStateException.class,()->SalesOrderLock.byId(jdbc,7,11,"id",r->null));
        assertTrue(jdbc.sql.isEmpty());
    }

    private static final class RecordingJdbc extends JdbcTemplate {
        final List<String> sql=new ArrayList<>();
        final List<List<Object>> args=new ArrayList<>();
        @Override
        @SuppressWarnings("unchecked")
        public <T> T query(String statement,ResultSetExtractor<T> extractor,Object... values) {
            sql.add(statement);
            args.add(List.of(values));
            if(statement.startsWith("SELECT order_no "))return (T)"ORDER-1";
            return null;
        }
    }
}
