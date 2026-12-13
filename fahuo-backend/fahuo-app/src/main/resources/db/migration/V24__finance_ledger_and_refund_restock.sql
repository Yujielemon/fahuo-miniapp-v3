CREATE TABLE finance_record (
 id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT, merchant_id BIGINT UNSIGNED NOT NULL,
 record_type VARCHAR(24) NOT NULL, purchase_id BIGINT UNSIGNED NULL,
 voucher_no VARCHAR(96) NOT NULL, amount DECIMAL(16,2) NOT NULL,
 occurred_on DATE NOT NULL, reason VARCHAR(255) NOT NULL,
 status VARCHAR(16) NOT NULL DEFAULT 'PENDING',
 created_by BIGINT UNSIGNED NOT NULL, reviewed_by BIGINT UNSIGNED NULL,
 review_note VARCHAR(255) NULL, reviewed_at DATETIME(3) NULL,
 created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 PRIMARY KEY(id), UNIQUE KEY uk_finance_voucher(merchant_id,voucher_no),
 KEY idx_finance_record(merchant_id,status,id), KEY idx_finance_purchase(merchant_id,purchase_id,status),
 CONSTRAINT fk_finance_record_merchant FOREIGN KEY(merchant_id) REFERENCES sys_merchant(id),
 CONSTRAINT fk_finance_record_purchase FOREIGN KEY(merchant_id,purchase_id) REFERENCES purchase_order(merchant_id,id),
 CONSTRAINT ck_finance_record_type CHECK((record_type IN ('SUPPLIER_PAYMENT','SUPPLIER_REFUND') AND purchase_id IS NOT NULL) OR (record_type='EXPENSE' AND purchase_id IS NULL)),
 CONSTRAINT ck_finance_record_status CHECK(status IN ('PENDING','APPROVED','REJECTED')),
 CONSTRAINT ck_finance_record_amount CHECK(amount>0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
CREATE TABLE refund_restock (
 id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT, merchant_id BIGINT UNSIGNED NOT NULL,
 order_id BIGINT UNSIGNED NOT NULL, request_key VARCHAR(64) NOT NULL,
 reason VARCHAR(255) NOT NULL, status VARCHAR(16) NOT NULL DEFAULT 'PENDING',
 active_order_id BIGINT UNSIGNED GENERATED ALWAYS AS (CASE WHEN status IN ('PENDING','APPROVED') THEN order_id ELSE NULL END) STORED,
 created_by BIGINT UNSIGNED NOT NULL, reviewed_by BIGINT UNSIGNED NULL,
 review_note VARCHAR(255) NULL, reviewed_at DATETIME(3) NULL,
 created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 PRIMARY KEY(id), UNIQUE KEY uk_restock_order(merchant_id,active_order_id), UNIQUE KEY uk_restock_request(merchant_id,request_key),
 KEY idx_restock_status(merchant_id,status,id),
 CONSTRAINT fk_restock_order FOREIGN KEY(merchant_id,order_id) REFERENCES sales_order(merchant_id,id),
 CONSTRAINT ck_restock_status CHECK(status IN ('PENDING','APPROVED','REJECTED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
INSERT INTO sys_permission(permission_code,permission_name,permission_type,resource_path,http_method,status) VALUES
 ('FINANCE_READ','查看财务汇总及凭证','API','/api/v1/admin/finance/center','GET',1),
 ('FINANCE_RECORD','登记外部付款及费用凭证','API','/api/v1/admin/finance/center/records','POST',1),
 ('FINANCE_APPROVE','复核财务凭证','API','/api/v1/admin/finance/center/records/{id}/review','POST',1),
 ('AFTERSALE_READ','查看退款库存恢复','API','/api/v1/admin/aftersale/restocks','GET',1),
 ('AFTERSALE_SUBMIT','提交退款库存恢复','API','/api/v1/admin/aftersale/restocks','POST',1),
 ('AFTERSALE_APPROVE','复核退款库存恢复','API','/api/v1/admin/aftersale/restocks/{id}/review','POST',1);
INSERT IGNORE INTO sys_role_permission(role_id,permission_id)
SELECT r.id,p.id FROM sys_role r JOIN sys_permission p ON p.permission_code IN ('FINANCE_READ','FINANCE_RECORD','FINANCE_APPROVE','AFTERSALE_READ','AFTERSALE_SUBMIT','AFTERSALE_APPROVE')
WHERE r.role_code='SUPER_ADMIN' AND p.status=1;
