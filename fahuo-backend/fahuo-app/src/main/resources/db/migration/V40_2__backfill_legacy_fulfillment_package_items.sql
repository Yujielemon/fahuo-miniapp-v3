-- V40.2: restore historical packed parcel contents from the immutable
-- DEDUCTED reservation allocation. Duplicate-key updates make this backfill
-- replay-safe if the migration process is restarted after this statement commits.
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
