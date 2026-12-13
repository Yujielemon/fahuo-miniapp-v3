-- V39: auditable warehouse-level fulfillment preparation for multi-warehouse orders.
-- The existing shipping_task remains the single-warehouse compatibility path.
ALTER TABLE order_fulfillment
    ADD COLUMN started_by BIGINT UNSIGNED NULL AFTER status,
    ADD COLUMN started_at DATETIME(3) NULL AFTER started_by,
    ADD COLUMN packed_by BIGINT UNSIGNED NULL AFTER started_at,
    ADD COLUMN packed_at DATETIME(3) NULL AFTER packed_by,
    ADD KEY idx_order_fulfillment_created(merchant_id,created_at,id);

CREATE TABLE order_fulfillment_event (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    merchant_id BIGINT UNSIGNED NOT NULL,
    fulfillment_id BIGINT UNSIGNED NOT NULL,
    order_id BIGINT UNSIGNED NOT NULL,
    warehouse_id BIGINT UNSIGNED NOT NULL,
    operator_id BIGINT UNSIGNED NULL,
    actor_type VARCHAR(16) NOT NULL,
    action VARCHAR(24) NOT NULL,
    note VARCHAR(255) NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY(id),
    KEY idx_order_fulfillment_event(merchant_id,fulfillment_id,id),
    CONSTRAINT fk_order_fulfillment_event_task
        FOREIGN KEY(merchant_id,fulfillment_id,order_id,warehouse_id)
        REFERENCES order_fulfillment(merchant_id,id,order_id,warehouse_id),
    CONSTRAINT ck_order_fulfillment_event_actor
        CHECK((actor_type='SYSTEM' AND operator_id IS NULL) OR (actor_type='STAFF' AND operator_id IS NOT NULL)),
    CONSTRAINT ck_order_fulfillment_event_action
        CHECK(action IN ('AUTO_CREATE','START_PICKING','PACK','CANCEL_REFUND'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='仓库履约任务操作审计';
