-- V51: SKU logical delete. Mirrors product.deleted (V3): the row stays so
-- orders, inventory, purchase, aftersale and cost history keep resolving
-- the SKU; only sellable/selectable queries filter deleted=0. The unique
-- key uk_product_sku_merchant_code intentionally still spans deleted rows,
-- so a deleted SKU's code stays occupied (the API reports this explicitly).
ALTER TABLE product_sku
    ADD COLUMN deleted TINYINT NOT NULL DEFAULT 0 AFTER sort_order,
    ADD KEY idx_product_sku_product_deleted
        (merchant_id, product_id, deleted, status, sort_order, id);
