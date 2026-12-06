CREATE TABLE supplier (
 id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT, merchant_id BIGINT UNSIGNED NOT NULL,
 supplier_code VARCHAR(48) NOT NULL, supplier_name VARCHAR(128) NOT NULL,
 contact_name VARCHAR(64) NULL, contact_phone VARCHAR(32) NULL, address VARCHAR(255) NULL,
 remark VARCHAR(500) NULL, status TINYINT NOT NULL DEFAULT 1,
 created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
 PRIMARY KEY(id), UNIQUE KEY uk_supplier_code(merchant_id,supplier_code), UNIQUE KEY uk_supplier_id(merchant_id,id),
 CONSTRAINT fk_supplier_merchant FOREIGN KEY(merchant_id) REFERENCES sys_merchant(id),
 CONSTRAINT ck_supplier_status CHECK(status IN (0,1))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
CREATE TABLE purchase_order (
 id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT, merchant_id BIGINT UNSIGNED NOT NULL,
 request_key VARCHAR(64) NOT NULL, purchase_no VARCHAR(32) NOT NULL,
 supplier_id BIGINT UNSIGNED NOT NULL, supplier_name_snapshot VARCHAR(128) NOT NULL,
 warehouse_id BIGINT UNSIGNED NOT NULL, status VARCHAR(16) NOT NULL DEFAULT 'PENDING',
 ordered_amount DECIMAL(16,2) NOT NULL, remark VARCHAR(500) NULL,
 created_by BIGINT UNSIGNED NOT NULL, reviewed_by BIGINT UNSIGNED NULL,
 review_note VARCHAR(255) NULL, reviewed_at DATETIME(3) NULL,
 closed_by BIGINT UNSIGNED NULL, close_note VARCHAR(255) NULL, closed_at DATETIME(3) NULL,
 created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 PRIMARY KEY(id), UNIQUE KEY uk_purchase_no(merchant_id,purchase_no), UNIQUE KEY uk_purchase_request(merchant_id,request_key),
 UNIQUE KEY uk_purchase_id(merchant_id,id), KEY idx_purchase_status(merchant_id,status,id), KEY idx_purchase_supplier(merchant_id,supplier_id,id),
 KEY idx_purchase_warehouse(merchant_id,warehouse_id,status),
 CONSTRAINT fk_purchase_supplier FOREIGN KEY(merchant_id,supplier_id) REFERENCES supplier(merchant_id,id),
 CONSTRAINT fk_purchase_warehouse FOREIGN KEY(merchant_id,warehouse_id) REFERENCES warehouse(merchant_id,id),
 CONSTRAINT ck_purchase_status CHECK(status IN ('PENDING','APPROVED','REJECTED','CLOSED')),
 CONSTRAINT ck_purchase_amount CHECK(ordered_amount>0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
CREATE TABLE purchase_item (
 id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT, merchant_id BIGINT UNSIGNED NOT NULL,
 order_id BIGINT UNSIGNED NOT NULL, sku_id BIGINT UNSIGNED NOT NULL,
 sku_code_snapshot VARCHAR(128) NOT NULL, product_name_snapshot VARCHAR(255) NOT NULL,
 quantity BIGINT UNSIGNED NOT NULL, unit_cost DECIMAL(12,2) NOT NULL,
 received_qty BIGINT UNSIGNED NOT NULL DEFAULT 0, returned_qty BIGINT UNSIGNED NOT NULL DEFAULT 0,
 PRIMARY KEY(id), UNIQUE KEY uk_purchase_item(merchant_id,order_id,sku_id),
 UNIQUE KEY uk_purchase_item_id(merchant_id,order_id,id),
 CONSTRAINT fk_purchase_item_order FOREIGN KEY(merchant_id,order_id) REFERENCES purchase_order(merchant_id,id),
 CONSTRAINT fk_purchase_item_sku FOREIGN KEY(merchant_id,sku_id) REFERENCES product_sku(merchant_id,id),
 CONSTRAINT ck_purchase_item CHECK(quantity>0 AND unit_cost>0 AND received_qty<=quantity AND returned_qty<=received_qty)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
CREATE TABLE purchase_movement (
 id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT, merchant_id BIGINT UNSIGNED NOT NULL,
 order_id BIGINT UNSIGNED NOT NULL, item_id BIGINT UNSIGNED NOT NULL, request_key VARCHAR(64) NOT NULL,
 movement_type VARCHAR(12) NOT NULL, quantity BIGINT UNSIGNED NOT NULL, reason VARCHAR(255) NOT NULL,
 status VARCHAR(16) NOT NULL DEFAULT 'PENDING', created_by BIGINT UNSIGNED NOT NULL, reviewed_by BIGINT UNSIGNED NULL,
 review_note VARCHAR(255) NULL, created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3), reviewed_at DATETIME(3) NULL,
 PRIMARY KEY(id), UNIQUE KEY uk_purchase_move_request(merchant_id,request_key),
 KEY idx_purchase_move_order(merchant_id,order_id,status,id),
 CONSTRAINT fk_purchase_move_item FOREIGN KEY(merchant_id,order_id,item_id) REFERENCES purchase_item(merchant_id,order_id,id),
 CONSTRAINT ck_purchase_move_type CHECK(movement_type IN ('RECEIVE','RETURN')),
 CONSTRAINT ck_purchase_move_status CHECK(status IN ('PENDING','APPROVED','REJECTED')),
 CONSTRAINT ck_purchase_move_qty CHECK(quantity>0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
INSERT INTO sys_permission(permission_code,permission_name,permission_type,resource_path,http_method,status) VALUES
 ('PURCHASE_READ','查看采购及供应商','API','/api/v1/admin/purchase','GET',1),
 ('SUPPLIER_MANAGE','维护供应商','API','/api/v1/admin/purchase/suppliers','POST',1),
 ('PURCHASE_SUBMIT','提交采购及收退货单','API','/api/v1/admin/purchase/orders','POST',1),
 ('PURCHASE_APPROVE','复核采购及收退货单','API','/api/v1/admin/purchase/orders/{id}/review','POST',1),
 ('SUPPLIER_CONTACT_READ','查看供应商联系方式','API','/api/v1/admin/purchase/suppliers/{id}/contact','GET',1);
INSERT IGNORE INTO sys_role_permission(role_id,permission_id)
SELECT r.id,p.id FROM sys_role r JOIN sys_permission p ON p.permission_code IN ('PURCHASE_READ','SUPPLIER_MANAGE','PURCHASE_SUBMIT','PURCHASE_APPROVE','SUPPLIER_CONTACT_READ')
WHERE r.role_code='SUPER_ADMIN' AND p.status=1;
