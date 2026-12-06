CREATE TABLE sys_merchant (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    merchant_code VARCHAR(32) NOT NULL,
    merchant_name VARCHAR(128) NOT NULL,
    status TINYINT NOT NULL DEFAULT 1 COMMENT '1启用 0禁用',
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_sys_merchant_code (merchant_code),
    KEY idx_sys_merchant_status (status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='商家主体';

CREATE TABLE sys_staff (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    merchant_id BIGINT UNSIGNED NOT NULL,
    username VARCHAR(32) NOT NULL,
    password_hash VARCHAR(100) NOT NULL,
    display_name VARCHAR(64) NOT NULL,
    phone VARCHAR(20) NULL,
    email VARCHAR(128) NULL,
    status TINYINT NOT NULL DEFAULT 1 COMMENT '1启用 0禁用',
    failed_login_count INT NOT NULL DEFAULT 0,
    locked_until DATETIME(3) NULL,
    last_login_at DATETIME(3) NULL,
    password_changed_at DATETIME(3) NULL,
    deleted TINYINT NOT NULL DEFAULT 0,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_sys_staff_merchant_username (merchant_id, username),
    KEY idx_sys_staff_merchant_status (merchant_id, status),
    CONSTRAINT fk_sys_staff_merchant FOREIGN KEY (merchant_id) REFERENCES sys_merchant (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='商家员工账号';

CREATE TABLE sys_role (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    merchant_id BIGINT UNSIGNED NOT NULL,
    role_code VARCHAR(48) NOT NULL,
    role_name VARCHAR(64) NOT NULL,
    status TINYINT NOT NULL DEFAULT 1,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_sys_role_merchant_code (merchant_id, role_code),
    CONSTRAINT fk_sys_role_merchant FOREIGN KEY (merchant_id) REFERENCES sys_merchant (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='角色';

CREATE TABLE sys_permission (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    permission_code VARCHAR(80) NOT NULL,
    permission_name VARCHAR(100) NOT NULL,
    permission_type VARCHAR(20) NOT NULL DEFAULT 'API',
    resource_path VARCHAR(255) NULL,
    http_method VARCHAR(12) NULL,
    status TINYINT NOT NULL DEFAULT 1,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_sys_permission_code (permission_code)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='权限字典';

CREATE TABLE sys_staff_role (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    staff_id BIGINT UNSIGNED NOT NULL,
    role_id BIGINT UNSIGNED NOT NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_sys_staff_role (staff_id, role_id),
    CONSTRAINT fk_sys_staff_role_staff FOREIGN KEY (staff_id) REFERENCES sys_staff (id),
    CONSTRAINT fk_sys_staff_role_role FOREIGN KEY (role_id) REFERENCES sys_role (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='员工角色关联';

CREATE TABLE sys_role_permission (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    role_id BIGINT UNSIGNED NOT NULL,
    permission_id BIGINT UNSIGNED NOT NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_sys_role_permission (role_id, permission_id),
    CONSTRAINT fk_sys_role_permission_role FOREIGN KEY (role_id) REFERENCES sys_role (id),
    CONSTRAINT fk_sys_role_permission_permission FOREIGN KEY (permission_id) REFERENCES sys_permission (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='角色权限关联';

CREATE TABLE sys_refresh_token (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    staff_id BIGINT UNSIGNED NOT NULL,
    merchant_id BIGINT UNSIGNED NOT NULL,
    token_hash CHAR(64) NOT NULL,
    family_id CHAR(36) NOT NULL,
    expires_at DATETIME(3) NOT NULL,
    revoked_at DATETIME(3) NULL,
    replaced_by_hash CHAR(64) NULL,
    ip_address VARCHAR(45) NULL,
    user_agent VARCHAR(512) NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_sys_refresh_token_hash (token_hash),
    KEY idx_sys_refresh_staff (staff_id, merchant_id),
    KEY idx_sys_refresh_family (family_id),
    KEY idx_sys_refresh_expiry (expires_at),
    CONSTRAINT fk_sys_refresh_staff FOREIGN KEY (staff_id) REFERENCES sys_staff (id),
    CONSTRAINT fk_sys_refresh_merchant FOREIGN KEY (merchant_id) REFERENCES sys_merchant (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='刷新令牌记录';

CREATE TABLE sys_login_log (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    merchant_id BIGINT UNSIGNED NULL,
    staff_id BIGINT UNSIGNED NULL,
    login_identifier VARCHAR(64) NOT NULL,
    login_type VARCHAR(24) NOT NULL,
    success TINYINT NOT NULL,
    failure_reason VARCHAR(64) NULL,
    ip_address VARCHAR(45) NULL,
    user_agent VARCHAR(512) NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    KEY idx_sys_login_staff_time (staff_id, created_at),
    KEY idx_sys_login_merchant_time (merchant_id, created_at),
    KEY idx_sys_login_identifier_time (login_identifier, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='登录审计日志';

INSERT INTO sys_permission (permission_code, permission_name, permission_type, resource_path, http_method)
VALUES
('SYS_STAFF_READ', '查看员工', 'API', '/api/v1/system/staff', 'GET'),
('SYS_STAFF_CREATE', '创建员工', 'API', '/api/v1/system/staff', 'POST'),
('SYS_STAFF_UPDATE', '修改员工状态', 'API', '/api/v1/system/staff/{staffId}/status', 'PATCH'),
('SYS_ROLE_READ', '查看角色', 'API', '/api/v1/system/roles', 'GET'),
('SYS_ROLE_MANAGE', '管理角色', 'API', '/api/v1/system/roles', 'POST'),
('SYS_MERCHANT_READ', '查看商家主体', 'API', '/api/v1/system/merchant', 'GET'),
('SYS_MERCHANT_UPDATE', '修改商家主体', 'API', '/api/v1/system/merchant', 'PUT');
