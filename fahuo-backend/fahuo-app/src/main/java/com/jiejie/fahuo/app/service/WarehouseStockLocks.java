package com.jiejie.fahuo.app.service;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ResultSetExtractor;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.Collection;
import java.util.List;
import java.util.Comparator;
import java.util.ArrayList;

/**
 * Parent-row coordination for warehouse stock.
 *
 * Normal order, fulfillment, purchase and stock-operation flows take shared
 * locks on only the warehouse rows they use. Shared parent locks protect the
 * warehouse status/configuration while allowing independent orders and SKUs
 * to proceed concurrently. Inventory rows remain exact-key exclusive locks.
 *
 * Exclusive warehouse locks are reserved for configuration changes. The
 * merchant-wide exclusive fence is reserved for operations which really
 * change merchant-wide warehouse selection (for example, changing the default).
 * No external API call belongs inside this lock scope.
 */
final class WarehouseStockLocks {
    private WarehouseStockLocks() {}

    static Long merchantShared(JdbcTemplate jdbc,long merchant) {
        requireTransaction();
        return jdbc.query("SELECT id FROM sys_merchant WHERE id=? FOR SHARE",
                r->r.next()?r.getLong(1):null,merchant);
    }

    static Warehouse warehouseShared(JdbcTemplate jdbc,long merchant,long id) {
        requireTransaction();
        return jdbc.query("""
                SELECT id,warehouse_name,status,is_default,sort_order
                FROM warehouse FORCE INDEX (uk_warehouse_merchant_id)
                WHERE merchant_id=? AND id=? FOR SHARE
                """,r->r.next()?new Warehouse(r.getLong(1),r.getString(2),r.getInt(3),
                r.getBoolean(4),r.getInt(5)):null,merchant,id);
    }

    static Warehouse warehouseExclusive(JdbcTemplate jdbc,long merchant,long id) {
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

    static List<Warehouse> warehousesShared(JdbcTemplate jdbc,long merchant,Collection<Long> ids) {
        requireTransaction();
        List<Warehouse> rows=new ArrayList<>();
        for(long id:orderedIds(ids)) {
            Warehouse w=warehouseShared(jdbc,merchant,id);
            if(w!=null)rows.add(w);
        }
        return List.copyOf(rows);
    }

    static List<Warehouse> warehousesExclusive(JdbcTemplate jdbc,long merchant,Collection<Long> ids) {
        requireTransaction();
        List<Warehouse> rows=new ArrayList<>();
        for(long id:orderedIds(ids)) {
            Warehouse w=warehouseExclusive(jdbc,merchant,id);
            if(w!=null)rows.add(w);
        }
        return List.copyOf(rows);
    }

    /**
     * Checkout only fences active warehouses with positive available stock for
     * at least one SKU in this cart. Warehouses whose matching inventory rows
     * are fully reserved/empty do not block independent checkouts. A warehouse
     * which gains stock after candidate discovery is deferred to the next confirmation.
     */
    static List<Warehouse> checkoutWarehouses(JdbcTemplate jdbc,long merchant,Collection<Long> skuIds) {
        requireTransaction();
        List<Long> skus=skuIds.stream().distinct().sorted().toList();
        if(skus.isEmpty())return List.of();
        String placeholders=String.join(",",java.util.Collections.nCopies(skus.size(),"?"));
        List<Object> args=new ArrayList<>();
        args.add(merchant);
        args.addAll(skus);
        List<Long> ids=jdbc.queryForList("""
                SELECT DISTINCT i.warehouse_id
                FROM inventory i FORCE INDEX (idx_inventory_sku)
                JOIN warehouse w ON w.merchant_id=i.merchant_id AND w.id=i.warehouse_id
                WHERE i.merchant_id=? AND i.sku_id IN (""" + placeholders + """
                ) AND w.status=1
                  AND i.on_hand_qty>i.reserved_qty
                ORDER BY i.warehouse_id
                """,Long.class,args.toArray());
        return warehousesShared(jdbc,merchant,ids).stream()
                .filter(w->w.status()==1).toList();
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
