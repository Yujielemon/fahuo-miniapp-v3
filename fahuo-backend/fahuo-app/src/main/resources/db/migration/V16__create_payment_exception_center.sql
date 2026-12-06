CREATE TABLE payment_exception_case (
 id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
 merchant_id BIGINT UNSIGNED NOT NULL,
 source_key VARCHAR(180) NOT NULL,
 kind VARCHAR(16) NOT NULL,
 reference_no VARCHAR(64) NOT NULL,
 code VARCHAR(48) NOT NULL,
 detail VARCHAR(255) NULL,
 status VARCHAR(24) NOT NULL DEFAULT 'OPEN',
 submitter_id BIGINT UNSIGNED NULL,
 reviewer_id BIGINT UNSIGNED NULL,
 review_note VARCHAR(500) NULL,
 last_sync_at DATETIME(3) NULL,
 last_sync_result VARCHAR(80) NULL,
 created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 last_seen_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
 PRIMARY KEY(id),
 UNIQUE KEY uk_exception_source(merchant_id,source_key),
 UNIQUE KEY uk_exception_merchant_id(merchant_id,id),
 KEY idx_exception_status(merchant_id,status,id),
 CONSTRAINT fk_exception_merchant FOREIGN KEY(merchant_id) REFERENCES sys_merchant(id),
 CONSTRAINT ck_exception_status CHECK(status IN ('OPEN','REVIEW_PENDING','REVIEWED')),
 CONSTRAINT ck_exception_kind CHECK(kind IN ('PAYMENT','REFUND','BILL'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
CREATE TABLE payment_exception_event (
 id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
 merchant_id BIGINT UNSIGNED NOT NULL,
 case_id BIGINT UNSIGNED NOT NULL,
 operator_id BIGINT UNSIGNED NULL,
 action VARCHAR(32) NOT NULL,
 note VARCHAR(500) NULL,
 created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 PRIMARY KEY(id),
 KEY idx_exception_event(merchant_id,case_id,id),
 CONSTRAINT fk_exception_event_case FOREIGN KEY(merchant_id,case_id) REFERENCES payment_exception_case(merchant_id,id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
INSERT INTO sys_permission(permission_code,permission_name,permission_type,resource_path,http_method,status)
VALUES ('PAYMENT_EXCEPTION_READ','查看支付异常','API','/api/v1/admin/finance/exceptions','GET',1),
       ('PAYMENT_EXCEPTION_HANDLE','核实及提交支付异常','API','/api/v1/admin/finance/exceptions','POST',1),
       ('PAYMENT_EXCEPTION_APPROVE','复核支付异常','API','/api/v1/admin/finance/exceptions/{id}/review','POST',1);
INSERT IGNORE INTO sys_role_permission(role_id,permission_id)
SELECT r.id,p.id FROM sys_role r JOIN sys_permission p ON p.permission_code IN ('PAYMENT_EXCEPTION_READ','PAYMENT_EXCEPTION_HANDLE','PAYMENT_EXCEPTION_APPROVE')
WHERE r.role_code='SUPER_ADMIN' AND p.status=1;
