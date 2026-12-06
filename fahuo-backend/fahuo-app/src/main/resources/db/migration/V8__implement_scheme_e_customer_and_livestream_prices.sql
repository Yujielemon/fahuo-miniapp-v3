-- Scheme E: restore the four confirmed price mechanisms.
-- A: product.base_price (introduced in V6).
-- B: product_sku.base_price (introduced in V6; NULL inherits product base price).
-- C: customer-specific product/SKU prices.
-- D: time-bounded livestream activity prices. Expiry is evaluated at quote time,
--     so the effective base/customer price resumes automatically after ends_at.

CREATE TABLE customer (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    merchant_id BIGINT UNSIGNED NOT NULL,
    wx_openid VARCHAR(128) NULL,
    unionid VARCHAR(128) NULL,
    display_name VARCHAR(128) NULL,
    phone VARCHAR(32) NULL,
    status TINYINT NOT NULL DEFAULT 1 COMMENT '1正常 0停用',
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_customer_merchant_id (merchant_id, id),
    UNIQUE KEY uk_customer_merchant_openid (merchant_id, wx_openid),
    KEY idx_customer_merchant_phone (merchant_id, phone),
    KEY idx_customer_merchant_unionid (merchant_id, unionid),
    CONSTRAINT fk_customer_merchant FOREIGN KEY (merchant_id) REFERENCES sys_merchant (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='消费者客户';

CREATE TABLE customer_product_price (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    merchant_id BIGINT UNSIGNED NOT NULL,
    customer_id BIGINT UNSIGNED NOT NULL,
    product_id BIGINT UNSIGNED NOT NULL,
    sku_id BIGINT UNSIGNED NULL COMMENT 'NULL表示该客户对整款商品适用；有值表示仅适用于指定SKU',
    price DECIMAL(12,2) NOT NULL,
    effective_from DATETIME(3) NULL,
    effective_to DATETIME(3) NULL,
    status TINYINT NOT NULL DEFAULT 0 COMMENT '0草稿/停用 1启用',
    created_by BIGINT UNSIGNED NULL,
    updated_by BIGINT UNSIGNED NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_customer_product_price_merchant_id (merchant_id, id),
    KEY idx_customer_product_price_lookup
        (merchant_id, customer_id, product_id, sku_id, status, effective_from, effective_to),
    CONSTRAINT fk_customer_product_price_merchant FOREIGN KEY (merchant_id) REFERENCES sys_merchant (id),
    CONSTRAINT fk_customer_product_price_customer
        FOREIGN KEY (merchant_id, customer_id) REFERENCES customer (merchant_id, id),
    CONSTRAINT fk_customer_product_price_product
        FOREIGN KEY (merchant_id, product_id) REFERENCES product (merchant_id, id),
    CONSTRAINT fk_customer_product_price_sku
        FOREIGN KEY (merchant_id, sku_id) REFERENCES product_sku (merchant_id, id),
    CONSTRAINT ck_customer_product_price_nonnegative CHECK (price >= 0),
    CONSTRAINT ck_customer_product_price_period CHECK (
        effective_from IS NULL OR effective_to IS NULL OR effective_from < effective_to
    )
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='客户专属商品/规格价格';

CREATE TABLE livestream_price_activity (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    merchant_id BIGINT UNSIGNED NOT NULL,
    activity_code VARCHAR(64) NOT NULL,
    activity_name VARCHAR(128) NOT NULL,
    starts_at DATETIME(3) NOT NULL,
    ends_at DATETIME(3) NOT NULL,
    status TINYINT NOT NULL DEFAULT 0 COMMENT '0草稿/停用 1启用',
    created_by BIGINT UNSIGNED NULL,
    updated_by BIGINT UNSIGNED NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_livestream_activity_merchant_code (merchant_id, activity_code),
    UNIQUE KEY uk_livestream_activity_merchant_id (merchant_id, id),
    KEY idx_livestream_activity_effective
        (merchant_id, status, starts_at, ends_at),
    CONSTRAINT fk_livestream_activity_merchant FOREIGN KEY (merchant_id) REFERENCES sys_merchant (id),
    CONSTRAINT ck_livestream_activity_period CHECK (starts_at < ends_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='直播限时价格活动';

CREATE TABLE livestream_price_activity_item (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    merchant_id BIGINT UNSIGNED NOT NULL,
    activity_id BIGINT UNSIGNED NOT NULL,
    product_id BIGINT UNSIGNED NOT NULL,
    sku_id BIGINT UNSIGNED NULL COMMENT 'NULL表示整款商品活动价；有值表示指定SKU活动价',
    sku_scope_key BIGINT UNSIGNED GENERATED ALWAYS AS (IFNULL(sku_id, 0)) STORED,
    activity_price DECIMAL(12,2) NOT NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_livestream_activity_item_scope
        (merchant_id, activity_id, product_id, sku_scope_key),
    KEY idx_livestream_activity_item_product (merchant_id, product_id, sku_id),
    CONSTRAINT fk_livestream_activity_item_merchant FOREIGN KEY (merchant_id) REFERENCES sys_merchant (id),
    CONSTRAINT fk_livestream_activity_item_activity
        FOREIGN KEY (merchant_id, activity_id) REFERENCES livestream_price_activity (merchant_id, id),
    CONSTRAINT fk_livestream_activity_item_product
        FOREIGN KEY (merchant_id, product_id) REFERENCES product (merchant_id, id),
    CONSTRAINT fk_livestream_activity_item_sku
        FOREIGN KEY (merchant_id, sku_id) REFERENCES product_sku (merchant_id, id),
    CONSTRAINT ck_livestream_activity_item_nonnegative CHECK (activity_price >= 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='直播活动商品/规格价格明细';

INSERT INTO sys_permission
    (permission_code, permission_name, permission_type, resource_path, http_method, status)
VALUES
    ('PRICE_CUSTOMER_MANAGE', '管理客户专属价格', 'API', '/api/v1/admin/customer-prices', 'POST', 1),
    ('PRICE_LIVE_MANAGE', '管理直播活动价格', 'API', '/api/v1/admin/live-price-activities', 'POST', 1)
ON DUPLICATE KEY UPDATE
    permission_name=VALUES(permission_name),
    resource_path=VALUES(resource_path),
    http_method=VALUES(http_method),
    status=VALUES(status);

INSERT IGNORE INTO sys_role_permission (role_id, permission_id, created_at)
SELECT r.id, p.id, NOW(3)
FROM sys_role r
JOIN sys_permission p ON p.permission_code IN ('PRICE_CUSTOMER_MANAGE', 'PRICE_LIVE_MANAGE')
WHERE r.role_code IN ('SUPER_ADMIN', 'PRODUCT_MANAGER')
  AND p.status = 1;
