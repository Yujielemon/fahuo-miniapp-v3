ALTER TABLE customer
 ADD COLUMN merchant_alias VARCHAR(128) NULL,
 ADD COLUMN customer_level VARCHAR(32) NULL COMMENT '运营分类，不参与定价',
 ADD COLUMN merchant_remark VARCHAR(500) NULL,
 ADD COLUMN tags JSON NULL,
 ADD COLUMN auth_version BIGINT UNSIGNED NOT NULL DEFAULT 0,
 ADD KEY idx_customer_admin_status(merchant_id,status,id),
 ADD KEY idx_customer_admin_level(merchant_id,customer_level,id);
ALTER TABLE customer_refresh_token ADD COLUMN auth_version BIGINT UNSIGNED NOT NULL DEFAULT 0;
INSERT INTO sys_permission(permission_code,permission_name,permission_type,resource_path,http_method,status)
VALUES ('CUSTOMER_READ','查看客户','API','/api/v1/admin/customers','GET',1),
 ('CUSTOMER_EDIT','编辑客户档案','API','/api/v1/admin/customers/{id}','PUT',1),
 ('CUSTOMER_STATUS','停用或启用客户','API','/api/v1/admin/customers/{id}/status','PUT',1),
 ('CUSTOMER_PHONE_READ','查看客户手机号','API','/api/v1/admin/customers/{id}/phone','GET',1);
INSERT IGNORE INTO sys_role_permission(role_id,permission_id)
SELECT r.id,p.id FROM sys_role r JOIN sys_permission p ON p.permission_code IN ('CUSTOMER_READ','CUSTOMER_EDIT','CUSTOMER_STATUS','CUSTOMER_PHONE_READ')
WHERE r.role_code='SUPER_ADMIN' AND p.status=1;
