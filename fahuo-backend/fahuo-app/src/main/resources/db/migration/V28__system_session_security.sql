ALTER TABLE sys_staff ADD COLUMN auth_version BIGINT UNSIGNED NOT NULL DEFAULT 1;
ALTER TABLE sys_refresh_token ADD COLUMN auth_version BIGINT UNSIGNED NOT NULL DEFAULT 0;
UPDATE sys_refresh_token SET revoked_at=NOW(3) WHERE revoked_at IS NULL;
INSERT INTO sys_permission(permission_code,permission_name,permission_type,resource_path,http_method,status) VALUES
('SYS_LOGIN_LOG_READ','查看登录日志','API','/api/v1/system/security/login-logs','GET',1),
('SYS_SESSION_READ','查看员工会话','API','/api/v1/system/security/sessions','GET',1),
('SYS_SESSION_REVOKE','撤销员工全部会话','API','/api/v1/system/security/sessions/revoke','POST',1),
('SYS_CONFIG_READ','查看运行配置','API','/api/v1/system/settings','GET',1),
('SYS_CONFIG_UPDATE','修改运费配置','API','/api/v1/system/settings/shipping','PUT',1),
('SYS_NOTIFICATION_READ','查看业务消息','API','/api/v1/system/notifications','GET',1);
INSERT IGNORE INTO sys_role_permission(role_id,permission_id) SELECT r.id,p.id FROM sys_role r JOIN sys_permission p ON p.permission_code IN ('SYS_LOGIN_LOG_READ','SYS_SESSION_READ','SYS_SESSION_REVOKE','SYS_CONFIG_READ','SYS_CONFIG_UPDATE','SYS_NOTIFICATION_READ') WHERE r.role_code='SUPER_ADMIN' AND p.status=1;
