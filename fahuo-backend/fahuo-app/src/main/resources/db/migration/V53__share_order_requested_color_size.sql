-- V53: consumer-entered colour/size on share orders.
-- The share landing page intentionally hides the SKU catalogue, so the
-- consumer states the wanted colour/size as free text; customer service
-- matches it to a real SKU at review time. Nullable for pre-V53 rows.
ALTER TABLE share_order
    ADD COLUMN requested_color VARCHAR(64) NULL COMMENT '消费者填写颜色' AFTER quantity,
    ADD COLUMN requested_size VARCHAR(64) NULL COMMENT '消费者填写尺码' AFTER requested_color;
