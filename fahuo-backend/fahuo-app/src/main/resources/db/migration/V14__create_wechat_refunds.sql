CREATE TABLE payment_refund (
 id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
 merchant_id BIGINT UNSIGNED NOT NULL,
 payment_id BIGINT UNSIGNED NOT NULL,
 operator_id BIGINT UNSIGNED NOT NULL,
 idempotency_key VARCHAR(64) NOT NULL,
 out_refund_no VARCHAR(32) NOT NULL,
 refund_id VARCHAR(64) NULL,
 amount DECIMAL(12,2) NOT NULL,
 reason VARCHAR(80) NOT NULL,
 status VARCHAR(24) NOT NULL DEFAULT 'CREATING',
 created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
 PRIMARY KEY(id),
 UNIQUE KEY uk_refund_no(out_refund_no),
 UNIQUE KEY uk_refund_request(merchant_id,idempotency_key),
 UNIQUE KEY uk_refund_channel_id(merchant_id,refund_id),
 KEY idx_refund_payment(merchant_id,payment_id),
 KEY idx_refund_reconcile(status,updated_at,id),
 CONSTRAINT fk_refund_payment FOREIGN KEY(payment_id) REFERENCES payment_transaction(id),
 CONSTRAINT fk_refund_merchant FOREIGN KEY(merchant_id) REFERENCES sys_merchant(id),
 CONSTRAINT ck_refund_amount CHECK(amount>0),
 CONSTRAINT ck_refund_status CHECK(status IN ('CREATING','UNKNOWN','PROCESSING','SUCCESS','CLOSED','ABNORMAL'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
INSERT INTO sys_permission(permission_code,permission_name,permission_type,resource_path,http_method,status)
VALUES ('REFUND_READ','查看退款单','API','/api/v1/admin/finance/refunds','GET',1),
       ('REFUND_MANAGE','发起退款及同步','API','/api/v1/admin/finance/refunds','POST',1);
INSERT IGNORE INTO sys_role_permission(role_id,permission_id)
SELECT r.id,p.id FROM sys_role r JOIN sys_permission p ON p.permission_code IN ('REFUND_READ','REFUND_MANAGE')
WHERE r.role_code='SUPER_ADMIN' AND p.status=1;
