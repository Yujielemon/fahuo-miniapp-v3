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
            WarehouseStockLocks.warehousesShared(jdbc,7,List.of(9L,2L,9L));
            WarehouseStockLocks.stockRows(jdbc,7,List.of(
                    new WarehouseStockLocks.StockKey(9,3),new WarehouseStockLocks.StockKey(2,8),
                    new WarehouseStockLocks.StockKey(2,1),new WarehouseStockLocks.StockKey(2,1)));
            assertEquals(List.of(List.of(7L),List.of(7L,2L),List.of(7L,9L),
                    List.of(7L,2L,1L),List.of(7L,2L,8L),List.of(7L,9L,3L)),jdbc.args);
            assertTrue(jdbc.sql.get(0).endsWith("FOR SHARE"));
            assertTrue(jdbc.sql.get(1).contains("FORCE INDEX (uk_warehouse_merchant_id)"));
            assertTrue(jdbc.sql.get(3).contains("FORCE INDEX (uk_inventory_warehouse_sku)"));
            assertTrue(jdbc.sql.subList(1,3).stream().allMatch(s->s.strip().endsWith("FOR SHARE")));
            assertTrue(jdbc.sql.subList(3,6).stream().allMatch(s->s.strip().endsWith("FOR UPDATE")));
        }finally {
            TransactionSynchronizationManager.setActualTransactionActive(false);
        }
    }

    @Test
    void exclusiveWarehouseLocksAreExplicitAndSorted() {
        RecordingJdbc jdbc=new RecordingJdbc();
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            WarehouseStockLocks.warehousesExclusive(jdbc,7,List.of(9L,2L));
            assertEquals(List.of(List.of(7L,2L),List.of(7L,9L)),jdbc.args);
            assertTrue(jdbc.sql.stream().allMatch(s->s.strip().endsWith("FOR UPDATE")));
        }finally {
            TransactionSynchronizationManager.setActualTransactionActive(false);
        }
    }

    @Test
    void checkoutDiscoversOnlyWarehousesContainingCartSkus() {
        RecordingJdbc jdbc=new RecordingJdbc();
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            WarehouseStockLocks.checkoutWarehouses(jdbc,7,List.of(8L,3L,8L));
            assertEquals(1,jdbc.sql.size());
            assertTrue(jdbc.sql.get(0).contains("FROM inventory i FORCE INDEX (idx_inventory_sku)"));
            assertTrue(jdbc.sql.get(0).contains("i.sku_id IN (?,?)"));
            assertTrue(jdbc.sql.get(0).contains("w.status=1"));
            assertTrue(jdbc.sql.get(0).contains("i.on_hand_qty>i.reserved_qty"));
            assertTrue(jdbc.sql.get(0).contains("ORDER BY i.warehouse_id"));
            assertEquals(List.of(List.of(7L,3L,8L)),jdbc.args);
        }finally {
            TransactionSynchronizationManager.setActualTransactionActive(false);
        }
    }

    @Test
    void lockOutsideTransactionFailsBeforeSql() {
        RecordingJdbc jdbc=new RecordingJdbc();
        assertThrows(IllegalStateException.class,()->WarehouseStockLocks.merchantShared(jdbc,7));
        assertThrows(IllegalStateException.class,()->WarehouseStockLocks.warehouseShared(jdbc,7,2));
        assertThrows(IllegalStateException.class,()->WarehouseStockLocks.warehouseExclusive(jdbc,7,2));
        assertThrows(IllegalStateException.class,()->WarehouseStockLocks.stock(jdbc,7,2,3,"id",r->null));
        assertThrows(IllegalStateException.class,()->WarehouseStockLocks.checkoutWarehouses(jdbc,7,List.of(3L)));
        assertTrue(jdbc.sql.isEmpty());
    }

    private static final class RecordingJdbc extends JdbcTemplate {
        final List<String> sql=new ArrayList<>();
        final List<List<Object>> args=new ArrayList<>();
        @Override public <T> T query(String statement,ResultSetExtractor<T> extractor,Object... values){
            sql.add(statement);args.add(List.of(values));return null;
        }
        @Override public <T> List<T> queryForList(String statement,Class<T> elementType,Object... values){
            sql.add(statement);args.add(List.of(values));return List.of();
        }
    }
}
