-- Consumer address book. Historical orders store an immutable address_snapshot.
CREATE TABLE customer_address (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    merchant_id BIGINT UNSIGNED NOT NULL,
    customer_id BIGINT UNSIGNED NOT NULL,
    recipient_name VARCHAR(64) NOT NULL,
    phone VARCHAR(24) NOT NULL,
    province VARCHAR(64) NOT NULL,
    city VARCHAR(64) NOT NULL,
    district VARCHAR(64) NOT NULL,
    detail_address VARCHAR(255) NOT NULL,
    postal_code VARCHAR(16) NULL,
    is_default TINYINT NOT NULL DEFAULT 0,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_customer_address_merchant_id (merchant_id, id),
    KEY idx_customer_address_owner (merchant_id, customer_id, is_default, id),
    CONSTRAINT fk_customer_address_merchant
        FOREIGN KEY (merchant_id) REFERENCES sys_merchant (id),
    CONSTRAINT fk_customer_address_customer
        FOREIGN KEY (merchant_id, customer_id) REFERENCES customer (merchant_id, id),
    CONSTRAINT ck_customer_address_default CHECK (is_default IN (0, 1))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='消费者收货地址';

-- Multi-warehouse stock foundation. The first order implementation reserves an
-- entire order from one warehouse; automatic multi-warehouse split is not enabled.
CREATE TABLE warehouse (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    merchant_id BIGINT UNSIGNED NOT NULL,
    warehouse_code VARCHAR(48) NOT NULL,
    warehouse_name VARCHAR(128) NOT NULL,
    address VARCHAR(255) NULL,
    status TINYINT NOT NULL DEFAULT 1,
    is_default TINYINT NOT NULL DEFAULT 0,
    sort_order INT NOT NULL DEFAULT 0,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_warehouse_merchant_code (merchant_id, warehouse_code),
    UNIQUE KEY uk_warehouse_merchant_id (merchant_id, id),
    KEY idx_warehouse_active (merchant_id, status, is_default, sort_order, id),
    CONSTRAINT fk_warehouse_merchant
        FOREIGN KEY (merchant_id) REFERENCES sys_merchant (id),
    CONSTRAINT ck_warehouse_status CHECK (status IN (0, 1)),
    CONSTRAINT ck_warehouse_default CHECK (is_default IN (0, 1))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='商家仓库';

CREATE TABLE inventory (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    merchant_id BIGINT UNSIGNED NOT NULL,
    warehouse_id BIGINT UNSIGNED NOT NULL,
    sku_id BIGINT UNSIGNED NOT NULL,
    on_hand_qty BIGINT UNSIGNED NOT NULL DEFAULT 0,
    reserved_qty BIGINT UNSIGNED NOT NULL DEFAULT 0,
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_inventory_warehouse_sku (merchant_id, warehouse_id, sku_id),
    UNIQUE KEY uk_inventory_merchant_id (merchant_id, id),
    KEY idx_inventory_sku (merchant_id, sku_id, warehouse_id),
    CONSTRAINT fk_inventory_warehouse
        FOREIGN KEY (merchant_id, warehouse_id) REFERENCES warehouse (merchant_id, id),
    CONSTRAINT fk_inventory_sku
        FOREIGN KEY (merchant_id, sku_id) REFERENCES product_sku (merchant_id, id),
    CONSTRAINT ck_inventory_reserved_not_over_on_hand CHECK (reserved_qty <= on_hand_qty)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='仓库SKU库存汇总';

-- A shipping fee must be explicitly configured, including an explicit 0.00 for free shipping.
-- No row / disabled row / NULL fee means checkout is blocked; it never silently means free.
CREATE TABLE merchant_shipping_config (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    merchant_id BIGINT UNSIGNED NOT NULL,
    flat_shipping_fee DECIMAL(12,2) NULL,
    status TINYINT NOT NULL DEFAULT 0 COMMENT '0未启用 1启用',
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_merchant_shipping_config (merchant_id),
    CONSTRAINT fk_merchant_shipping_config_merchant
        FOREIGN KEY (merchant_id) REFERENCES sys_merchant (id),
    CONSTRAINT ck_merchant_shipping_fee_nonnegative
        CHECK (flat_shipping_fee IS NULL OR flat_shipping_fee >= 0),
    CONSTRAINT ck_merchant_shipping_config_status CHECK (status IN (0, 1))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='商家结算运费配置';

CREATE TABLE sales_order (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    merchant_id BIGINT UNSIGNED NOT NULL,
    order_no VARCHAR(32) NOT NULL,
    customer_id BIGINT UNSIGNED NOT NULL,
    address_id BIGINT UNSIGNED NOT NULL COMMENT '仅作来源追踪，历史地址以address_snapshot为准',
    warehouse_id BIGINT UNSIGNED NOT NULL,
    idempotency_key VARCHAR(64) NOT NULL,
    order_status VARCHAR(32) NOT NULL DEFAULT 'PENDING_PAYMENT',
    payment_status VARCHAR(24) NOT NULL DEFAULT 'UNPAID',
    fulfillment_status VARCHAR(24) NOT NULL DEFAULT 'UNFULFILLED',
    currency CHAR(3) NOT NULL DEFAULT 'CNY',
    item_amount DECIMAL(12,2) NOT NULL,
    discount_amount DECIMAL(12,2) NOT NULL DEFAULT 0.00,
    shipping_fee DECIMAL(12,2) NOT NULL,
    payable_amount DECIMAL(12,2) NOT NULL,
    paid_amount DECIMAL(12,2) NOT NULL DEFAULT 0.00,
    recipient_name_snapshot VARCHAR(64) NOT NULL,
    recipient_phone_snapshot VARCHAR(24) NOT NULL,
    address_snapshot JSON NOT NULL,
    remark VARCHAR(500) NULL,
    created_at DATETIME(3) NOT NULL,
    payment_deadline_at DATETIME(3) NOT NULL,
    paid_at DATETIME(3) NULL,
    closed_at DATETIME(3) NULL,
    completed_at DATETIME(3) NULL,
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_sales_order_merchant_no (merchant_id, order_no),
    UNIQUE KEY uk_sales_order_merchant_id (merchant_id, id),
    UNIQUE KEY uk_sales_order_idempotency (merchant_id, customer_id, idempotency_key),
    KEY idx_sales_order_customer_created (merchant_id, customer_id, created_at, id),
    KEY idx_sales_order_expiry (order_status, payment_deadline_at, id),
    CONSTRAINT fk_sales_order_merchant
        FOREIGN KEY (merchant_id) REFERENCES sys_merchant (id),
    CONSTRAINT fk_sales_order_customer
        FOREIGN KEY (merchant_id, customer_id) REFERENCES customer (merchant_id, id),
    CONSTRAINT fk_sales_order_warehouse
        FOREIGN KEY (merchant_id, warehouse_id) REFERENCES warehouse (merchant_id, id),
    CONSTRAINT ck_sales_order_amounts CHECK (
        item_amount >= 0 AND discount_amount >= 0 AND shipping_fee >= 0
        AND payable_amount >= 0 AND paid_amount >= 0
    ),
    CONSTRAINT ck_sales_order_payment_deadline CHECK (payment_deadline_at > created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='消费者销售订单';

CREATE TABLE sales_order_item (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    merchant_id BIGINT UNSIGNED NOT NULL,
    order_id BIGINT UNSIGNED NOT NULL,
    product_id BIGINT UNSIGNED NOT NULL,
    sku_id BIGINT UNSIGNED NOT NULL,
    product_name_snapshot VARCHAR(128) NOT NULL,
    style_code_snapshot VARCHAR(64) NOT NULL,
    sku_code_snapshot VARCHAR(64) NOT NULL,
    specification_snapshot JSON NOT NULL,
    unit_price DECIMAL(12,2) NOT NULL,
    quantity INT NOT NULL,
    line_amount DECIMAL(12,2) NOT NULL,
    price_source_snapshot VARCHAR(64) NOT NULL,
    price_quote_snapshot JSON NOT NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_sales_order_item_merchant_id (merchant_id, id),
    KEY idx_sales_order_item_order (merchant_id, order_id, id),
    KEY idx_sales_order_item_sku (merchant_id, sku_id),
    CONSTRAINT fk_sales_order_item_order
        FOREIGN KEY (merchant_id, order_id) REFERENCES sales_order (merchant_id, id),
    CONSTRAINT fk_sales_order_item_product
        FOREIGN KEY (merchant_id, product_id) REFERENCES product (merchant_id, id),
    CONSTRAINT fk_sales_order_item_sku
        FOREIGN KEY (merchant_id, sku_id) REFERENCES product_sku (merchant_id, id),
    CONSTRAINT ck_sales_order_item_amount CHECK (unit_price >= 0 AND quantity BETWEEN 1 AND 999 AND line_amount >= 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='订单商品历史快照';

CREATE TABLE sales_order_item_reservation (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    merchant_id BIGINT UNSIGNED NOT NULL,
    order_id BIGINT UNSIGNED NOT NULL,
    order_item_id BIGINT UNSIGNED NOT NULL,
    warehouse_id BIGINT UNSIGNED NOT NULL,
    sku_id BIGINT UNSIGNED NOT NULL,
    quantity BIGINT UNSIGNED NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'RESERVED' COMMENT 'RESERVED/RELEASED/DEDUCTED',
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_order_item_reservation_scope (merchant_id, order_item_id, warehouse_id),
    KEY idx_order_reservation_order_status (merchant_id, order_id, status),
    CONSTRAINT fk_order_reservation_order
        FOREIGN KEY (merchant_id, order_id) REFERENCES sales_order (merchant_id, id),
    CONSTRAINT fk_order_reservation_item
        FOREIGN KEY (merchant_id, order_item_id) REFERENCES sales_order_item (merchant_id, id),
    CONSTRAINT fk_order_reservation_warehouse
        FOREIGN KEY (merchant_id, warehouse_id) REFERENCES warehouse (merchant_id, id),
    CONSTRAINT fk_order_reservation_sku
        FOREIGN KEY (merchant_id, sku_id) REFERENCES product_sku (merchant_id, id),
    CONSTRAINT ck_order_reservation_quantity CHECK (quantity > 0),
    CONSTRAINT ck_order_reservation_status CHECK (status IN ('RESERVED', 'RELEASED', 'DEDUCTED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='订单库存预占明细';

CREATE TABLE inventory_txn (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    merchant_id BIGINT UNSIGNED NOT NULL,
    warehouse_id BIGINT UNSIGNED NOT NULL,
    sku_id BIGINT UNSIGNED NOT NULL,
    txn_type VARCHAR(24) NOT NULL COMMENT 'RESERVE/RELEASE/DEDUCT/ADJUST/INBOUND',
    on_hand_delta BIGINT NOT NULL DEFAULT 0,
    reserved_delta BIGINT NOT NULL DEFAULT 0,
    reference_type VARCHAR(32) NOT NULL,
    reference_id BIGINT UNSIGNED NOT NULL,
    remark VARCHAR(255) NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_inventory_txn_reference (
        merchant_id, reference_type, reference_id, warehouse_id, sku_id, txn_type
    ),
    KEY idx_inventory_txn_sku_time (merchant_id, warehouse_id, sku_id, created_at),
    CONSTRAINT fk_inventory_txn_warehouse
        FOREIGN KEY (merchant_id, warehouse_id) REFERENCES warehouse (merchant_id, id),
    CONSTRAINT fk_inventory_txn_sku
        FOREIGN KEY (merchant_id, sku_id) REFERENCES product_sku (merchant_id, id),
    CONSTRAINT ck_inventory_txn_delta CHECK (on_hand_delta <> 0 OR reserved_delta <> 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='库存变更流水';
