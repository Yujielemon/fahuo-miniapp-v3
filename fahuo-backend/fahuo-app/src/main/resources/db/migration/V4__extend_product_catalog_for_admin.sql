CREATE TABLE product_category (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    merchant_id BIGINT UNSIGNED NOT NULL,
    parent_id BIGINT UNSIGNED NULL,
    category_name VARCHAR(64) NOT NULL,
    sort_order INT NOT NULL DEFAULT 0,
    status TINYINT NOT NULL DEFAULT 1 COMMENT '1启用 0停用',
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_product_category_merchant_name (merchant_id, category_name),
    UNIQUE KEY uk_product_category_merchant_id (merchant_id, id),
    KEY idx_product_category_parent_status (merchant_id, parent_id, status, sort_order),
    CONSTRAINT fk_product_category_merchant FOREIGN KEY (merchant_id) REFERENCES sys_merchant (id),
    CONSTRAINT fk_product_category_parent FOREIGN KEY (merchant_id, parent_id)
        REFERENCES product_category (merchant_id, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='商品分类';

ALTER TABLE product
    ADD COLUMN category_id BIGINT UNSIGNED NULL AFTER merchant_id,
    ADD KEY idx_product_merchant_category (merchant_id, category_id),
    ADD CONSTRAINT fk_product_category
        FOREIGN KEY (merchant_id, category_id)
        REFERENCES product_category (merchant_id, id);

INSERT INTO sys_permission
    (permission_code, permission_name, permission_type, resource_path, http_method, status)
VALUES
    ('PRODUCT_READ', '查看商品', 'API', '/api/v1/admin/products', 'GET', 1),
    ('PRODUCT_CREATE', '新增商品', 'API', '/api/v1/admin/products', 'POST', 1),
    ('PRODUCT_UPDATE', '编辑商品', 'API', '/api/v1/admin/products/{id}', 'PUT', 1),
    ('PRODUCT_PUBLISH', '商品上下架', 'API', '/api/v1/admin/products/{id}/publish', 'POST', 1),
    ('PRODUCT_SKU_MANAGE', '管理商品规格', 'API', '/api/v1/admin/products/{id}/skus', 'POST', 1),
    ('PRODUCT_CATEGORY_MANAGE', '管理商品分类', 'API', '/api/v1/admin/categories', 'POST', 1)
ON DUPLICATE KEY UPDATE
    permission_name=VALUES(permission_name),
    resource_path=VALUES(resource_path),
    http_method=VALUES(http_method),
    status=VALUES(status);

INSERT IGNORE INTO sys_role_permission (role_id, permission_id, created_at)
SELECT r.id, p.id, NOW(3)
FROM sys_role r
INNER JOIN sys_permission p ON p.permission_code IN (
    'PRODUCT_READ',
    'PRODUCT_CREATE',
    'PRODUCT_UPDATE',
    'PRODUCT_PUBLISH',
    'PRODUCT_SKU_MANAGE',
    'PRODUCT_CATEGORY_MANAGE'
)
WHERE r.role_code IN ('SUPER_ADMIN', 'PRODUCT_MANAGER');
