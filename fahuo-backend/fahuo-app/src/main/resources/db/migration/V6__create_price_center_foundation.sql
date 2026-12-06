-- Stage 1: price-center foundation.
-- Rule-specific semantics and precedence remain governed by the approved Scheme E decision record.
-- Keep base prices nullable during migration so existing products/SKUs remain valid and unchanged.

ALTER TABLE product
    ADD COLUMN base_price DECIMAL(12,2) NULL AFTER cover_image_url,
    ADD COLUMN price_updated_at DATETIME(3) NULL AFTER base_price;

ALTER TABLE product_sku
    ADD COLUMN base_price DECIMAL(12,2) NULL AFTER image_url,
    ADD COLUMN price_updated_at DATETIME(3) NULL AFTER base_price;

CREATE TABLE price_rule (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    merchant_id BIGINT UNSIGNED NOT NULL,
    rule_code VARCHAR(64) NOT NULL,
    rule_name VARCHAR(128) NOT NULL,
    rule_type VARCHAR(32) NOT NULL COMMENT 'Scheme E rule type; validated by application layer',
    scope_type VARCHAR(32) NOT NULL COMMENT 'GLOBAL/PRODUCT/SKU/CUSTOMER/CONDITION; extensible',
    scope_json JSON NOT NULL,
    condition_json JSON NOT NULL,
    action_json JSON NOT NULL,
    priority INT NOT NULL DEFAULT 0,
    stacking_policy VARCHAR(24) NOT NULL DEFAULT 'EXCLUSIVE' COMMENT 'EXCLUSIVE/STACKABLE; final policy per rule contract',
    effective_from DATETIME(3) NULL,
    effective_to DATETIME(3) NULL,
    version INT NOT NULL DEFAULT 1,
    status TINYINT NOT NULL DEFAULT 0 COMMENT '0 draft/disabled, 1 enabled',
    created_by BIGINT UNSIGNED NULL,
    updated_by BIGINT UNSIGNED NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_price_rule_merchant_code (merchant_id, rule_code),
    KEY idx_price_rule_lookup (merchant_id, status, rule_type, effective_from, effective_to, priority),
    CONSTRAINT fk_price_rule_merchant FOREIGN KEY (merchant_id) REFERENCES sys_merchant (id),
    CONSTRAINT ck_price_rule_effective_period CHECK (
        effective_from IS NULL OR effective_to IS NULL OR effective_from < effective_to
    )
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='商品价格规则';

CREATE TABLE price_rule_history (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    merchant_id BIGINT UNSIGNED NOT NULL,
    price_rule_id BIGINT UNSIGNED NOT NULL,
    rule_version INT NOT NULL,
    change_type VARCHAR(24) NOT NULL COMMENT 'CREATE/UPDATE/ENABLE/DISABLE',
    before_snapshot JSON NULL,
    after_snapshot JSON NOT NULL,
    operator_id BIGINT UNSIGNED NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_price_rule_history_version (price_rule_id, rule_version),
    KEY idx_price_rule_history_merchant_time (merchant_id, created_at),
    CONSTRAINT fk_price_rule_history_merchant FOREIGN KEY (merchant_id) REFERENCES sys_merchant (id),
    CONSTRAINT fk_price_rule_history_rule FOREIGN KEY (price_rule_id) REFERENCES price_rule (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='价格规则版本历史';

INSERT INTO sys_permission
    (permission_code, permission_name, permission_type, resource_path, http_method, status)
VALUES
    ('PRICE_READ', '查看价格中心', 'API', '/api/v1/admin/price-rules', 'GET', 1),
    ('PRICE_RULE_MANAGE', '管理价格规则', 'API', '/api/v1/admin/price-rules', 'POST', 1),
    ('PRICE_ADJUST', '调整商品及规格价格', 'API', '/api/v1/admin/products/{id}/price', 'PUT', 1),
    ('PRICE_QUOTE', '价格试算', 'API', '/api/v1/admin/pricing/quote', 'POST', 1)
ON DUPLICATE KEY UPDATE
    permission_name=VALUES(permission_name),
    resource_path=VALUES(resource_path),
    http_method=VALUES(http_method),
    status=VALUES(status);

-- The product manager owns product and price maintenance in the initial single-merchant release.
INSERT IGNORE INTO sys_role_permission (role_id, permission_id, created_at)
SELECT r.id, p.id, NOW(3)
FROM sys_role r
JOIN sys_permission p ON p.permission_code IN (
    'PRICE_READ', 'PRICE_RULE_MANAGE', 'PRICE_ADJUST', 'PRICE_QUOTE'
)
WHERE r.role_code IN ('SUPER_ADMIN', 'PRODUCT_MANAGER')
  AND p.status = 1;
