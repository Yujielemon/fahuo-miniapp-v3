ALTER TABLE inventory ADD COLUMN warning_qty BIGINT UNSIGNED NULL COMMENT 'NULL关闭预警，按可用库存判断';
CREATE TABLE inventory_operation (
 id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
 merchant_id BIGINT UNSIGNED NOT NULL,
 request_key VARCHAR(64) NOT NULL,
 operation_type VARCHAR(16) NOT NULL,
 warehouse_id BIGINT UNSIGNED NOT NULL,
 target_warehouse_id BIGINT UNSIGNED NULL,
 sku_id BIGINT UNSIGNED NOT NULL,
 quantity BIGINT UNSIGNED NOT NULL COMMENT '盘点为目标账面数量，其余为变动数量',
 expected_on_hand BIGINT UNSIGNED NULL,
 expected_reserved BIGINT UNSIGNED NULL,
 expected_updated_at DATETIME(3) NULL,
 reason VARCHAR(255) NOT NULL,
 status VARCHAR(16) NOT NULL DEFAULT 'PENDING',
 submitter_id BIGINT UNSIGNED NOT NULL,
 reviewer_id BIGINT UNSIGNED NULL,
 review_note VARCHAR(255) NULL,
 created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 reviewed_at DATETIME(3) NULL,
 PRIMARY KEY(id),
 UNIQUE KEY uk_inventory_op_request(merchant_id,request_key),
 KEY idx_inventory_op_status(merchant_id,status,id),
 CONSTRAINT fk_inventory_op_wh FOREIGN KEY(merchant_id,warehouse_id) REFERENCES warehouse(merchant_id,id),
 CONSTRAINT fk_inventory_op_target FOREIGN KEY(merchant_id,target_warehouse_id) REFERENCES warehouse(merchant_id,id),
 CONSTRAINT fk_inventory_op_sku FOREIGN KEY(merchant_id,sku_id) REFERENCES product_sku(merchant_id,id),
 CONSTRAINT ck_inventory_op_type CHECK(operation_type IN ('INBOUND','OUTBOUND','TRANSFER','STOCKTAKE')),
 CONSTRAINT ck_inventory_op_status CHECK(status IN ('PENDING','APPROVED','REJECTED')),
 CONSTRAINT ck_inventory_op_scope CHECK((operation_type='TRANSFER' AND target_warehouse_id IS NOT NULL AND target_warehouse_id<>warehouse_id) OR (operation_type<>'TRANSFER' AND target_warehouse_id IS NULL)),
 CONSTRAINT ck_inventory_op_qty CHECK(quantity>0 OR operation_type='STOCKTAKE')
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
INSERT INTO sys_permission(permission_code,permission_name,permission_type,resource_path,http_method,status)
VALUES ('WAREHOUSE_READ','查看仓库库存','API','/api/v1/admin/warehouse','GET',1),
 ('WAREHOUSE_MANAGE','管理仓库及预警','API','/api/v1/admin/warehouse','POST',1),
 ('INVENTORY_SUBMIT','提交库存操作','API','/api/v1/admin/warehouse/operations','POST',1),
 ('INVENTORY_APPROVE','复核库存操作','API','/api/v1/admin/warehouse/operations/{id}/review','POST',1);
INSERT IGNORE INTO sys_role_permission(role_id,permission_id)
SELECT r.id,p.id FROM sys_role r JOIN sys_permission p ON p.permission_code IN ('WAREHOUSE_READ','WAREHOUSE_MANAGE','INVENTORY_SUBMIT','INVENTORY_APPROVE')
WHERE r.role_code='SUPER_ADMIN' AND p.status=1;
