-- V51 return P1 (user-confirmed rules 2026-12-12):
-- * exchange cases with price difference (多退少补, customer exclusive price
--   carried over), supplement payment tracked manually;
-- * per-SKU partial refunds recorded in aftersale_item (discount allocated
--   pro-rata by line amount, original shipping fee not refunded);
-- * WeChat refund ABNORMAL/CLOSED rebuild: old refund rows are superseded,
--   retry_count caps automatic rebuilds at 3 before manual handling;
-- * aftersale source distinguishes consumer submissions from system-created
--   cases (consumer cancel auto-refund, intercept return, refusal).
ALTER TABLE aftersale_case DROP CHECK ck_aftersale_type;
ALTER TABLE aftersale_case ADD CONSTRAINT ck_aftersale_type
    CHECK(case_type IN ('REFUND_ONLY','RETURN_REFUND','PARTIAL_REFUND','EXCHANGE'));
-- An exchange with a positive difference refunds nothing; amount is the
-- refund part only and may be 0 for EXCHANGE.
ALTER TABLE aftersale_case DROP CHECK ck_aftersale_amount;
ALTER TABLE aftersale_case ADD CONSTRAINT ck_aftersale_amount
    CHECK(amount>0 OR (case_type='EXCHANGE' AND amount>=0));
ALTER TABLE aftersale_case
    ADD COLUMN exchange_sku_id BIGINT UNSIGNED NULL AFTER amount,
    ADD COLUMN exchange_diff_amount DECIMAL(12,2) NULL AFTER exchange_sku_id,
    ADD COLUMN supplement_status VARCHAR(16) NULL AFTER exchange_diff_amount,
    ADD COLUMN source VARCHAR(16) NOT NULL DEFAULT 'CONSUMER' AFTER supplement_status;
ALTER TABLE aftersale_case ADD CONSTRAINT ck_aftersale_supplement
    CHECK(supplement_status IS NULL OR supplement_status IN ('NONE','PENDING','PAID','REFUND'));
ALTER TABLE aftersale_case ADD CONSTRAINT ck_aftersale_source
    CHECK(source IN ('CONSUMER','CANCEL','INTERCEPT','REFUSAL','SYSTEM'));
-- An APPROVED partial refund no longer occupies the single active-case slot,
-- so a later partial refund of other SKUs can be submitted; cumulative
-- SUCCESS + in-flight refunds are capped at the paid amount in the service.
ALTER TABLE aftersale_case DROP INDEX uk_aftersale_active;
ALTER TABLE aftersale_case DROP COLUMN active_order_id;
ALTER TABLE aftersale_case
    ADD COLUMN active_order_id BIGINT UNSIGNED GENERATED ALWAYS AS (
        CASE WHEN status NOT IN ('REJECTED','CANCELLED')
              AND NOT (case_type='PARTIAL_REFUND' AND status='APPROVED')
             THEN order_id ELSE NULL END) STORED,
    ADD UNIQUE KEY uk_aftersale_active(merchant_id,active_order_id);

CREATE TABLE aftersale_item (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    merchant_id BIGINT UNSIGNED NOT NULL,
    case_id BIGINT UNSIGNED NOT NULL,
    order_item_id BIGINT UNSIGNED NOT NULL,
    sku_id BIGINT UNSIGNED NOT NULL,
    quantity INT NOT NULL,
    amount DECIMAL(12,2) NOT NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY(id),
    UNIQUE KEY uk_aftersale_item_case_line(case_id,order_item_id),
    KEY idx_aftersale_item_order_line(merchant_id,order_item_id),
    CONSTRAINT fk_aftersale_item_case FOREIGN KEY(case_id) REFERENCES aftersale_case(id),
    CONSTRAINT fk_aftersale_item_order_line
        FOREIGN KEY(merchant_id,order_item_id) REFERENCES sales_order_item(merchant_id,id),
    CONSTRAINT ck_aftersale_item_qty CHECK(quantity>0),
    CONSTRAINT ck_aftersale_item_amount CHECK(amount>=0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci
  COMMENT='售后按SKU明细：部分退/换货的原订单行、数量与分摊金额';

ALTER TABLE payment_refund
    ADD COLUMN retry_count INT NOT NULL DEFAULT 0 AFTER status,
    ADD COLUMN manual_required TINYINT NOT NULL DEFAULT 0 AFTER retry_count,
    ADD COLUMN superseded TINYINT NOT NULL DEFAULT 0 AFTER manual_required;
ALTER TABLE payment_refund ADD KEY idx_refund_retry(status,superseded,manual_required,updated_at,id);
