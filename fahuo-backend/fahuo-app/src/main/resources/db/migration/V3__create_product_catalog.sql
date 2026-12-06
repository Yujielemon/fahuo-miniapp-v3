CREATE TABLE product (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    merchant_id BIGINT UNSIGNED NOT NULL,
    style_code VARCHAR(64) NOT NULL,
    product_name VARCHAR(128) NOT NULL,
    subtitle VARCHAR(255) NULL,
    description TEXT NULL,
    detail_content MEDIUMTEXT NULL,
    cover_image_url VARCHAR(512) NULL,
    status TINYINT NOT NULL DEFAULT 0 COMMENT '1上架 0下架',
    sort_order INT NOT NULL DEFAULT 0,
    deleted TINYINT NOT NULL DEFAULT 0,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_product_merchant_style (merchant_id, style_code),
    UNIQUE KEY uk_product_merchant_id (merchant_id, id),
    KEY idx_product_merchant_status_sort (merchant_id, status, deleted, sort_order, id),
    CONSTRAINT fk_product_merchant FOREIGN KEY (merchant_id) REFERENCES sys_merchant (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='商品款式';

CREATE TABLE product_sku (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    merchant_id BIGINT UNSIGNED NOT NULL,
    product_id BIGINT UNSIGNED NOT NULL,
    sku_code VARCHAR(64) NOT NULL,
    color_name VARCHAR(64) NULL,
    size_name VARCHAR(64) NULL,
    specification_json JSON NULL,
    image_url VARCHAR(512) NULL,
    status TINYINT NOT NULL DEFAULT 1 COMMENT '1启用 0停用',
    sort_order INT NOT NULL DEFAULT 0,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_product_sku_merchant_code (merchant_id, sku_code),
    UNIQUE KEY uk_product_sku_merchant_id (merchant_id, id),
    KEY idx_product_sku_product_status (merchant_id, product_id, status, sort_order, id),
    CONSTRAINT fk_product_sku_merchant FOREIGN KEY (merchant_id) REFERENCES sys_merchant (id),
    CONSTRAINT fk_product_sku_product FOREIGN KEY (merchant_id, product_id) REFERENCES product (merchant_id, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='商品销售规格';

CREATE TABLE product_image (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    merchant_id BIGINT UNSIGNED NOT NULL,
    product_id BIGINT UNSIGNED NOT NULL,
    sku_id BIGINT UNSIGNED NULL,
    image_url VARCHAR(512) NOT NULL,
    image_type VARCHAR(16) NOT NULL DEFAULT 'DETAIL' COMMENT 'DETAIL详情图 SKU规格图',
    sort_order INT NOT NULL DEFAULT 0,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    KEY idx_product_image_product_sort (merchant_id, product_id, image_type, sort_order, id),
    KEY idx_product_image_sku (sku_id),
    CONSTRAINT fk_product_image_merchant FOREIGN KEY (merchant_id) REFERENCES sys_merchant (id),
    CONSTRAINT fk_product_image_product FOREIGN KEY (merchant_id, product_id) REFERENCES product (merchant_id, id),
    CONSTRAINT fk_product_image_sku FOREIGN KEY (merchant_id, sku_id) REFERENCES product_sku (merchant_id, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='商品图片';
