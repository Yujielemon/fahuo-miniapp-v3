CREATE TABLE shipping_task (
 id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
 merchant_id BIGINT UNSIGNED NOT NULL,
 order_id BIGINT UNSIGNED NOT NULL,
 warehouse_id BIGINT UNSIGNED NOT NULL,
 status VARCHAR(16) NOT NULL DEFAULT 'PICKING',
 carrier_code VARCHAR(24) NULL,
 tracking_no VARCHAR(64) NULL,
 created_by BIGINT UNSIGNED NOT NULL,
 packed_by BIGINT UNSIGNED NULL,
 shipped_by BIGINT UNSIGNED NULL,
 packed_at DATETIME(3) NULL,
 shipped_at DATETIME(3) NULL,
 created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
 PRIMARY KEY(id),
 UNIQUE KEY uk_shipping_order(merchant_id,order_id),
 UNIQUE KEY uk_shipping_tracking(merchant_id,carrier_code,tracking_no),
 KEY idx_shipping_status(merchant_id,status,id),
 CONSTRAINT fk_shipping_order FOREIGN KEY(merchant_id,order_id) REFERENCES sales_order(merchant_id,id),
 CONSTRAINT fk_shipping_warehouse FOREIGN KEY(merchant_id,warehouse_id) REFERENCES warehouse(merchant_id,id),
 CONSTRAINT ck_shipping_status CHECK(status IN ('PICKING','PACKED','SHIPPED','CANCELLED')),
 CONSTRAINT ck_shipping_fields CHECK((status='SHIPPED' AND carrier_code IS NOT NULL AND tracking_no IS NOT NULL AND shipped_at IS NOT NULL AND shipped_by IS NOT NULL) OR (status<>'SHIPPED' AND carrier_code IS NULL AND tracking_no IS NULL AND shipped_at IS NULL AND shipped_by IS NULL))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
CREATE TABLE shipping_event (
 id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
 merchant_id BIGINT UNSIGNED NOT NULL,
 task_id BIGINT UNSIGNED NOT NULL,
 operator_id BIGINT UNSIGNED NOT NULL,
 action VARCHAR(24) NOT NULL,
 note VARCHAR(255) NULL,
 created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 PRIMARY KEY(id), KEY idx_shipping_event(merchant_id,task_id,id),
 CONSTRAINT fk_shipping_event_task FOREIGN KEY(task_id) REFERENCES shipping_task(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
INSERT INTO sys_permission(permission_code,permission_name,permission_type,resource_path,http_method,status)
VALUES ('SHIPPING_READ','查看发货任务','API','/api/v1/admin/shipping','GET',1),
 ('SHIPPING_PREPARE','创建及打包发货任务','API','/api/v1/admin/shipping/tasks','POST',1),
 ('SHIPPING_CONFIRM','确认发货','API','/api/v1/admin/shipping/tasks/{no}/ship','POST',1);
INSERT IGNORE INTO sys_role_permission(role_id,permission_id)
SELECT r.id,p.id FROM sys_role r JOIN sys_permission p ON p.permission_code IN ('SHIPPING_READ','SHIPPING_PREPARE','SHIPPING_CONFIRM')
WHERE r.role_code='SUPER_ADMIN' AND p.status=1;
