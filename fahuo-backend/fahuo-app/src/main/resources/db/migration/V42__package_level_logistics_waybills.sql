-- V42: package-level electronic waybill lifecycle for multi-warehouse fulfillment.
-- Keep legacy shipping_task/logistics_waybill tables unchanged for SINGLE orders.
-- A package is the independent carrier contract and shipment unit for MULTI orders.

CREATE TABLE logistics_package_label_order (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    merchant_id BIGINT UNSIGNED NOT NULL,
    fulfillment_id BIGINT UNSIGNED NOT NULL,
    package_id BIGINT UNSIGNED NOT NULL,
    request_key VARCHAR(64) NOT NULL,
    provider_order_no VARCHAR(64) NOT NULL,
    carrier_code VARCHAR(24) NOT NULL,
    account_id BIGINT UNSIGNED NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'PENDING',
    tracking_no VARCHAR(64) NULL,
    kuaidi100_task_id VARCHAR(64) NULL,
    kd_com_order_num VARCHAR(128) NULL,
    label_url VARCHAR(1024) NULL,
    provider_code VARCHAR(32) NULL,
    provider_message VARCHAR(255) NULL,
    request_snapshot JSON NULL,
    request_payload_ciphertext MEDIUMTEXT NULL COMMENT 'AES-GCM encrypted exact Kuaidi100 request for safe reconciliation',
    response_snapshot JSON NULL,
    created_by BIGINT UNSIGNED NOT NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY(id),
    UNIQUE KEY uk_package_label_merchant_id(merchant_id,id),
    UNIQUE KEY uk_package_label_request(merchant_id,fulfillment_id,package_id,request_key),
    UNIQUE KEY uk_package_label_provider_order(merchant_id,provider_order_no),
    KEY idx_package_label_scope(merchant_id,fulfillment_id,package_id,id),
    KEY idx_package_label_pending(status,updated_at,id),
    CONSTRAINT fk_package_label_package FOREIGN KEY(merchant_id,fulfillment_id,package_id)
        REFERENCES logistics_package(merchant_id,fulfillment_id,id),
    CONSTRAINT fk_package_label_account FOREIGN KEY(merchant_id,account_id)
        REFERENCES logistics_carrier_account(merchant_id,id),
    CONSTRAINT fk_package_label_carrier FOREIGN KEY(carrier_code)
        REFERENCES logistics_carrier(carrier_code),
    CONSTRAINT ck_package_label_status CHECK(status IN ('PENDING','SUCCESS','FAILED','UNKNOWN','CANCELLED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='多仓包裹级快递100电子面单申请幂等记录';

CREATE TABLE logistics_package_waybill (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    merchant_id BIGINT UNSIGNED NOT NULL,
    fulfillment_id BIGINT UNSIGNED NOT NULL,
    package_id BIGINT UNSIGNED NOT NULL,
    label_order_id BIGINT UNSIGNED NOT NULL,
    provider VARCHAR(16) NOT NULL DEFAULT 'KUAIDI100',
    provider_order_no VARCHAR(64) NOT NULL,
    account_id BIGINT UNSIGNED NOT NULL,
    kuaidi100_task_id VARCHAR(64) NULL,
    kd_com_order_num VARCHAR(128) NULL,
    carrier_code VARCHAR(24) NOT NULL,
    tracking_no VARCHAR(64) NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'ACTIVE',
    label_url VARCHAR(1024) NULL,
    label_order_status VARCHAR(16) NOT NULL DEFAULT 'SUCCESS',
    print_status VARCHAR(16) NULL,
    cancel_status VARCHAR(16) NULL,
    provider_error_code VARCHAR(32) NULL,
    provider_error_message VARCHAR(255) NULL,
    created_by BIGINT UNSIGNED NOT NULL,
    label_created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    shipped_by BIGINT UNSIGNED NULL,
    shipped_at DATETIME(3) NULL,
    cancelled_at DATETIME(3) NULL,
    sync_at DATETIME(3) NULL,
    sync_key VARCHAR(64) NULL,
    sync_status VARCHAR(16) NULL,
    track_json JSON NULL,
    track_at DATETIME(3) NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    active_slot TINYINT GENERATED ALWAYS AS (CASE WHEN status='ACTIVE' THEN 1 ELSE NULL END) STORED,
    PRIMARY KEY(id),
    UNIQUE KEY uk_package_waybill_merchant_id(merchant_id,id),
    UNIQUE KEY uk_package_waybill_active(merchant_id,package_id,active_slot),
    UNIQUE KEY uk_package_waybill_provider_order(merchant_id,provider_order_no),
    -- Tracking numbers are unique only among ACTIVE waybills: after a cancel the
    -- carrier may re-issue the same number, and the VOID row (active_slot NULL)
    -- must not block the replacement ACTIVE row.
    UNIQUE KEY uk_package_waybill_tracking(merchant_id,carrier_code,tracking_no,active_slot),
    KEY idx_package_waybill_callback(merchant_id,kuaidi100_task_id),
    KEY idx_package_waybill_fulfillment(merchant_id,fulfillment_id,package_id,status),
    CONSTRAINT fk_package_waybill_package FOREIGN KEY(merchant_id,fulfillment_id,package_id)
        REFERENCES logistics_package(merchant_id,fulfillment_id,id),
    CONSTRAINT fk_package_waybill_label_order FOREIGN KEY(merchant_id,label_order_id)
        REFERENCES logistics_package_label_order(merchant_id,id),
    CONSTRAINT fk_package_waybill_account FOREIGN KEY(merchant_id,account_id)
        REFERENCES logistics_carrier_account(merchant_id,id),
    CONSTRAINT fk_package_waybill_carrier FOREIGN KEY(carrier_code)
        REFERENCES logistics_carrier(carrier_code),
    CONSTRAINT ck_package_waybill_provider CHECK(provider='KUAIDI100'),
    CONSTRAINT ck_package_waybill_status CHECK(status IN ('ACTIVE','VOID')),
    CONSTRAINT ck_package_waybill_label_status CHECK(label_order_status IN ('SUCCESS','CANCELLED')),
    CONSTRAINT ck_package_waybill_print_status CHECK(print_status IS NULL OR print_status IN ('PENDING','SUCCESS','FAILED','UNKNOWN')),
    CONSTRAINT ck_package_waybill_cancel_status CHECK(cancel_status IS NULL OR cancel_status IN ('PENDING','SUCCESS','FAILED','UNKNOWN')),
    CONSTRAINT ck_package_waybill_sync_status CHECK(sync_status IS NULL OR sync_status IN ('PENDING','SUCCESS','FAILED','UNKNOWN'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='多仓包裹级独立运单';


CREATE TABLE logistics_package_provider_job (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    merchant_id BIGINT UNSIGNED NOT NULL,
    package_waybill_id BIGINT UNSIGNED NOT NULL,
    job_type VARCHAR(24) NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'PENDING',
    attempt_count INT NOT NULL DEFAULT 0,
    max_attempts INT NOT NULL DEFAULT 8,
    next_attempt_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    lease_token VARCHAR(64) NULL COMMENT 'claim lease token; terminal writes must match it',
    claimed_at DATETIME(3) NULL,
    last_error VARCHAR(255) NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY(id),
    UNIQUE KEY uk_package_provider_job(merchant_id,package_waybill_id,job_type),
    KEY idx_package_provider_job_due(status,next_attempt_at,id),
    CONSTRAINT fk_package_provider_job_waybill FOREIGN KEY(merchant_id,package_waybill_id)
        REFERENCES logistics_package_waybill(merchant_id,id),
    CONSTRAINT ck_package_provider_job_type CHECK(job_type IN ('TRACK_SUBSCRIBE')),
    CONSTRAINT ck_package_provider_job_status CHECK(status IN ('PENDING','PROCESSING','RETRY','SUCCEEDED','DEAD'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='多仓包裹物流第三方订阅持久化任务';

INSERT INTO sys_permission(permission_code,permission_name,permission_type,resource_path,http_method,status)
VALUES
('LOGISTICS_PACKAGE_LABEL_CREATE','申请多仓包裹电子面单','API','/api/v1/admin/fulfillments/{fulfillmentId}/packages/{packageId}/waybill','POST',1),
('LOGISTICS_PACKAGE_LABEL_CANCEL','取消多仓包裹电子面单','API','/api/v1/admin/fulfillments/{fulfillmentId}/packages/{packageId}/waybills/{waybillId}/cancel','POST',1),
('LOGISTICS_PACKAGE_LABEL_PRINT','确认或复打多仓包裹电子面单','API','/api/v1/admin/fulfillments/{fulfillmentId}/packages/{packageId}/waybills/{waybillId}/print','POST',1),
('LOGISTICS_PACKAGE_SHIP','确认多仓包裹发货','API','/api/v1/admin/fulfillments/{fulfillmentId}/packages/{packageId}/ship','POST',1)
ON DUPLICATE KEY UPDATE permission_name=VALUES(permission_name),status=VALUES(status);

INSERT IGNORE INTO sys_role_permission(role_id,permission_id)
SELECT r.id,p.id FROM sys_role r JOIN sys_permission p
ON p.permission_code IN (
    'LOGISTICS_PACKAGE_LABEL_CREATE','LOGISTICS_PACKAGE_LABEL_CANCEL',
    'LOGISTICS_PACKAGE_LABEL_PRINT','LOGISTICS_PACKAGE_SHIP'
)
WHERE r.role_code='SUPER_ADMIN' AND p.status=1;
