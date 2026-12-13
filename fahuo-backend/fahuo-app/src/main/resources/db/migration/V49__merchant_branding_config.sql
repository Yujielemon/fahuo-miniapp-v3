CREATE TABLE merchant_branding_config (
    merchant_id BIGINT UNSIGNED NOT NULL,
    system_name VARCHAR(64) NOT NULL DEFAULT '发货管理系统',
    logo_url VARCHAR(512) NULL,
    updated_by BIGINT UNSIGNED NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (merchant_id),
    CONSTRAINT fk_merchant_branding_config_merchant
        FOREIGN KEY (merchant_id) REFERENCES sys_merchant (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
