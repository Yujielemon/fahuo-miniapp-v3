-- V54: share orders reserve real stock from submission, sharing the same
-- sellable pool (inventory.on_hand_qty - reserved_qty) as normal orders.
--
-- Before this migration a share order only checked availability at submit /
-- payment / review and deducted on_hand at review conversion, so several
-- consumers could pay for the last unit and only discover the shortage at
-- review. Now submission reserves into inventory.reserved_qty (the same
-- counter normal checkout uses, so warehouse deactivation, stock adjustment
-- and availability displays are protected without extra code) and records
-- the detail here, mirroring sales_order_item_reservation:
--   RESERVED   held by a live share order (pending payment / review /
--              price confirmation)
--   RELEASED   returned to the sellable pool (cancel / reject / expiry)
--   DEDUCTED   consumed by a prepaid conversion (on_hand and reserved both
--              decremented exactly once)
--   CONVERTED  transferred to the sales order's own reservation row by a
--              legacy unpaid conversion (reserved total unchanged)
-- inventory_txn carries the movements (RESERVE/RELEASE reference
-- SHARE_ORDER, DEDUCT reference SALES_ORDER) under its existing unique key.
--
-- No backfill: reserving for in-flight historical orders inside a migration
-- could fail or oversell, so live legacy rows reserve lazily at their next
-- payment / review / price-confirmation step, and terminal or converted
-- historical rows simply have no detail row (release is then a no-op).

CREATE TABLE share_order_reservation (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    merchant_id BIGINT UNSIGNED NOT NULL,
    share_order_id BIGINT UNSIGNED NOT NULL,
    warehouse_id BIGINT UNSIGNED NOT NULL,
    sku_id BIGINT UNSIGNED NOT NULL,
    quantity BIGINT UNSIGNED NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'RESERVED'
        COMMENT 'RESERVED/RELEASED/DEDUCTED/CONVERTED',
    sales_order_id BIGINT UNSIGNED NULL
        COMMENT '转正式订单后关联的销售订单',
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3)
        ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_share_reservation_scope
        (merchant_id, share_order_id, warehouse_id, sku_id),
    UNIQUE KEY uk_share_reservation_merchant_id (merchant_id, id),
    KEY idx_share_reservation_order_status (merchant_id, share_order_id, status),
    KEY idx_share_reservation_stock (merchant_id, warehouse_id, sku_id, status),
    CONSTRAINT fk_share_reservation_merchant
        FOREIGN KEY (merchant_id) REFERENCES sys_merchant (id),
    CONSTRAINT fk_share_reservation_order
        FOREIGN KEY (merchant_id, share_order_id) REFERENCES share_order (merchant_id, id),
    CONSTRAINT fk_share_reservation_warehouse
        FOREIGN KEY (merchant_id, warehouse_id) REFERENCES warehouse (merchant_id, id),
    CONSTRAINT fk_share_reservation_sku
        FOREIGN KEY (merchant_id, sku_id) REFERENCES product_sku (merchant_id, id),
    CONSTRAINT fk_share_reservation_sales_order
        FOREIGN KEY (merchant_id, sales_order_id) REFERENCES sales_order (merchant_id, id),
    CONSTRAINT ck_share_reservation_quantity CHECK (quantity > 0),
    CONSTRAINT ck_share_reservation_status
        CHECK (status IN ('RESERVED', 'RELEASED', 'DEDUCTED', 'CONVERTED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci
  COMMENT='分享单库存预占明细';
