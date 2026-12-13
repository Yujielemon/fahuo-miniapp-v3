ALTER TABLE inventory ADD COLUMN cost_qty BIGINT UNSIGNED NULL, ADD COLUMN cost_value DECIMAL(30,8) NULL,
 ADD COLUMN cost_revision BIGINT UNSIGNED NOT NULL DEFAULT 0,
 ADD CONSTRAINT ck_inventory_cost_value CHECK(cost_value IS NULL OR cost_value>=0);
CREATE TABLE inventory_cost_flow (
 flow_id BIGINT UNSIGNED NOT NULL, merchant_id BIGINT UNSIGNED NOT NULL,
 quantity_before BIGINT UNSIGNED NOT NULL, quantity_after BIGINT UNSIGNED NOT NULL,
 cost_before DECIMAL(30,8) NULL, cost_delta DECIMAL(30,8) NULL, cost_after DECIMAL(30,8) NULL,
 basis VARCHAR(24) NOT NULL, created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 PRIMARY KEY(flow_id), KEY idx_cost_flow_merchant(merchant_id,flow_id),
 CONSTRAINT fk_cost_flow_inventory FOREIGN KEY(flow_id) REFERENCES inventory_txn(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
CREATE TABLE inventory_cost_adjustment (
 id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT, merchant_id BIGINT UNSIGNED NOT NULL,
 inventory_id BIGINT UNSIGNED NOT NULL, request_key VARCHAR(64) NOT NULL,
 expected_qty BIGINT UNSIGNED NOT NULL, expected_revision BIGINT UNSIGNED NOT NULL,
 previous_value DECIMAL(30,8) NULL, new_value DECIMAL(30,8) NOT NULL,
 reason VARCHAR(255) NOT NULL, status VARCHAR(16) NOT NULL DEFAULT 'PENDING',
 created_by BIGINT UNSIGNED NOT NULL, reviewed_by BIGINT UNSIGNED NULL,
 review_note VARCHAR(255) NULL, created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3), reviewed_at DATETIME(3) NULL,
 PRIMARY KEY(id), UNIQUE KEY uk_cost_adjustment_request(merchant_id,request_key),
 KEY idx_cost_adjustment(merchant_id,status,id),
 CONSTRAINT fk_cost_adjustment_inventory FOREIGN KEY(merchant_id,inventory_id) REFERENCES inventory(merchant_id,id),
 CONSTRAINT ck_cost_adjustment_status CHECK(status IN ('PENDING','APPROVED','REJECTED')),
 CONSTRAINT ck_cost_adjustment_value CHECK(new_value>=0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
INSERT INTO sys_permission(permission_code,permission_name,permission_type,resource_path,http_method,status) VALUES
 ('COST_READ','查看库存成本与订单贡献','API','/api/v1/admin/finance/cost','GET',1),
 ('COST_SUBMIT','提交成本调整','API','/api/v1/admin/finance/cost/adjustments','POST',1),
 ('COST_APPROVE','复核成本调整','API','/api/v1/admin/finance/cost/adjustments/{id}/review','POST',1);
INSERT IGNORE INTO sys_role_permission(role_id,permission_id)
SELECT r.id,p.id FROM sys_role r JOIN sys_permission p ON p.permission_code IN ('COST_READ','COST_SUBMIT','COST_APPROVE') WHERE r.role_code='SUPER_ADMIN' AND p.status=1;
