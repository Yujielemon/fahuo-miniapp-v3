-- Financial records are read-only; grant only to existing super administrators.
-- Fresh installations grant all enabled permissions during bootstrap.
INSERT INTO sys_permission(permission_code,permission_name,permission_type,resource_path,http_method,status)
VALUES ('PAYMENT_READ','查看支付交易','API','/api/v1/admin/finance/payments','GET',1);
INSERT IGNORE INTO sys_role_permission(role_id,permission_id,created_at)
SELECT r.id,p.id,NOW(3) FROM sys_role r JOIN sys_permission p ON p.permission_code='PAYMENT_READ'
WHERE r.role_code='SUPER_ADMIN' AND p.status=1;
