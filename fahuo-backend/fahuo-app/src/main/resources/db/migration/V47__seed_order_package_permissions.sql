-- Seed permissions that existed only as @PreAuthorize codes, and widen the
-- package-level logistics permissions beyond SUPER_ADMIN.
--
-- ORDER_WAREHOUSE_ASSIGN / ORDER_FULFILLMENT_REPAIR were referenced by
-- AdminOrderController but never inserted into sys_permission, so no role
-- (not even SUPER_ADMIN on an existing database) could ever hold them and
-- both endpoints were unreachable. The four LOGISTICS_PACKAGE_* codes were
-- seeded in V42 but granted only to SUPER_ADMIN.
--
-- Grants:
--   ORDER_WAREHOUSE_ASSIGN    SUPER_ADMIN, ORDER_MANAGER, WAREHOUSE_MANAGER
--   ORDER_FULFILLMENT_REPAIR  SUPER_ADMIN, ORDER_MANAGER (repair is an
--                             order-operations action, not warehouse work)
--   LOGISTICS_PACKAGE_*       SUPER_ADMIN, WAREHOUSE_MANAGER, plus any role
--                             already holding the equivalent single-shipment
--                             permission (LOGISTICS_LABEL_CREATE / _CANCEL /
--                             _PRINT, SHIPPING_CONFIRM), so existing custom
--                             shipping roles keep parity on package orders.
-- Fresh installs: roles do not exist yet when Flyway runs; AuthBootstrapRunner
-- grants SUPER_ADMIN every enabled permission, and the other seeded roles
-- start empty by design. This migration therefore matters for existing DBs.
-- Idempotent: ON DUPLICATE KEY UPDATE + INSERT IGNORE throughout.

INSERT INTO sys_permission(permission_code,permission_name,permission_type,resource_path,http_method,status)
VALUES
('ORDER_WAREHOUSE_ASSIGN','指定订单发货仓库','API','/api/v1/admin/orders/{no}/assign-warehouse','POST',1),
('ORDER_FULFILLMENT_REPAIR','修复订单履约任务','API','/api/v1/admin/orders/{no}/regenerate-fulfillment-tasks','POST',1)
ON DUPLICATE KEY UPDATE permission_name=VALUES(permission_name),
    resource_path=VALUES(resource_path),http_method=VALUES(http_method),status=VALUES(status);

INSERT IGNORE INTO sys_role_permission(role_id,permission_id)
SELECT r.id,p.id FROM sys_role r JOIN sys_permission p
  ON p.permission_code='ORDER_WAREHOUSE_ASSIGN'
WHERE r.role_code IN ('SUPER_ADMIN','ORDER_MANAGER','WAREHOUSE_MANAGER') AND p.status=1 AND r.status=1;

INSERT IGNORE INTO sys_role_permission(role_id,permission_id)
SELECT r.id,p.id FROM sys_role r JOIN sys_permission p
  ON p.permission_code='ORDER_FULFILLMENT_REPAIR'
WHERE r.role_code IN ('SUPER_ADMIN','ORDER_MANAGER') AND p.status=1 AND r.status=1;

INSERT IGNORE INTO sys_role_permission(role_id,permission_id)
SELECT r.id,p.id FROM sys_role r JOIN sys_permission p
  ON p.permission_code IN (
    'LOGISTICS_PACKAGE_LABEL_CREATE','LOGISTICS_PACKAGE_LABEL_CANCEL',
    'LOGISTICS_PACKAGE_LABEL_PRINT','LOGISTICS_PACKAGE_SHIP')
WHERE r.role_code IN ('SUPER_ADMIN','WAREHOUSE_MANAGER') AND p.status=1 AND r.status=1;

-- Parity for custom roles already trusted with the single-shipment action.
INSERT IGNORE INTO sys_role_permission(role_id,permission_id)
SELECT held.role_id,p.id
FROM sys_role_permission held
JOIN sys_permission equivalent ON equivalent.id=held.permission_id
JOIN sys_permission p ON p.permission_code=CASE equivalent.permission_code
    WHEN 'LOGISTICS_LABEL_CREATE' THEN 'LOGISTICS_PACKAGE_LABEL_CREATE'
    WHEN 'LOGISTICS_LABEL_CANCEL' THEN 'LOGISTICS_PACKAGE_LABEL_CANCEL'
    WHEN 'LOGISTICS_LABEL_PRINT' THEN 'LOGISTICS_PACKAGE_LABEL_PRINT'
    WHEN 'SHIPPING_CONFIRM' THEN 'LOGISTICS_PACKAGE_SHIP'
END
WHERE equivalent.permission_code IN (
    'LOGISTICS_LABEL_CREATE','LOGISTICS_LABEL_CANCEL',
    'LOGISTICS_LABEL_PRINT','SHIPPING_CONFIRM')
  AND p.status=1;
