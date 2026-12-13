ALTER TABLE sales_order
 ADD COLUMN merchant_remark VARCHAR(500) NULL COMMENT '内部商家备注，不返回消费者',
 ADD KEY idx_order_admin_created (merchant_id,created_at,id),
 ADD KEY idx_order_admin_status (merchant_id,order_status,created_at,id),
 ADD KEY idx_order_admin_warehouse (merchant_id,warehouse_id,created_at,id);
INSERT INTO sys_permission(permission_code,permission_name,permission_type,resource_path,http_method,status)
VALUES ('ORDER_READ','查看订单','API','/api/v1/admin/orders','GET',1),
 ('ORDER_ADDRESS_READ','查看订单收货地址','API','/api/v1/admin/orders/{no}/address','GET',1),
 ('ORDER_REMARK','编辑商家订单备注','API','/api/v1/admin/orders/{no}/remark','PUT',1),
 ('ORDER_CLOSE','关闭已超期未付款订单','API','/api/v1/admin/orders/{no}/close','POST',1);
INSERT IGNORE INTO sys_role_permission(role_id,permission_id)
SELECT r.id,p.id FROM sys_role r JOIN sys_permission p ON p.permission_code IN ('ORDER_READ','ORDER_ADDRESS_READ','ORDER_REMARK','ORDER_CLOSE')
WHERE r.role_code='SUPER_ADMIN' AND p.status=1;
