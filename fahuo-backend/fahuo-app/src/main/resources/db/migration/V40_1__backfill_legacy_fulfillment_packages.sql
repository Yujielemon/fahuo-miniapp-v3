-- V40.1: backfill one historical packed parcel for each pre-V40 packed task.
-- Kept separate from the schema migration so Flyway can resume data backfill
-- independently after a process interruption. The NOT EXISTS guard makes this
-- statement safe to execute again after the package row has committed.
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
