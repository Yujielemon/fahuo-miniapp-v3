-- V6 A (Issue #101 V6-02/22): traceable manual-review records for system
-- return events (refusal / intercept) that must not auto-create a
-- whole-order RETURN_REFUND case: historical refund occupation whose
-- shipping-fee composition is undecided, another type of active case,
-- funding conflicts, or an order state that no longer fits case creation.
-- The return event is never dropped and no active case key is cleared;
-- staff work the PENDING rows (dashboard notice) and mark them DONE after
-- manual refund / restock handling. One row per (order, source, reason):
-- callback redelivery refreshes detail/updated_at instead of duplicating.
CREATE TABLE aftersale_manual_review (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    merchant_id BIGINT UNSIGNED NOT NULL,
    order_id BIGINT UNSIGNED NOT NULL,
    source VARCHAR(16) NOT NULL COMMENT 'REFUSAL拒收 INTERCEPT拦截',
    reason_code VARCHAR(48) NOT NULL,
    detail VARCHAR(500) NOT NULL,
    return_carrier VARCHAR(24) NULL,
    return_tracking VARCHAR(64) NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'PENDING' COMMENT 'PENDING待人工核实 DONE已人工处理',
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    resolved_at DATETIME(3) NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_aftersale_manual_review (merchant_id, order_id, source, reason_code),
    KEY idx_aftersale_manual_review_pending (merchant_id, status, id),
    CONSTRAINT fk_aftersale_manual_review_order
        FOREIGN KEY (merchant_id, order_id) REFERENCES sales_order (merchant_id, id),
    CONSTRAINT ck_aftersale_manual_review_source CHECK (source IN ('REFUSAL', 'INTERCEPT')),
    CONSTRAINT ck_aftersale_manual_review_status CHECK (status IN ('PENDING', 'DONE'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
