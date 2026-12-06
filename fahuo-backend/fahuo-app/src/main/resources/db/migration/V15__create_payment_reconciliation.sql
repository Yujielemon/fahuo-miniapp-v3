CREATE TABLE payment_reconciliation_run (
 id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
 merchant_id BIGINT UNSIGNED NOT NULL,
 bill_date DATE NOT NULL,
 status VARCHAR(24) NOT NULL,
 bill_sha1 CHAR(40) NULL,
 payment_count INT NOT NULL DEFAULT 0,
 refund_count INT NOT NULL DEFAULT 0,
 payment_amount DECIMAL(18,2) NOT NULL DEFAULT 0,
 refund_requested_amount DECIMAL(18,2) NOT NULL DEFAULT 0,
 difference_count INT NOT NULL DEFAULT 0,
 excluded_count INT NOT NULL DEFAULT 0,
 error_code VARCHAR(64) NULL,
 created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 PRIMARY KEY(id),
 UNIQUE KEY uk_recon_merchant_run(merchant_id,id),
 KEY idx_recon_date(merchant_id,bill_date,id),
 CONSTRAINT fk_recon_merchant FOREIGN KEY(merchant_id) REFERENCES sys_merchant(id),
 CONSTRAINT ck_recon_status CHECK(status IN ('MATCHED','DIFFERENCES','FAILED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
CREATE TABLE payment_reconciliation_item (
 id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
 merchant_id BIGINT UNSIGNED NOT NULL,
 run_id BIGINT UNSIGNED NOT NULL,
 kind VARCHAR(16) NOT NULL,
 reference_no VARCHAR(64) NOT NULL,
 code VARCHAR(40) NOT NULL,
 bill_amount DECIMAL(18,2) NULL,
 local_amount DECIMAL(18,2) NULL,
 bill_status VARCHAR(24) NULL,
 local_status VARCHAR(24) NULL,
 PRIMARY KEY(id),
 KEY idx_recon_item(merchant_id,run_id,id),
 CONSTRAINT fk_recon_item_run FOREIGN KEY(merchant_id,run_id) REFERENCES payment_reconciliation_run(merchant_id,id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
INSERT INTO sys_permission(permission_code,permission_name,permission_type,resource_path,http_method,status)
VALUES ('RECONCILIATION_READ','查看支付对账','API','/api/v1/admin/finance/reconciliation','GET',1),
       ('RECONCILIATION_RUN','执行支付对账','API','/api/v1/admin/finance/reconciliation','POST',1);
INSERT IGNORE INTO sys_role_permission(role_id,permission_id)
SELECT r.id,p.id FROM sys_role r JOIN sys_permission p ON p.permission_code IN ('RECONCILIATION_READ','RECONCILIATION_RUN')
WHERE r.role_code='SUPER_ADMIN' AND p.status=1;
