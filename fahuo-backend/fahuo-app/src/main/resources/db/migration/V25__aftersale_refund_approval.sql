CREATE TABLE aftersale_case (
 id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT, merchant_id BIGINT UNSIGNED NOT NULL,
 order_id BIGINT UNSIGNED NOT NULL, customer_id BIGINT UNSIGNED NOT NULL,
 case_type VARCHAR(20) NOT NULL, status VARCHAR(20) NOT NULL DEFAULT 'PENDING',
 reason VARCHAR(255) NOT NULL, amount DECIMAL(12,2) NOT NULL,
 active_order_id BIGINT UNSIGNED GENERATED ALWAYS AS (CASE WHEN status NOT IN ('REJECTED','CANCELLED') THEN order_id ELSE NULL END) STORED,
 reviewed_by BIGINT UNSIGNED NULL, review_note VARCHAR(255) NULL, return_instruction VARCHAR(500) NULL,
 return_carrier VARCHAR(24) NULL, return_tracking VARCHAR(64) NULL,
 inspected_by BIGINT UNSIGNED NULL, inspection_note VARCHAR(255) NULL, disposition VARCHAR(16) NULL,
 finance_by BIGINT UNSIGNED NULL, finance_note VARCHAR(255) NULL, refund_no VARCHAR(32) NULL,
 created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3), updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
 PRIMARY KEY(id), UNIQUE KEY uk_aftersale_active(merchant_id,active_order_id), UNIQUE KEY uk_aftersale_refund(refund_no),
 KEY idx_aftersale_order(merchant_id,order_id,id), KEY idx_aftersale_status(merchant_id,status,id),
 CONSTRAINT fk_aftersale_order FOREIGN KEY(merchant_id,order_id) REFERENCES sales_order(merchant_id,id),
 CONSTRAINT fk_aftersale_customer FOREIGN KEY(merchant_id,customer_id) REFERENCES customer(merchant_id,id),
 CONSTRAINT fk_aftersale_refund FOREIGN KEY(refund_no) REFERENCES payment_refund(out_refund_no),
 CONSTRAINT ck_aftersale_type CHECK(case_type IN ('REFUND_ONLY','RETURN_REFUND')),
 CONSTRAINT ck_aftersale_status CHECK(status IN ('PENDING','ACCEPTED','RETURN_SENT','INSPECTED','APPROVED','REJECTED','CANCELLED')),
 CONSTRAINT ck_aftersale_disposition CHECK(disposition IS NULL OR disposition IN ('SELLABLE','QUARANTINE')),
 CONSTRAINT ck_aftersale_amount CHECK(amount>0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
CREATE TABLE aftersale_event (
 id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT, merchant_id BIGINT UNSIGNED NOT NULL, case_id BIGINT UNSIGNED NOT NULL,
 actor_type VARCHAR(12) NOT NULL, actor_id BIGINT UNSIGNED NOT NULL, action VARCHAR(24) NOT NULL,
 created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3), PRIMARY KEY(id), KEY idx_aftersale_event(merchant_id,case_id,id),
 CONSTRAINT fk_aftersale_event_case FOREIGN KEY(case_id) REFERENCES aftersale_case(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
INSERT INTO sys_permission(permission_code,permission_name,permission_type,resource_path,http_method,status) VALUES
 ('AFTERSALE_CASE_READ','查看售后申请','API','/api/v1/admin/aftersale/cases','GET',1),
 ('AFTERSALE_CASE_REVIEW','审核售后申请','API','/api/v1/admin/aftersale/cases/{id}/review','POST',1),
 ('AFTERSALE_INSPECT','退货验收','API','/api/v1/admin/aftersale/cases/{id}/inspect','POST',1),
 ('AFTERSALE_FINANCE_APPROVE','独立批准售后退款','API','/api/v1/admin/aftersale/cases/{id}/approve','POST',1);
INSERT IGNORE INTO sys_role_permission(role_id,permission_id)
SELECT r.id,p.id FROM sys_role r JOIN sys_permission p ON p.permission_code IN ('AFTERSALE_CASE_READ','AFTERSALE_CASE_REVIEW','AFTERSALE_INSPECT','AFTERSALE_FINANCE_APPROVE')
WHERE r.role_code='SUPER_ADMIN' AND p.status=1;
