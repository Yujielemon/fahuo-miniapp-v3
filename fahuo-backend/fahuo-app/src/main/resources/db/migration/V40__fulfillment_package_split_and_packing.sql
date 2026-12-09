-- V40: split one warehouse fulfillment task into independently packed parcels.
-- Existing V39 tasks already marked PACKED are preserved as one legacy parcel.
ALTER TABLE logistics_package
    ADD COLUMN request_key VARCHAR(64) NULL AFTER package_no,
    ADD UNIQUE KEY uk_logistics_package_request(merchant_id,fulfillment_id,request_key),
    ADD COLUMN packed_by BIGINT UNSIGNED NULL AFTER weight_kg,
    ADD COLUMN packed_at DATETIME(3) NULL AFTER packed_by,
    ADD COLUMN cancelled_by BIGINT UNSIGNED NULL AFTER packed_at,
    ADD COLUMN cancelled_at DATETIME(3) NULL AFTER cancelled_by;

ALTER TABLE order_fulfillment_event
    DROP CHECK ck_order_fulfillment_event_action,
    ADD CONSTRAINT ck_order_fulfillment_event_action
        CHECK(action IN (
            'AUTO_CREATE','START_PICKING','PACK','CANCEL_REFUND',
            'PACKAGE_CREATE','PACKAGE_UPDATE','PACKAGE_PACK','PACKAGE_CANCEL'
        ));

-- Give pre-existing V37/V39 packages deterministic request keys before
-- enforcing the V40 idempotency key constraint.
UPDATE logistics_package SET request_key=CONCAT('legacy-',id) WHERE request_key IS NULL;
ALTER TABLE logistics_package MODIFY COLUMN request_key VARCHAR(64) NOT NULL;
