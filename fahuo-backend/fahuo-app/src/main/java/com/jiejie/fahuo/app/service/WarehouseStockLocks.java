package com.jiejie.fahuo.app.service;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ResultSetExtractor;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.Collection;
import java.util.List;
import java.util.Comparator;
import java.util.ArrayList;

/**
 * Shared helpers for warehouse configuration and stock locking.
 * Warehouse/transfer mutations lock their exact parent warehouse rows before stock rows.
 * Checkout reads the stable active-warehouse set under the merchant shared fence,
 * then locks the candidate SKU inventory rows in deterministic warehouse/SKU order;
 * it must not X-lock every warehouse for each order.
 * Configuration writers take the merchant fence exclusively. No external API call
 * belongs inside this database lock scope.
 */
final class WarehouseStockLocks {
    private WarehouseStockLocks() {}

    static void merchantShared(JdbcTemplate jdbc,long merchant) {
        requireTransaction();
        jdbc.query("SELECT id FROM sys_merchant WHERE id=? FOR SHARE",
                r->r.next()?r.getLong(1):null,merchant);
    }

    static Warehouse warehouse(JdbcTemplate jdbc,long merchant,long id) {
        requireTransaction();
        return jdbc.query("""
                SELECT id,warehouse_name,status,is_default,sort_order
                FROM warehouse FORCE INDEX (uk_warehouse_merchant_id)
                WHERE merchant_id=? AND id=? FOR UPDATE
                """,r->r.next()?new Warehouse(r.getLong(1),r.getString(2),r.getInt(3),
                r.getBoolean(4),r.getInt(5)):null,merchant,id);
    }

    static List<Long> orderedIds(Collection<Long> ids) {
        return ids.stream().distinct().sorted().toList();
    }

    static List<Warehouse> warehouses(JdbcTemplate jdbc,long merchant,Collection<Long> ids) {
        List<Warehouse> rows=new ArrayList<>();
        for(long id:orderedIds(ids)) {
            Warehouse w=warehouse(jdbc,merchant,id);
            if(w!=null)rows.add(w);
        }
        return List.copyOf(rows);
    }

    static List<Warehouse> checkoutWarehouses(JdbcTemplate jdbc,long merchant) {
        requireTransaction();
        // The caller holds the merchant shared fence. Warehouse configuration writers
        // take the merchant row exclusively, so this consistent read sees a stable
        // active-warehouse set without X-locking every warehouse for every checkout.
        // Inventory rows are still locked later, in deterministic warehouse/SKU order.
        return jdbc.query("""
                SELECT id,warehouse_name,status,is_default,sort_order
                FROM warehouse
                WHERE merchant_id=? AND status=1
                ORDER BY id
                """,(r,n)->new Warehouse(r.getLong(1),r.getString(2),r.getInt(3),
                r.getBoolean(4),r.getInt(5)),merchant);
    }

    static <T> T stock(JdbcTemplate jdbc,long merchant,long warehouse,long sku,String columns,
                       ResultSetExtractor<T> reader) {
        requireTransaction();
        return jdbc.query("SELECT "+columns+" FROM inventory FORCE INDEX (uk_inventory_warehouse_sku)"
                +" WHERE merchant_id=? AND warehouse_id=? AND sku_id=? FOR UPDATE",
                reader,merchant,warehouse,sku);
    }

    static List<StockKey> orderedStock(Collection<StockKey> keys) {
        return keys.stream().distinct().sorted(Comparator.comparingLong(StockKey::warehouse)
                .thenComparingLong(StockKey::sku)).toList();
    }

    static void stockRows(JdbcTemplate jdbc,long merchant,Collection<StockKey> keys) {
        for(StockKey key:orderedStock(keys))
            stock(jdbc,merchant,key.warehouse(),key.sku(),"id",r->r.next()?r.getLong(1):null);
    }

    private static void requireTransaction() {
        if(!TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("仓库及库存锁必须在业务事务内获取");
    }

    record Warehouse(long id,String name,int status,boolean preferred,int sortOrder) {}
    record StockKey(long warehouse,long sku) {}
}
