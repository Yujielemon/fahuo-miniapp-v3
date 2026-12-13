-- V55: inventory_txn audit columns. New rows carry operator and
-- before/after balances; historical rows stay NULL (no backfill,
-- the original operator/balances cannot be reconstructed reliably).
ALTER TABLE inventory_txn
    ADD COLUMN operator_type VARCHAR(16) NULL COMMENT 'STAFF/CUSTOMER/SYSTEM',
    ADD COLUMN operator_id BIGINT UNSIGNED NULL COMMENT 'staff/customer id, NULL for SYSTEM',
    ADD COLUMN on_hand_before BIGINT NULL,
    ADD COLUMN on_hand_after BIGINT NULL,
    ADD COLUMN reserved_before BIGINT NULL,
    ADD COLUMN reserved_after BIGINT NULL,
    ADD CONSTRAINT ck_inventory_txn_operator_type
        CHECK (operator_type IS NULL OR operator_type IN ('STAFF', 'CUSTOMER', 'SYSTEM')),
    ADD CONSTRAINT ck_inventory_txn_balances
        CHECK (
            (on_hand_before IS NULL OR on_hand_before >= 0)
            AND (on_hand_after IS NULL OR on_hand_after >= 0)
            AND (reserved_before IS NULL OR reserved_before >= 0)
            AND (reserved_after IS NULL OR reserved_after >= 0)
        );
