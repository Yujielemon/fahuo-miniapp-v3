-- V50: share-card ordering (unpriced products, consumer-entered amount,
-- back-office review) plus Qianniu order export / tracking-number backfill.
--
-- Design: docs 分享卡片下单与订单导出设计方案 (2026-12-16), Q1-Q11 approved
-- defaults. A share_order is an independent document; only after review
-- (SKU chosen, amount/freight fixed) does it become a normal sales_order
-- that enters the existing payment/fulfilment chain.
--
-- All foreign-key columns are BIGINT UNSIGNED, matching the referenced
-- tables (merchant/product/customer/sales_order/sys_staff), following the
-- composite (merchant_id, id) unique keys used since V3/V11.

-- ---------------------------------------------------------------------------
-- Product visibility: SHARE_ONLY products never appear in the consumer
-- catalog/search/detail/cart; they are reachable only through a share link.
-- ---------------------------------------------------------------------------
ALTER TABLE product
    ADD COLUMN visibility VARCHAR(16) NOT NULL DEFAULT 'PUBLIC'
        COMMENT 'PUBLIC公开 SHARE_ONLY仅分享卡片可见' AFTER status,
    ADD CONSTRAINT ck_product_visibility CHECK (visibility IN ('PUBLIC','SHARE_ONLY'));

-- ---------------------------------------------------------------------------
-- Temporary customer numbers. customer_no has existed since V33 and is
-- allocated at first WeChat login from customer_no_sequence; code_status is
-- its lifecycle: TEMPORARY until the first successful payment formalises it
-- (FORMAL, number unchanged), VOIDED when a share order ends
-- rejected/expired/cancelled with no paid order (number is never reissued;
-- a returning customer is allocated a fresh number from the same sequence).
-- Existing customers with a paid order are formalised retroactively; the
-- rest start TEMPORARY but are only ever voided through the share-order
-- lifecycle / daily cleanup, never merely for being unpaid.
-- ---------------------------------------------------------------------------
ALTER TABLE customer
    ADD COLUMN code_status VARCHAR(16) NOT NULL DEFAULT 'TEMPORARY'
        COMMENT 'TEMPORARY临时 FORMAL正式 VOIDED已作废' AFTER customer_no,
    ADD COLUMN code_assigned_at DATETIME(3) NULL,
    ADD COLUMN code_formalized_at DATETIME(3) NULL,
    ADD COLUMN code_voided_at DATETIME(3) NULL,
    ADD COLUMN previous_customer_no VARCHAR(24) NULL
        COMMENT '作废后重新分配前的旧编号，仅审计追溯',
    ADD KEY idx_customer_merchant_code_status (merchant_id, code_status, id),
    ADD CONSTRAINT ck_customer_code_status
        CHECK (code_status IN ('TEMPORARY','FORMAL','VOIDED'));

UPDATE customer c
SET c.code_assigned_at = c.created_at
WHERE c.code_assigned_at IS NULL;

UPDATE customer c
JOIN (
    SELECT merchant_id, customer_id, MIN(paid_at) AS first_paid_at
    FROM sales_order
    WHERE payment_status = 'PAID' AND paid_at IS NOT NULL
    GROUP BY merchant_id, customer_id
) p ON p.merchant_id = c.merchant_id AND p.customer_id = c.id
SET c.code_status = 'FORMAL',
    c.code_formalized_at = p.first_paid_at;

-- Order origin, for the export pool source filter (normal vs share).
ALTER TABLE sales_order
    ADD COLUMN source VARCHAR(16) NOT NULL DEFAULT 'NORMAL'
        COMMENT 'NORMAL普通下单 SHARE分享卡片审核转单' AFTER fulfillment_status,
    ADD CONSTRAINT ck_sales_order_source CHECK (source IN ('NORMAL','SHARE'));

-- ---------------------------------------------------------------------------
-- Share links (cards). share_code is a 12-character unguessable code;
-- links are long-lived, can be disabled, and have no use limit (Q10).
-- ---------------------------------------------------------------------------
CREATE TABLE share_link (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    merchant_id BIGINT UNSIGNED NOT NULL,
    product_id BIGINT UNSIGNED NOT NULL,
    share_code VARCHAR(16) NOT NULL COMMENT '12位不可猜短码',
    title VARCHAR(128) NULL COMMENT '卡片标题，默认商品名',
    image_url VARCHAR(512) NULL COMMENT '卡片图，默认商品封面',
    status VARCHAR(16) NOT NULL DEFAULT 'ENABLED' COMMENT 'ENABLED启用 DISABLED停用',
    expire_at DATETIME(3) NULL COMMENT '为空长期有效',
    created_by BIGINT UNSIGNED NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_share_link_code (share_code),
    UNIQUE KEY uk_share_link_merchant_id (merchant_id, id),
    KEY idx_share_link_merchant_product (merchant_id, product_id, status, id),
    CONSTRAINT fk_share_link_merchant
        FOREIGN KEY (merchant_id) REFERENCES sys_merchant (id),
    CONSTRAINT fk_share_link_product
        FOREIGN KEY (merchant_id, product_id) REFERENCES product (merchant_id, id),
    CONSTRAINT fk_share_link_creator
        FOREIGN KEY (created_by) REFERENCES sys_staff (id),
    CONSTRAINT ck_share_link_status CHECK (status IN ('ENABLED','DISABLED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci
  COMMENT='分享卡片链接';

-- ---------------------------------------------------------------------------
-- Share orders (intent / bill under review).
-- Status machine: PENDING_REVIEW -> PRICE_CONFIRMING (review raised the
-- total, waiting for the consumer) -> APPROVED (sales_order created,
-- awaiting payment) -> PAID; REJECTED / EXPIRED / CANCELLED are terminal.
-- sales_order_id is unique so one share order can never convert twice.
-- ---------------------------------------------------------------------------
CREATE TABLE share_order (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    merchant_id BIGINT UNSIGNED NOT NULL,
    share_link_id BIGINT UNSIGNED NOT NULL,
    customer_id BIGINT UNSIGNED NOT NULL,
    product_id BIGINT UNSIGNED NOT NULL COMMENT '链接绑定的真实商品，消费者不可见规格',
    sku_id BIGINT UNSIGNED NULL COMMENT '审核时选定的发货SKU，通过前必填',
    quantity INT NOT NULL DEFAULT 1,
    amount_input DECIMAL(12,2) NOT NULL COMMENT '消费者自填金额，无上下限',
    amount_approved DECIMAL(12,2) NULL COMMENT '审核定价（商品金额）',
    freight DECIMAL(12,2) NULL COMMENT '审核时确定的运费',
    remark VARCHAR(500) NULL COMMENT '消费者备注',
    review_remark VARCHAR(500) NULL COMMENT '审核备注/驳回原因，驳回时消费者可见',
    address_id BIGINT UNSIGNED NULL COMMENT '地址簿来源追踪，以address_snapshot为准',
    address_source VARCHAR(16) NOT NULL DEFAULT 'EXISTING'
        COMMENT 'EXISTING已有地址 WECHAT_IMPORT微信导入 MANUAL手输',
    address_snapshot JSON NOT NULL,
    status VARCHAR(24) NOT NULL DEFAULT 'PENDING_REVIEW',
    idempotency_key VARCHAR(64) NOT NULL,
    reviewer_id BIGINT UNSIGNED NULL,
    reviewed_at DATETIME(3) NULL,
    sales_order_id BIGINT UNSIGNED NULL,
    sales_order_no VARCHAR(32) NULL,
    payment_deadline_at DATETIME(3) NULL COMMENT '转正式订单后的付款截止（15分钟）',
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_share_order_merchant_id (merchant_id, id),
    UNIQUE KEY uk_share_order_idempotency (merchant_id, customer_id, idempotency_key),
    UNIQUE KEY uk_share_order_sales_order (sales_order_id),
    KEY idx_share_order_review_queue (merchant_id, status, created_at, id),
    KEY idx_share_order_customer_link (merchant_id, customer_id, share_link_id, status, id),
    KEY idx_share_order_customer_created (merchant_id, customer_id, created_at, id),
    CONSTRAINT fk_share_order_merchant
        FOREIGN KEY (merchant_id) REFERENCES sys_merchant (id),
    CONSTRAINT fk_share_order_link
        FOREIGN KEY (merchant_id, share_link_id) REFERENCES share_link (merchant_id, id),
    CONSTRAINT fk_share_order_customer
        FOREIGN KEY (merchant_id, customer_id) REFERENCES customer (merchant_id, id),
    CONSTRAINT fk_share_order_product
        FOREIGN KEY (merchant_id, product_id) REFERENCES product (merchant_id, id),
    CONSTRAINT fk_share_order_sku
        FOREIGN KEY (merchant_id, sku_id) REFERENCES product_sku (merchant_id, id),
    CONSTRAINT fk_share_order_address
        FOREIGN KEY (merchant_id, address_id) REFERENCES customer_address (merchant_id, id),
    CONSTRAINT fk_share_order_sales_order
        FOREIGN KEY (merchant_id, sales_order_id) REFERENCES sales_order (merchant_id, id),
    CONSTRAINT fk_share_order_reviewer
        FOREIGN KEY (reviewer_id) REFERENCES sys_staff (id),
    CONSTRAINT ck_share_order_status CHECK (status IN (
        'PENDING_REVIEW','PRICE_CONFIRMING','APPROVED','PAID',
        'REJECTED','EXPIRED','CANCELLED')),
    CONSTRAINT ck_share_order_amounts CHECK (
        amount_input > 0
        AND (amount_approved IS NULL OR amount_approved > 0)
        AND (freight IS NULL OR freight >= 0)
        AND quantity BETWEEN 1 AND 999),
    CONSTRAINT ck_share_order_address_source
        CHECK (address_source IN ('EXISTING','WECHAT_IMPORT','MANUAL'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci
  COMMENT='分享卡片意向单/待审核账单';

-- Audit trail for every share-order / link / customer-number transition.
-- sys_operation_log cannot hold these: its operator FK requires a staff row,
-- while share actions are also taken by consumers and by system hooks.
-- Staff actions are additionally written to sys_operation_log.
CREATE TABLE share_order_log (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    merchant_id BIGINT UNSIGNED NOT NULL,
    share_order_id BIGINT UNSIGNED NULL,
    share_link_id BIGINT UNSIGNED NULL,
    customer_id BIGINT UNSIGNED NULL,
    actor_type VARCHAR(16) NOT NULL COMMENT 'STAFF CUSTOMER SYSTEM',
    actor_id BIGINT UNSIGNED NULL,
    action VARCHAR(32) NOT NULL,
    detail VARCHAR(500) NULL COMMENT '含金额变更前后值',
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    KEY idx_share_order_log_order (merchant_id, share_order_id, id),
    KEY idx_share_order_log_customer (merchant_id, customer_id, id),
    CONSTRAINT fk_share_order_log_merchant
        FOREIGN KEY (merchant_id) REFERENCES sys_merchant (id),
    CONSTRAINT fk_share_order_log_order
        FOREIGN KEY (merchant_id, share_order_id) REFERENCES share_order (merchant_id, id),
    CONSTRAINT fk_share_order_log_link
        FOREIGN KEY (merchant_id, share_link_id) REFERENCES share_link (merchant_id, id),
    CONSTRAINT ck_share_order_log_actor
        CHECK (actor_type IN ('STAFF','CUSTOMER','SYSTEM'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci
  COMMENT='分享单/链接/临时编号操作日志';

-- ---------------------------------------------------------------------------
-- Order export batches (Qianniu template) and their order lines.
-- An order in any batch leaves the default export pool; re-exporting it is
-- an explicit, logged action that creates a new batch line.
-- ---------------------------------------------------------------------------
CREATE TABLE order_export_batch (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    merchant_id BIGINT UNSIGNED NOT NULL,
    batch_no VARCHAR(32) NOT NULL,
    file_format VARCHAR(8) NOT NULL COMMENT 'XLSX CSV',
    filter_date DATE NULL,
    filter_source VARCHAR(16) NULL COMMENT 'NORMAL SHARE 为空全部',
    order_count INT NOT NULL DEFAULT 0,
    reexport TINYINT NOT NULL DEFAULT 0 COMMENT '1含已导出订单的重新导出',
    created_by BIGINT UNSIGNED NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_order_export_batch_no (merchant_id, batch_no),
    UNIQUE KEY uk_order_export_batch_merchant_id (merchant_id, id),
    KEY idx_order_export_batch_merchant_created (merchant_id, created_at, id),
    CONSTRAINT fk_order_export_batch_merchant
        FOREIGN KEY (merchant_id) REFERENCES sys_merchant (id),
    CONSTRAINT fk_order_export_batch_creator
        FOREIGN KEY (created_by) REFERENCES sys_staff (id),
    CONSTRAINT ck_order_export_batch_format CHECK (file_format IN ('XLSX','CSV'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci
  COMMENT='订单导出批次（千牛模板）';

CREATE TABLE order_export_item (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    merchant_id BIGINT UNSIGNED NOT NULL,
    batch_id BIGINT UNSIGNED NOT NULL,
    sales_order_id BIGINT UNSIGNED NOT NULL,
    order_no VARCHAR(32) NOT NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_order_export_item_batch_order (batch_id, sales_order_id),
    KEY idx_order_export_item_order (merchant_id, sales_order_id, id),
    CONSTRAINT fk_order_export_item_batch
        FOREIGN KEY (merchant_id, batch_id) REFERENCES order_export_batch (merchant_id, id),
    CONSTRAINT fk_order_export_item_order
        FOREIGN KEY (merchant_id, sales_order_id) REFERENCES sales_order (merchant_id, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci
  COMMENT='订单导出批次明细，防重复导出';

-- Address provenance (design 5.1): where each address-book row came from.
ALTER TABLE customer_address
    ADD COLUMN source VARCHAR(16) NOT NULL DEFAULT 'MANUAL'
        COMMENT 'MANUAL手输 WECHAT_IMPORT微信导入' AFTER is_default,
    ADD CONSTRAINT ck_customer_address_source
        CHECK (source IN ('MANUAL','WECHAT_IMPORT'));

-- ---------------------------------------------------------------------------
-- Permissions (same idempotent seed pattern as V47). Fresh installs: roles
-- do not exist yet when Flyway runs; AuthBootstrapRunner grants SUPER_ADMIN
-- every enabled permission. Grants below matter for existing databases.
--   SHARE_LINK_MANAGE   SUPER_ADMIN, ORDER_MANAGER
--   SHARE_ORDER_REVIEW  SUPER_ADMIN, ORDER_MANAGER, FINANCE_MANAGER
--                       (review fixes the bill amount, hence finance)
--   ORDER_EXPORT        SUPER_ADMIN, ORDER_MANAGER, WAREHOUSE_MANAGER
--                       (export + tracking backfill is shipping work)
-- ---------------------------------------------------------------------------
INSERT INTO sys_permission(permission_code,permission_name,permission_type,resource_path,http_method,status)
VALUES
('SHARE_LINK_MANAGE','管理分享卡片链接','API','/api/v1/admin/share-links','POST',1),
('SHARE_ORDER_REVIEW','审核分享单','API','/api/v1/admin/share-orders/{id}/review','POST',1),
('ORDER_EXPORT','导出订单与回填单号','API','/api/v1/admin/orders/export','POST',1)
ON DUPLICATE KEY UPDATE permission_name=VALUES(permission_name),
    resource_path=VALUES(resource_path),http_method=VALUES(http_method),status=VALUES(status);

INSERT IGNORE INTO sys_role_permission(role_id,permission_id)
SELECT r.id,p.id FROM sys_role r JOIN sys_permission p
  ON p.permission_code='SHARE_LINK_MANAGE'
WHERE r.role_code IN ('SUPER_ADMIN','ORDER_MANAGER') AND p.status=1 AND r.status=1;

INSERT IGNORE INTO sys_role_permission(role_id,permission_id)
SELECT r.id,p.id FROM sys_role r JOIN sys_permission p
  ON p.permission_code='SHARE_ORDER_REVIEW'
WHERE r.role_code IN ('SUPER_ADMIN','ORDER_MANAGER','FINANCE_MANAGER')
  AND p.status=1 AND r.status=1;

INSERT IGNORE INTO sys_role_permission(role_id,permission_id)
SELECT r.id,p.id FROM sys_role r JOIN sys_permission p
  ON p.permission_code='ORDER_EXPORT'
WHERE r.role_code IN ('SUPER_ADMIN','ORDER_MANAGER','WAREHOUSE_MANAGER')
  AND p.status=1 AND r.status=1;
