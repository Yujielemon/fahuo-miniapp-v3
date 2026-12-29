package com.jiejie.fahuo.app.service;

import com.jiejie.fahuo.common.exception.BusinessException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.List;

/**
 * V54 share-order stock reservation, reusing the normal-order mechanism:
 * the held quantity lives in {@code inventory.reserved_qty} (so share and
 * normal orders draw on one sellable pool and every existing guard -
 * checkout availability, warehouse deactivation, stock adjustment - sees
 * it), the detail lives in {@code share_order_reservation}, and movements
 * are written to {@code inventory_txn} through {@link InventoryTxnAudit}
 * with reference SHARE_ORDER.
 *
 * Every method must run inside the caller's business transaction, which
 * already holds the share_order row lock (submit holds the customer lock
 * and inserts the share order first). Lock order matches checkout:
 * merchant FOR SHARE -> warehouse FOR SHARE -> inventory row. Reservation
 * itself is a single conditional UPDATE, so concurrent submissions for
 * the last unit serialize on the inventory row and exactly one wins;
 * there is no check-then-write window.
 *
 * Idempotency: ensureReserved returns an existing matching RESERVED row,
 * release only touches RESERVED rows, and the inventory_txn unique key
 * (merchant, reference, warehouse, SKU, type) fences duplicate movements.
 * A share order reserves once in its life: terminal release and review
 * conversion are final, and the reviewed SKU cannot change (PR #80), so
 * no reserve-release-reserve cycle exists.
 */
final class ShareStockReservation {
    private static final Logger log = LoggerFactory.getLogger(ShareStockReservation.class);

    private ShareStockReservation() {}

    record Reservation(long id, long warehouseId, long skuId, long quantity, String status) {}

    /**
     * Returns the share order's live reservation, creating it when missing
     * (submission, or a historical order created before V54 reaching its
     * next payment/review step). Throws ORDER_STOCK_NOT_ENOUGH when no
     * single active warehouse can fulfil the quantity; the caller's
     * transaction rolls back, leaving no partial reservation.
     */
    static Reservation ensureReserved(JdbcTemplate jdbc, long merchantId, long shareOrderId,
                                      long productId, long skuId, long quantity,
                                      String actorType, Long actorId) {
        requireTransaction();
        List<Reservation> existing = lockRows(jdbc, merchantId, shareOrderId);
        for (Reservation row : existing) {
            if ("RESERVED".equals(row.status())) {
                if (row.skuId() != skuId || row.quantity() != quantity)
                    throw BusinessException.conflict("SHARE_ORDER_STOCK_CONFLICT",
                            "分享单已预占其他规格库存，请联系商家处理");
                return row;
            }
        }
        if (!existing.isEmpty())
            throw BusinessException.conflict("SHARE_ORDER_STOCK_CONFLICT",
                    "分享单库存预占已结束，不能重复预占");

        // The SKU must still belong to the share product and be enabled;
        // availability itself is decided by the conditional update below,
        // never by this read.
        Integer skuOk = jdbc.queryForObject("""
                SELECT COUNT(*) FROM product_sku s
                JOIN product p ON p.merchant_id=s.merchant_id AND p.id=s.product_id
                WHERE s.merchant_id=? AND s.id=? AND s.product_id=?
                  AND s.deleted=0 AND s.status=1 AND p.deleted=0
                """, Integer.class, merchantId, skuId, productId);
        if (skuOk == null || skuOk != 1)
            throw BusinessException.conflict("SHARE_ORDER_SKU_UNAVAILABLE",
                    "规格已失效，请重新选择");

        WarehouseStockLocks.merchantShared(jdbc, merchantId);
        WarehouseStockLocks.checkoutWarehouses(jdbc, merchantId, List.of(skuId));
        // Single warehouse that can fulfil the whole quantity, default
        // warehouse first - the same allocation rule as review conversion.
        List<Long> warehouseIds = jdbc.queryForList("""
                SELECT i.warehouse_id
                FROM inventory i
                JOIN warehouse w ON w.merchant_id=i.merchant_id
                  AND w.id=i.warehouse_id AND w.status=1
                WHERE i.merchant_id=? AND i.sku_id=?
                ORDER BY w.is_default DESC, w.sort_order ASC, w.id ASC
                """, Long.class, merchantId, skuId);
        for (long warehouseId : warehouseIds) {
            int changed = jdbc.update("""
                    UPDATE inventory
                    SET reserved_qty=reserved_qty+?, updated_at=NOW(3)
                    WHERE merchant_id=? AND warehouse_id=? AND sku_id=?
                      AND on_hand_qty-reserved_qty>=?
                    """, quantity, merchantId, warehouseId, skuId, quantity);
            if (changed != 1) continue;
            jdbc.update("""
                    INSERT INTO share_order_reservation
                        (merchant_id, share_order_id, warehouse_id, sku_id, quantity, status)
                    VALUES (?, ?, ?, ?, ?, 'RESERVED')
                    """, merchantId, shareOrderId, warehouseId, skuId, quantity);
            Long id = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
            InventoryTxnAudit.record(jdbc, merchantId, warehouseId, skuId,
                    "RESERVE", 0, quantity, "SHARE_ORDER", shareOrderId,
                    "分享单库存预占", actorType, actorId, false);
            ShareOrderHooks.log(jdbc, merchantId, shareOrderId, null, null,
                    actorType, actorId, "STOCK_RESERVED",
                    "预占库存 仓库ID=" + warehouseId + " SKU=" + skuId + " 数量" + quantity);
            log.info("share order {} reserved {} of sku {} in warehouse {}",
                    shareOrderId, quantity, skuId, warehouseId);
            return new Reservation(id, warehouseId, skuId, quantity, "RESERVED");
        }
        throw BusinessException.conflict("ORDER_STOCK_NOT_ENOUGH", "该规格暂时缺货");
    }

    /**
     * Releases the live reservation back to the sellable pool. Safe to
     * call repeatedly and on historical orders with no detail row: only
     * RESERVED rows move, each under a reserved_qty guard, so a duplicate
     * cancel/expiry/reject can never release twice or drive stock
     * negative. Returns how many detail rows were released.
     */
    static int release(JdbcTemplate jdbc, long merchantId, long shareOrderId,
                       String reason, String actorType, Long actorId) {
        requireTransaction();
        List<Reservation> rows = lockRows(jdbc, merchantId, shareOrderId).stream()
                .filter(r -> "RESERVED".equals(r.status())).toList();
        if (rows.isEmpty()) return 0;
        WarehouseStockLocks.merchantShared(jdbc, merchantId);
        WarehouseStockLocks.warehousesShared(jdbc, merchantId,
                rows.stream().map(Reservation::warehouseId).toList());
        WarehouseStockLocks.stockRows(jdbc, merchantId, rows.stream()
                .map(r -> new WarehouseStockLocks.StockKey(r.warehouseId(), r.skuId()))
                .toList());
        for (Reservation row : rows) {
            int changed = jdbc.update("""
                    UPDATE inventory
                    SET reserved_qty=reserved_qty-?, updated_at=NOW(3)
                    WHERE merchant_id=? AND warehouse_id=? AND sku_id=?
                      AND reserved_qty>=?
                    """, row.quantity(), merchantId, row.warehouseId(), row.skuId(),
                    row.quantity());
            if (changed != 1)
                throw new IllegalStateException(
                        "分享单释放库存失败，分享单ID=" + shareOrderId + "，SKU=" + row.skuId());
            InventoryTxnAudit.record(jdbc, merchantId, row.warehouseId(), row.skuId(),
                    "RELEASE", 0, -row.quantity(), "SHARE_ORDER", shareOrderId,
                    reason, actorType, actorId, false);
            int marked = jdbc.update("""
                    UPDATE share_order_reservation
                    SET status='RELEASED', updated_at=NOW(3)
                    WHERE merchant_id=? AND id=? AND status='RESERVED'
                    """, merchantId, row.id());
            if (marked != 1)
                throw new IllegalStateException(
                        "分享单预占明细状态异常，分享单ID=" + shareOrderId);
            ShareOrderHooks.log(jdbc, merchantId, shareOrderId, null, null,
                    actorType, actorId, "STOCK_RELEASED",
                    reason + " 释放预占 仓库ID=" + row.warehouseId()
                            + " SKU=" + row.skuId() + " 数量" + row.quantity());
            log.info("share order {} released {} of sku {} in warehouse {} ({})",
                    shareOrderId, row.quantity(), row.skuId(), row.warehouseId(), reason);
        }
        return rows.size();
    }

    /** Live reservation row for conversion, or null for historical orders. */
    static Reservation liveReservation(JdbcTemplate jdbc, long merchantId, long shareOrderId) {
        requireTransaction();
        return lockRows(jdbc, merchantId, shareOrderId).stream()
                .filter(r -> "RESERVED".equals(r.status()))
                .findFirst().orElse(null);
    }

    /** Marks the detail consumed/transferred by review conversion. */
    static void markConverted(JdbcTemplate jdbc, long merchantId, Reservation row,
                              long salesOrderId, boolean deducted) {
        int marked = jdbc.update("""
                UPDATE share_order_reservation
                SET status=?, sales_order_id=?, updated_at=NOW(3)
                WHERE merchant_id=? AND id=? AND status='RESERVED'
                """, deducted ? "DEDUCTED" : "CONVERTED", salesOrderId, merchantId, row.id());
        if (marked != 1)
            throw new IllegalStateException(
                    "分享单预占明细状态异常，预占ID=" + row.id());
    }

    private static List<Reservation> lockRows(JdbcTemplate jdbc, long merchantId,
                                              long shareOrderId) {
        return jdbc.query("""
                SELECT id, warehouse_id, sku_id, quantity, status
                FROM share_order_reservation
                WHERE merchant_id=? AND share_order_id=?
                ORDER BY warehouse_id, sku_id, id FOR UPDATE
                """, (r, n) -> new Reservation(r.getLong(1), r.getLong(2), r.getLong(3),
                r.getLong(4), r.getString(5)), merchantId, shareOrderId);
    }

    private static void requireTransaction() {
        if (!TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("分享单库存预占必须在业务事务内执行");
    }
}
