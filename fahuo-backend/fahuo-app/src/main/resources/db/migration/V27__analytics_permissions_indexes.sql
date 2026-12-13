ALTER TABLE sales_order ADD KEY idx_analytics_paid(merchant_id,paid_at,id);
ALTER TABLE payment_transaction ADD KEY idx_analytics_success(merchant_id,status,success_time);
ALTER TABLE shipping_task ADD KEY idx_analytics_shipped(merchant_id,status,shipped_at);
ALTER TABLE purchase_movement ADD KEY idx_analytics_purchase_review(merchant_id,status,reviewed_at);
INSERT INTO sys_permission(permission_code,permission_name,permission_type,resource_path,http_method,status) VALUES
 ('ANALYTICS_READ','查看经营分析','API','/api/v1/admin/analytics','GET',1),
 ('ANALYTICS_EXPORT','导出经营分析','API','/api/v1/admin/analytics/export','GET',1);
INSERT IGNORE INTO sys_role_permission(role_id,permission_id)
SELECT r.id,p.id FROM sys_role r JOIN sys_permission p ON p.permission_code IN ('ANALYTICS_READ','ANALYTICS_EXPORT') WHERE r.role_code='SUPER_ADMIN' AND p.status=1;
