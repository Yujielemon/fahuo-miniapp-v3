-- V52: share-card ordering becomes pay-first, review-second.
--
-- Consumer submits (amount entered by the consumer) -> PENDING_PAYMENT ->
-- pays amount_input via WeChat -> PENDING_REVIEW (merchant review queue,
-- paid orders only) -> review fixes SKU + amount + freight:
--   total == paid  -> convert to a PAID sales order, share order PAID
--   total <  paid  -> convert PAID + refund the difference
--   total >  paid  -> PRICE_CONFIRMING; consumer confirms and pays the
--                     difference, then conversion happens
--   reject         -> REJECTED + refund everything paid
-- APPROVED stays in the status list only for legacy rows converted before
-- this migration (awaiting payment on the sales order).
--
-- Share prepayments cannot live in payment_transaction (its order_id FK
-- requires a sales_order, which does not exist until review conversion),
-- so they get their own attempt/refund tables mirroring its shape. The
-- sales-order payment chain (incl. PAYMENT_REVIEW) is untouched.

ALTER TABLE share_order
    ADD COLUMN paid_amount DECIMAL(12,2) NULL
        COMMENT '已实付金额（预付+补差），待审核单必有' AFTER freight,
    ADD COLUMN paid_at DATETIME(3) NULL COMMENT '首笔预付成功时间' AFTER paid_amount,
    ADD COLUMN price_confirmed_at DATETIME(3) NULL
        COMMENT '消费者确认改价时间，确认后才可补差付款' AFTER paid_at;

ALTER TABLE share_order DROP CONSTRAINT ck_share_order_status;
ALTER TABLE share_order
    ADD CONSTRAINT ck_share_order_status CHECK (status IN (
        'PENDING_PAYMENT','PENDING_REVIEW','PRICE_CONFIRMING','APPROVED','PAID',
        'REJECTED','EXPIRED','CANCELLED'));

-- Legacy unpaid orders sitting in the review queue move to PENDING_PAYMENT
-- with a fresh 24h window to pay; only paid orders may enter review now.
INSERT INTO share_order_log
    (merchant_id, share_order_id, share_link_id, customer_id, actor_type, actor_id, action, detail)
SELECT merchant_id, id, share_link_id, customer_id, 'SYSTEM', NULL,
       'MIGRATED_PENDING_PAYMENT',
       '流程改为先付款后审核：存量待审核未付款单转待付款，24小时内付款后进入待审核'
FROM share_order
WHERE status='PENDING_REVIEW' AND sales_order_id IS NULL AND paid_amount IS NULL;

UPDATE share_order
SET status='PENDING_PAYMENT',
    payment_deadline_at=DATE_ADD(NOW(3), INTERVAL 24 HOUR),
    updated_at=NOW(3)
WHERE status='PENDING_REVIEW' AND sales_order_id IS NULL AND paid_amount IS NULL;

CREATE TABLE share_payment_transaction (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    merchant_id BIGINT UNSIGNED NOT NULL,
    share_order_id BIGINT UNSIGNED NOT NULL,
    customer_id BIGINT UNSIGNED NOT NULL,
    purpose VARCHAR(16) NOT NULL COMMENT 'INITIAL预付 PRICE_DIFF改价补差',
    attempt_no INT NOT NULL,
    out_trade_no VARCHAR(32) NOT NULL,
    prepay_id VARCHAR(128) NULL,
    request_payment_payload JSON NULL,
    transaction_id VARCHAR(64) NULL,
    amount DECIMAL(12,2) NOT NULL,
    currency CHAR(3) NOT NULL DEFAULT 'CNY',
    status VARCHAR(24) NOT NULL DEFAULT 'CREATING'
        COMMENT 'CREATING/PREPAY/UNKNOWN/SUCCESS/CLOSED/FAILED',
    success_time DATETIME(3) NULL,
    closed_at DATETIME(3) NULL,
    failure_code VARCHAR(64) NULL,
    failure_message VARCHAR(255) NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3)
        ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_share_payment_out_trade_no (out_trade_no),
    UNIQUE KEY uk_share_payment_attempt (merchant_id, share_order_id, attempt_no),
    UNIQUE KEY uk_share_payment_transaction_id (merchant_id, transaction_id),
    KEY idx_share_payment_order_status (merchant_id, share_order_id, status, attempt_no),
    CONSTRAINT fk_share_payment_merchant
        FOREIGN KEY (merchant_id) REFERENCES sys_merchant (id),
    CONSTRAINT fk_share_payment_order
        FOREIGN KEY (merchant_id, share_order_id) REFERENCES share_order (merchant_id, id),
    CONSTRAINT fk_share_payment_customer
        FOREIGN KEY (merchant_id, customer_id) REFERENCES customer (merchant_id, id),
    CONSTRAINT ck_share_payment_amount CHECK (amount > 0),
    CONSTRAINT ck_share_payment_attempt CHECK (attempt_no > 0),
    CONSTRAINT ck_share_payment_purpose CHECK (purpose IN ('INITIAL','PRICE_DIFF')),
    CONSTRAINT ck_share_payment_status CHECK (
        status IN ('CREATING','PREPAY','UNKNOWN','SUCCESS','CLOSED','FAILED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci
  COMMENT='分享单预付/补差支付尝试记录';

CREATE TABLE share_payment_refund (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    merchant_id BIGINT UNSIGNED NOT NULL,
    share_order_id BIGINT UNSIGNED NOT NULL,
    share_payment_id BIGINT UNSIGNED NOT NULL COMMENT '原支付尝试，退款回原交易',
    out_refund_no VARCHAR(32) NOT NULL,
    refund_id VARCHAR(64) NULL,
    amount DECIMAL(12,2) NOT NULL,
    reason VARCHAR(80) NOT NULL,
    status VARCHAR(24) NOT NULL DEFAULT 'PENDING'
        COMMENT 'PENDING待执行 PROCESSING已提交微信 SUCCESS到账 CLOSED关闭 ABNORMAL异常待人工',
    failure_message VARCHAR(255) NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3)
        ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_share_refund_no (out_refund_no),
    KEY idx_share_refund_order (merchant_id, share_order_id, status),
    KEY idx_share_refund_reconcile (status, updated_at, id),
    CONSTRAINT fk_share_refund_merchant
        FOREIGN KEY (merchant_id) REFERENCES sys_merchant (id),
    CONSTRAINT fk_share_refund_order
        FOREIGN KEY (merchant_id, share_order_id) REFERENCES share_order (merchant_id, id),
    CONSTRAINT fk_share_refund_payment
        FOREIGN KEY (share_payment_id) REFERENCES share_payment_transaction (id),
    CONSTRAINT ck_share_refund_amount CHECK (amount > 0),
    CONSTRAINT ck_share_refund_status CHECK (
        status IN ('PENDING','PROCESSING','SUCCESS','CLOSED','ABNORMAL'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci
  COMMENT='分享单退款（审核驳回/改价下调差额/拒绝改价全额）';
