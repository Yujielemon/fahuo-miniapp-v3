-- V55: share refunds become a first-class refund channel.
-- Aftersale refunds for share-prepaid orders route back through
-- share_payment_refund (never a fabricated payment_transaction row), so
-- refunds need a type for finance classification plus the retry/manual/
-- superseded state machine the normal refund table already has.
-- Cash reporting also needs to tell real WeChat money from mock payments.

ALTER TABLE share_payment_transaction
    ADD COLUMN payment_channel VARCHAR(24) NOT NULL DEFAULT 'WECHAT'
        COMMENT 'WECHAT真实微信 MOCK测试模拟' AFTER currency;
UPDATE share_payment_transaction
SET payment_channel='MOCK' WHERE transaction_id LIKE 'MOCK-%';
ALTER TABLE share_payment_transaction
    ADD CONSTRAINT ck_share_payment_channel CHECK (payment_channel IN ('WECHAT','MOCK')),
    ADD KEY idx_share_payment_success_time (merchant_id, status, success_time);

ALTER TABLE share_payment_refund
    ADD COLUMN refund_type VARCHAR(24) NOT NULL DEFAULT 'PRICE_DIFF'
        COMMENT 'PRICE_DIFF退差 REJECT驳回 PRICE_REJECTED拒绝改价 DUPLICATE重复到账 AFTERSALE售后'
        AFTER reason,
    ADD COLUMN aftersale_case_id BIGINT UNSIGNED NULL AFTER refund_type,
    ADD COLUMN operator_id BIGINT UNSIGNED NULL AFTER aftersale_case_id,
    ADD COLUMN idempotency_key VARCHAR(64) NULL AFTER operator_id,
    ADD COLUMN retry_count INT NOT NULL DEFAULT 0 AFTER idempotency_key,
    ADD COLUMN manual_required TINYINT NOT NULL DEFAULT 0 AFTER retry_count,
    ADD COLUMN superseded TINYINT NOT NULL DEFAULT 0 AFTER manual_required;
UPDATE share_payment_refund SET refund_type='REJECT' WHERE reason='审核驳回全额退款';
UPDATE share_payment_refund SET refund_type='PRICE_REJECTED' WHERE reason='消费者拒绝改价全额退款';
UPDATE share_payment_refund SET refund_type='DUPLICATE'
 WHERE reason='订单状态变化或重复到账，原路退回';
ALTER TABLE share_payment_refund
    ADD CONSTRAINT ck_share_refund_type CHECK (
        refund_type IN ('PRICE_DIFF','REJECT','PRICE_REJECTED','DUPLICATE','AFTERSALE')),
    ADD UNIQUE KEY uk_share_refund_idempotency (merchant_id, idempotency_key),
    ADD KEY idx_share_refund_retry (status, superseded, manual_required, updated_at, id),
    ADD KEY idx_share_refund_aftersale (merchant_id, aftersale_case_id),
    ADD KEY idx_share_refund_created (merchant_id, status, created_at),
    ADD CONSTRAINT fk_share_refund_aftersale
        FOREIGN KEY (aftersale_case_id) REFERENCES aftersale_case (id);

ALTER TABLE aftersale_case
    ADD COLUMN refund_channel VARCHAR(16) NULL
        COMMENT 'PAYMENT普通支付 SHARE分享预付' AFTER refund_no,
    ADD CONSTRAINT ck_aftersale_refund_channel CHECK (
        refund_channel IS NULL OR refund_channel IN ('PAYMENT','SHARE'));
UPDATE aftersale_case SET refund_channel='PAYMENT' WHERE refund_no IS NOT NULL;
