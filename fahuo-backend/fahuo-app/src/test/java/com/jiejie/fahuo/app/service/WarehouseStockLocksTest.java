package com.jiejie.fahuo.app.service;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ResultSetExtractor;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.util.ArrayList;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class WarehouseStockLocksTest {
    @Test
    void warehouseAndStockLocksUseSortedExactKeysRegardlessOfInput() {
        RecordingJdbc jdbc=new RecordingJdbc();
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            WarehouseStockLocks.merchantShared(jdbc,7);
            WarehouseStockLocks.warehouses(jdbc,7,List.of(9L,2L,9L));
            WarehouseStockLocks.stockRows(jdbc,7,List.of(
                    new WarehouseStockLocks.StockKey(9,3),new WarehouseStockLocks.StockKey(2,8),
                    new WarehouseStockLocks.StockKey(2,1),new WarehouseStockLocks.StockKey(2,1)));
            assertEquals(List.of(List.of(7L),List.of(7L,2L),List.of(7L,9L),
                    List.of(7L,2L,1L),List.of(7L,2L,8L),List.of(7L,9L,3L)),jdbc.args);
            assertTrue(jdbc.sql.get(0).endsWith("FOR SHARE"));
            assertTrue(jdbc.sql.get(1).contains("FORCE INDEX (uk_warehouse_merchant_id)"));
            assertTrue(jdbc.sql.get(3).contains("FORCE INDEX (uk_inventory_warehouse_sku)"));
            assertTrue(jdbc.sql.subList(1,6).stream().allMatch(s->s.strip().endsWith("FOR UPDATE")));
        }finally {
            TransactionSynchronizationManager.setActualTransactionActive(false);
        }
    }

    @Test
    void lockOutsideTransactionFailsBeforeSql() {
        RecordingJdbc jdbc=new RecordingJdbc();
        assertThrows(IllegalStateException.class,()->WarehouseStockLocks.merchantShared(jdbc,7));
        assertThrows(IllegalStateException.class,()->WarehouseStockLocks.warehouse(jdbc,7,2));
        assertThrows(IllegalStateException.class,()->WarehouseStockLocks.stock(jdbc,7,2,3,"id",r->null));
        assertTrue(jdbc.sql.isEmpty());
    }

    private static final class RecordingJdbc extends JdbcTemplate {
        final List<String> sql=new ArrayList<>();
        final List<List<Object>> args=new ArrayList<>();
        @Override public <T> T query(String statement,ResultSetExtractor<T> extractor,Object... values){
            sql.add(statement);args.add(List.of(values));return null;
        }
    }
}
