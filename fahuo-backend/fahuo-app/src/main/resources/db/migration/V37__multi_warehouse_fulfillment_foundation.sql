-- Additive foundation only. The legacy shipping_task and logistics_waybill
-- constraints remain unchanged until every read/write path is migrated.
-- No backfill and no business activation in this migration.

ALTER TABLE sales_order_item_reservation
    ADD UNIQUE KEY uk_reservation_fulfillment_scope(merchant_id,order_id,warehouse_id,order_item_id);

CREATE TABLE order_fulfillment (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    merchant_id BIGINT UNSIGNED NOT NULL,
    order_id BIGINT UNSIGNED NOT NULL,
    warehouse_id BIGINT UNSIGNED NOT NULL,
    status VARCHAR(24) NOT NULL DEFAULT 'WAITING',
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY(id),
    UNIQUE KEY uk_order_fulfillment_warehouse(merchant_id,order_id,warehouse_id),
    UNIQUE KEY uk_order_fulfillment_scope(merchant_id,id,order_id,warehouse_id),
    KEY idx_order_fulfillment_warehouse_status(merchant_id,warehouse_id,status,id),
    CONSTRAINT fk_order_fulfillment_order FOREIGN KEY(merchant_id,order_id)
        REFERENCES sales_order(merchant_id,id),
    CONSTRAINT fk_order_fulfillment_warehouse FOREIGN KEY(merchant_id,warehouse_id)
        REFERENCES warehouse(merchant_id,id),
    CONSTRAINT ck_order_fulfillment_status CHECK(status IN
        ('WAITING','PICKING','PACKED','PARTIALLY_SHIPPED','SHIPPED','PARTIALLY_SIGNED','SIGNED','CANCELLED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='按订单和仓库划分的履约任务';

-- Allocation quantity and SKU are sourced from the corresponding reservation.
-- A reservation can belong to exactly one fulfillment task.
CREATE TABLE order_fulfillment_item (
    merchant_id BIGINT UNSIGNED NOT NULL,
    fulfillment_id BIGINT UNSIGNED NOT NULL,
    order_id BIGINT UNSIGNED NOT NULL,
    warehouse_id BIGINT UNSIGNED NOT NULL,
    order_item_id BIGINT UNSIGNED NOT NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY(merchant_id,fulfillment_id,order_item_id),
    UNIQUE KEY uk_fulfillment_item_reservation(merchant_id,order_id,warehouse_id,order_item_id),
    CONSTRAINT fk_fulfillment_item_task FOREIGN KEY(merchant_id,fulfillment_id,order_id,warehouse_id)
        REFERENCES order_fulfillment(merchant_id,id,order_id,warehouse_id),
    CONSTRAINT fk_fulfillment_item_reservation FOREIGN KEY(merchant_id,order_id,warehouse_id,order_item_id)
        REFERENCES sales_order_item_reservation(merchant_id,order_id,warehouse_id,order_item_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='履约任务关联订单库存预占明细';

CREATE TABLE logistics_package (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    merchant_id BIGINT UNSIGNED NOT NULL,
    fulfillment_id BIGINT UNSIGNED NOT NULL,
    order_id BIGINT UNSIGNED NOT NULL,
    warehouse_id BIGINT UNSIGNED NOT NULL,
    package_no VARCHAR(48) NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'DRAFT',
    selection_mode VARCHAR(12) NOT NULL DEFAULT 'AUTO',
    carrier_code VARCHAR(24) NULL,
    account_id BIGINT UNSIGNED NULL,
    weight_kg DECIMAL(10,3) NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY(id),
    UNIQUE KEY uk_logistics_package_no(merchant_id,package_no),
    UNIQUE KEY uk_logistics_package_scope(merchant_id,fulfillment_id,id),
    KEY idx_logistics_package_task(merchant_id,fulfillment_id,status,id),
    CONSTRAINT fk_logistics_package_task FOREIGN KEY(merchant_id,fulfillment_id,order_id,warehouse_id)
        REFERENCES order_fulfillment(merchant_id,id,order_id,warehouse_id),
    CONSTRAINT fk_logistics_package_carrier FOREIGN KEY(carrier_code)
        REFERENCES logistics_carrier(carrier_code),
    CONSTRAINT fk_logistics_package_account FOREIGN KEY(merchant_id,account_id,warehouse_id,carrier_code)
        REFERENCES logistics_carrier_account(merchant_id,id,warehouse_id,carrier_code),
    CONSTRAINT ck_logistics_package_status CHECK(status IN ('DRAFT','PACKED','SHIPPED','SIGNED','CANCELLED')),
    CONSTRAINT ck_logistics_package_selection CHECK(selection_mode IN ('AUTO','MANUAL')
        AND (selection_mode<>'MANUAL' OR carrier_code IS NOT NULL)
        AND (account_id IS NULL OR carrier_code IS NOT NULL)),
    CONSTRAINT ck_logistics_package_weight CHECK(weight_kg IS NULL OR weight_kg>0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='仓库履约任务下的独立物流包裹';

-- Composite foreign keys prevent cross-task and cross-merchant package contents.
-- Sum of non-cancelled package quantities must not exceed the allocation;
-- enforce that invariant under task/item locks in the future write service.
CREATE TABLE logistics_package_item (
    merchant_id BIGINT UNSIGNED NOT NULL,
    fulfillment_id BIGINT UNSIGNED NOT NULL,
    package_id BIGINT UNSIGNED NOT NULL,
    order_item_id BIGINT UNSIGNED NOT NULL,
    quantity BIGINT UNSIGNED NOT NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY(merchant_id,package_id,order_item_id),
    KEY idx_logistics_package_item_fulfillment(merchant_id,fulfillment_id,order_item_id),
    CONSTRAINT fk_logistics_package_item_package FOREIGN KEY(merchant_id,fulfillment_id,package_id)
        REFERENCES logistics_package(merchant_id,fulfillment_id,id),
    CONSTRAINT fk_logistics_package_item_task_item FOREIGN KEY(merchant_id,fulfillment_id,order_item_id)
        REFERENCES order_fulfillment_item(merchant_id,fulfillment_id,order_item_id),
    CONSTRAINT ck_logistics_package_item_quantity CHECK(quantity>0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='包裹中实际包含的订单商品数量';
