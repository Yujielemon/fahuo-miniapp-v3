-- V4 may run before AuthBootstrapRunner creates the initial roles.
-- Re-apply the product permission grants after V4 for already initialized databases.
INSERT IGNORE INTO sys_role_permission (role_id, permission_id, created_at)
SELECT r.id, p.id, NOW(3)
FROM sys_role r
INNER JOIN sys_permission p
    ON p.permission_code IN (
        'PRODUCT_READ',
        'PRODUCT_CREATE',
        'PRODUCT_UPDATE',
        'PRODUCT_PUBLISH',
        'PRODUCT_SKU_MANAGE',
        'PRODUCT_CATEGORY_MANAGE'
    )
WHERE r.role_code IN ('SUPER_ADMIN', 'PRODUCT_MANAGER')
  AND p.status = 1;
