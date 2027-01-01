package com.jiejie.fahuo.app.service;

import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Single write path for inventory_txn audit rows (V55).
 *
 * Callers must already have applied the inventory quantity change in the
 * same transaction (and hold the stock row lock), so the current
 * inventory row is the "after" balance and before = after - delta.
 *
 * V6-20 ledger semantics, per row:
 * - A single (non-accumulated) movement satisfies
 *   after - before = delta for both on-hand and reserved.
 * - An accumulated row (same reference/warehouse/SKU/type moved again)
 *   sums the deltas, keeps the first movement's before and the latest
 *   movement's after/operator. With intervening opposite movements,
 *   after - before intentionally differs from the summed delta, so a
 *   merged row must never be verified by after - before; stock is
 *   verified from a baseline balance plus the summed deltas (patrol).
 * - Historical rows (pre-V48) keep NULL balances. When an accumulating
 *   insert lands on such a row, before stays NULL: the historical
 *   movement's before balance is unknowable, and filling it with the
 *   latest movement's before would fabricate a span that matches
 *   neither movement. After/operator still move to the latest movement.
 */
final class InventoryTxnAudit {
    private InventoryTxnAudit() {
    }

    static void record(JdbcTemplate jdbc, long merchantId, long warehouseId, long skuId,
                       String txnType, long onHandDelta, long reservedDelta,
                       String referenceType, long referenceId, String remark,
                       String operatorType, Long operatorId, boolean accumulate) {
        long[] after = jdbc.query("""
                SELECT on_hand_qty, reserved_qty FROM inventory
                WHERE merchant_id=? AND warehouse_id=? AND sku_id=?
                """, r -> r.next() ? new long[]{r.getLong(1), r.getLong(2)} : null,
                merchantId, warehouseId, skuId);
        if (after == null) throw new IllegalStateException("库存流水写入时库存记录不存在");
        long onHandBefore = after[0] - onHandDelta;
        long reservedBefore = after[1] - reservedDelta;
        String sql = """
                INSERT INTO inventory_txn (merchant_id, warehouse_id, sku_id, txn_type,
                     on_hand_delta, reserved_delta, reference_type, reference_id, remark,
                     operator_type, operator_id,
                     on_hand_before, on_hand_after, reserved_before, reserved_after)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) AS new_txn
                """ + (accumulate ? """
                ON DUPLICATE KEY UPDATE
                    inventory_txn.on_hand_delta=inventory_txn.on_hand_delta+new_txn.on_hand_delta,
                    inventory_txn.reserved_delta=inventory_txn.reserved_delta+new_txn.reserved_delta,
                    inventory_txn.operator_type=new_txn.operator_type,
                    inventory_txn.operator_id=new_txn.operator_id,
                    inventory_txn.on_hand_after=new_txn.on_hand_after,
                    inventory_txn.reserved_after=new_txn.reserved_after
                """ : "");
        jdbc.update(sql, merchantId, warehouseId, skuId, txnType, onHandDelta, reservedDelta,
                referenceType, referenceId, remark, operatorType, operatorId,
                onHandBefore, after[0], reservedBefore, after[1]);
    }
}
