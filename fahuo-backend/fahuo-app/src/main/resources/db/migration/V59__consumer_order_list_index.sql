-- V7-020: consumer order list pages by (merchant, customer, id) and
-- category filters prefilter on order/fulfillment status. This index
-- serves both the cursor page and the status prefilter without
-- scanning the customer's whole order history.
ALTER TABLE sales_order
    ADD KEY idx_sales_order_customer_status_id (merchant_id, customer_id, order_status, fulfillment_status, id);
