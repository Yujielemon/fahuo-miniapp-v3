CREATE TABLE sys_operation_log (
 id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
 merchant_id BIGINT UNSIGNED NOT NULL,
 operator_id BIGINT UNSIGNED NOT NULL,
 module VARCHAR(32) NOT NULL,
 action VARCHAR(32) NOT NULL,
 target_type VARCHAR(32) NOT NULL,
 target_id BIGINT UNSIGNED NULL,
 description VARCHAR(255) NULL,
 ip_address VARCHAR(45) NULL,
 user_agent VARCHAR(512) NULL,
 created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 PRIMARY KEY (id),
 KEY idx_sys_operation_merchant_time (merchant_id,created_at),
 CONSTRAINT fk_sys_operation_merchant FOREIGN KEY (merchant_id) REFERENCES sys_merchant(id),
 CONSTRAINT fk_sys_operation_staff FOREIGN KEY (operator_id) REFERENCES sys_staff(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='商家后台操作审计日志';

INSERT INTO sys_permission(permission_code,permission_name,permission_type,resource_path,http_method,status)
VALUES
('SYS_STAFF_ASSIGN_ROLE','分配员工角色','API','/api/v1/system/staff/{id}/roles','PUT',1),
('SYS_STAFF_RESET_PASSWORD','重置员工密码','API','/api/v1/system/staff/{id}/reset-password','POST',1),
('SYS_ROLE_CREATE','创建角色','API','/api/v1/system/roles','POST',1),
('SYS_ROLE_UPDATE','修改角色','API','/api/v1/system/roles/{id}','PUT',1),
('SYS_ROLE_DELETE','删除角色','API','/api/v1/system/roles/{id}','DELETE',1),
('SYS_ROLE_ASSIGN_PERMISSION','分配角色权限','API','/api/v1/system/roles/{id}/permissions','PUT',1),
('SYS_PERMISSION_READ','查看权限字典','API','/api/v1/system/permissions','GET',1),
('SYS_OPERATION_LOG_READ','查看操作日志','API','/api/v1/system/operation-logs','GET',1)
ON DUPLICATE KEY UPDATE permission_name=VALUES(permission_name),status=VALUES(status);

INSERT IGNORE INTO sys_role_permission(role_id,permission_id,created_at)
SELECT r.id,p.id,NOW(3) FROM sys_role r JOIN sys_permission p ON p.status=1
WHERE r.role_code='SUPER_ADMIN';
