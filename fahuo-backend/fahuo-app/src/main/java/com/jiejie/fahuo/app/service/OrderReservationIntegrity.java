package com.jiejie.fahuo.app.service;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Called only after locking the sales order inside its settlement/expiry transaction. */
final class OrderReservationIntegrity {
    private OrderReservationIntegrity() {}

    static boolean matches(JdbcTemplate jdbc, long merchantId, long orderId, String expectedStatus) {
        if (!TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("库存预占校验必须在业务事务内执行");
        OrderScope scope = jdbc.query("""
                SELECT warehouse_id,fulfillment_mode FROM sales_order
                WHERE merchant_id=? AND id=? FOR UPDATE
                """, r -> r.next() ? new OrderScope(r.getLong(1), r.getString(2)) : null,
                merchantId, orderId);
        if (scope == null) return false;
        List<Item> items = jdbc.query("""
                SELECT id,sku_id,quantity FROM sales_order_item
                WHERE merchant_id=? AND order_id=? ORDER BY id FOR UPDATE
                """, (r,n) -> new Item(r.getLong(1),r.getLong(2),r.getLong(3)), merchantId,orderId);
        List<Reservation> reservations = jdbc.query("""
                SELECT order_item_id,sku_id,warehouse_id,quantity,status
                FROM sales_order_item_reservation WHERE merchant_id=? AND order_id=?
                ORDER BY id FOR UPDATE
                """, (r,n) -> new Reservation(r.getLong(1),r.getLong(2),r.getLong(3),r.getLong(4),r.getString(5)),
                merchantId,orderId);
        if (items.isEmpty() || reservations.isEmpty()) return false;
        Map<Long,Item> byId = new HashMap<>();
        items.forEach(i -> byId.put(i.id(),i));
        Map<Long,Long> quantities = new HashMap<>();
        Set<Long> warehouses = new HashSet<>();
        for (Reservation r : reservations) {
            Item item = byId.get(r.itemId());
            if (item == null || item.skuId() != r.skuId() || r.quantity() <= 0
                    || !expectedStatus.equals(r.status())) return false;
            long total = Math.addExact(quantities.getOrDefault(r.itemId(),0L), r.quantity());
            if (total > item.quantity()) return false;
            quantities.put(r.itemId(),total);
            warehouses.add(r.warehouseId());
        }
        if (!warehouses.contains(scope.primaryWarehouseId())) return false;
        if ("SINGLE".equals(scope.mode()) && warehouses.size() != 1) return false;
        if ("MULTI".equals(scope.mode()) && warehouses.size() < 2) return false;
        return items.stream().allMatch(i -> quantities.getOrDefault(i.id(),0L) == i.quantity());
    }

    /** Current locking read, not a repeatable-read snapshot of reservation rows. */
    static List<Aggregate> reservedAggregates(JdbcTemplate jdbc,long merchantId,long orderId) {
        if (!TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("库存预占汇总必须在业务事务内执行");
        List<Aggregate> rows=jdbc.query("""
                SELECT warehouse_id,sku_id,quantity FROM sales_order_item_reservation
                WHERE merchant_id=? AND order_id=? AND status='RESERVED'
                ORDER BY warehouse_id,sku_id,id FOR UPDATE
                """,(r,n)->new Aggregate(r.getLong(1),r.getLong(2),r.getLong(3)),merchantId,orderId);
        Map<StockKey,Long> totals=new java.util.TreeMap<>(java.util.Comparator
                .comparingLong(StockKey::warehouseId).thenComparingLong(StockKey::skuId));
        for(Aggregate row:rows)totals.merge(new StockKey(row.warehouseId(),row.skuId()),row.quantity(),Math::addExact);
        return totals.entrySet().stream().map(e->new Aggregate(e.getKey().warehouseId(),
                e.getKey().skuId(),e.getValue())).toList();
    }

    record Aggregate(long warehouseId,long skuId,long quantity) {}
    private record StockKey(long warehouseId,long skuId) {}

    private record OrderScope(long primaryWarehouseId,String mode) {}
    private record Item(long id,long skuId,long quantity) {}
    private record Reservation(long itemId,long skuId,long warehouseId,long quantity,String status) {}
}
