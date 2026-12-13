-- V38: the legacy warehouse_id stays a compatibility/primary-warehouse field.
-- Actual inventory ownership always comes from sales_order_item_reservation.
-- Existing single-warehouse orders remain SINGLE; no historical rewrites.
ALTER TABLE sales_order
    ADD COLUMN fulfillment_mode VARCHAR(16) NOT NULL DEFAULT 'SINGLE' AFTER warehouse_id,
    ADD CONSTRAINT ck_sales_order_fulfillment_mode CHECK(fulfillment_mode IN ('SINGLE','MULTI'));
