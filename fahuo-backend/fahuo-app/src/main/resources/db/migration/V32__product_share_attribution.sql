CREATE TABLE product_share_event (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    merchant_id BIGINT UNSIGNED NOT NULL,
    event_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    share_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    event_type VARCHAR(24) NOT NULL COMMENT 'SHARE_INITIATED 分享发起 PRODUCT_OPEN 分享链接访问',
    share_source VARCHAR(24) NOT NULL COMMENT 'PRODUCT_DETAIL 商品详情 LIVESTREAM 直播活动',
    share_channel VARCHAR(24) NOT NULL COMMENT 'FRIEND 好友/群 TIMELINE 朋友圈 LIVE_ROOM 直播间链接',
    product_id BIGINT UNSIGNED NOT NULL,
    sku_id BIGINT UNSIGNED NULL,
    activity_id BIGINT UNSIGNED NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_product_share_event_request (merchant_id, event_id),
    KEY idx_product_share_event_share (merchant_id, share_id, event_type),
    KEY idx_product_share_event_stats (merchant_id, created_at, event_type, product_id),
    KEY idx_product_share_event_product_source (merchant_id, product_id, share_source, share_channel, created_at),
    CONSTRAINT fk_product_share_event_merchant FOREIGN KEY (merchant_id) REFERENCES sys_merchant (id),
    CONSTRAINT fk_product_share_event_product FOREIGN KEY (merchant_id, product_id) REFERENCES product (merchant_id, id),
    CONSTRAINT fk_product_share_event_sku FOREIGN KEY (merchant_id, sku_id) REFERENCES product_sku (merchant_id, id),
    CONSTRAINT fk_product_share_event_activity FOREIGN KEY (merchant_id, activity_id) REFERENCES livestream_price_activity (merchant_id, id),
    CONSTRAINT ck_product_share_event_type CHECK (event_type IN ('SHARE_INITIATED','PRODUCT_OPEN')),
    CONSTRAINT ck_product_share_event_source CHECK (share_source IN ('PRODUCT_DETAIL','LIVESTREAM')),
    CONSTRAINT ck_product_share_event_channel CHECK (share_channel IN ('FRIEND','TIMELINE','LIVE_ROOM'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='商品分享及分享链接访问记录';

INSERT INTO sys_permission
    (permission_code, permission_name, permission_type, resource_path, http_method, status)
VALUES
    ('PRODUCT_SHARE_READ', '查看商品分享统计', 'API', '/api/v1/admin/product-share-analytics', 'GET', 1)
ON DUPLICATE KEY UPDATE
    permission_name=VALUES(permission_name),
    resource_path=VALUES(resource_path),
    http_method=VALUES(http_method),
    status=VALUES(status);

INSERT IGNORE INTO sys_role_permission (role_id, permission_id, created_at)
SELECT r.id, p.id, NOW(3)
FROM sys_role r
JOIN sys_permission p ON p.permission_code='PRODUCT_SHARE_READ' AND p.status=1
WHERE r.role_code IN ('SUPER_ADMIN','PRODUCT_MANAGER');
