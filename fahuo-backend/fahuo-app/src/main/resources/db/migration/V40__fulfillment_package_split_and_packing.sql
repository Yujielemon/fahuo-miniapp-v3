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

-- Preserve already completed V39 warehouse tasks. They become one historical
-- packed parcel containing the complete warehouse allocation.
-- NOT EXISTS makes the package insert safe to replay if execution resumes
-- after this statement committed but before the following item backfill.
INSERT INTO logistics_package
    (merchant_id,fulfillment_id,order_id,warehouse_id,package_no,request_key,status,selection_mode,
     weight_kg,packed_by,packed_at,created_at,updated_at)
SELECT f.merchant_id,f.id,f.order_id,f.warehouse_id,CONCAT('LEGACY-',f.id),CONCAT('legacy-task-',f.id),'PACKED','AUTO',
       NULL,f.packed_by,COALESCE(f.packed_at,f.updated_at),f.created_at,f.updated_at
FROM order_fulfillment f
WHERE f.status='PACKED'
  AND NOT EXISTS (
      SELECT 1 FROM logistics_package p
      WHERE p.merchant_id=f.merchant_id AND p.fulfillment_id=f.id
  );

-- The source reservation is immutable historical evidence. On replay, update
-- the same package-item key to its source quantity instead of duplicating it.
INSERT INTO logistics_package_item
    (merchant_id,fulfillment_id,package_id,order_item_id,quantity)
SELECT fi.merchant_id,fi.fulfillment_id,p.id,fi.order_item_id,SUM(r.quantity)
FROM order_fulfillment_item fi
JOIN logistics_package p
  ON p.merchant_id=fi.merchant_id
 AND p.fulfillment_id=fi.fulfillment_id
 AND p.package_no=CONCAT('LEGACY-',fi.fulfillment_id)
JOIN sales_order_item_reservation r
  ON r.merchant_id=fi.merchant_id
 AND r.order_id=fi.order_id
 AND r.warehouse_id=fi.warehouse_id
 AND r.order_item_id=fi.order_item_id
 AND r.status='DEDUCTED'
GROUP BY fi.merchant_id,fi.fulfillment_id,p.id,fi.order_item_id
ON DUPLICATE KEY UPDATE quantity=VALUES(quantity);
