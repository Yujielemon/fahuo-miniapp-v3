-- One persistent cart per consumer within the merchant boundary.
CREATE TABLE consumer_cart (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    merchant_id BIGINT UNSIGNED NOT NULL,
    customer_id BIGINT UNSIGNED NOT NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_consumer_cart_customer (merchant_id, customer_id),
    UNIQUE KEY uk_consumer_cart_merchant_id (merchant_id, id),
    CONSTRAINT fk_consumer_cart_merchant
        FOREIGN KEY (merchant_id) REFERENCES sys_merchant (id),
    CONSTRAINT fk_consumer_cart_customer
        FOREIGN KEY (merchant_id, customer_id) REFERENCES customer (merchant_id, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='消费者购物车';

CREATE TABLE consumer_cart_item (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    merchant_id BIGINT UNSIGNED NOT NULL,
    cart_id BIGINT UNSIGNED NOT NULL,
    sku_id BIGINT UNSIGNED NOT NULL,
    livestream_activity_id BIGINT UNSIGNED NULL,
    activity_scope_key BIGINT UNSIGNED
        GENERATED ALWAYS AS (IFNULL(livestream_activity_id, 0)) STORED,
    quantity INT NOT NULL DEFAULT 1,
    is_selected TINYINT NOT NULL DEFAULT 1,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_consumer_cart_item_scope
        (merchant_id, cart_id, sku_id, activity_scope_key),
    KEY idx_consumer_cart_item_selected (merchant_id, cart_id, is_selected, id),
    KEY idx_consumer_cart_item_sku (merchant_id, sku_id),
    CONSTRAINT fk_consumer_cart_item_cart
        FOREIGN KEY (merchant_id, cart_id) REFERENCES consumer_cart (merchant_id, id),
    CONSTRAINT fk_consumer_cart_item_sku
        FOREIGN KEY (merchant_id, sku_id) REFERENCES product_sku (merchant_id, id),
    CONSTRAINT fk_consumer_cart_item_activity
        FOREIGN KEY (merchant_id, livestream_activity_id)
        REFERENCES livestream_price_activity (merchant_id, id),
    CONSTRAINT ck_consumer_cart_item_quantity CHECK (quantity BETWEEN 1 AND 999),
    CONSTRAINT ck_consumer_cart_item_selected CHECK (is_selected IN (0, 1))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='消费者购物车商品明细';
