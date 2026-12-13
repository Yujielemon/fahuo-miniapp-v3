-- Consumer WeChat identities are bound to customer.wx_openid (unique per merchant).
-- Never store the WeChat session_key: it is used only during code2Session validation.
ALTER TABLE customer
    ADD COLUMN last_login_at DATETIME(3) NULL AFTER status;

CREATE TABLE customer_refresh_token (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    customer_id BIGINT UNSIGNED NOT NULL,
    merchant_id BIGINT UNSIGNED NOT NULL,
    token_hash CHAR(64) NOT NULL,
    family_id CHAR(36) NOT NULL,
    expires_at DATETIME(3) NOT NULL,
    revoked_at DATETIME(3) NULL,
    replaced_by_hash CHAR(64) NULL,
    ip_address VARCHAR(45) NULL,
    user_agent VARCHAR(512) NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_customer_refresh_token_hash (token_hash),
    KEY idx_customer_refresh_owner (merchant_id, customer_id),
    KEY idx_customer_refresh_family (family_id),
    KEY idx_customer_refresh_expiry (expires_at),
    CONSTRAINT fk_customer_refresh_merchant
        FOREIGN KEY (merchant_id) REFERENCES sys_merchant (id),
    CONSTRAINT fk_customer_refresh_customer
        FOREIGN KEY (merchant_id, customer_id) REFERENCES customer (merchant_id, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='消费者刷新令牌';
