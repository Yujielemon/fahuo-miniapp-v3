-- V45-3 partial return inspection closure (W05/W13, rules confirmed
-- 2026-12-12): a per-SKU PARTIAL_REFUND on a shipped/signed order is a
-- physical return, not money-only. The merchant reviews first and gives a
-- return instruction, the consumer ships the goods back at their own cost
-- (original shipping fee is never refunded), staff inspect per line, and
-- finance approval refunds the goods amount for the quantity actually
-- received and restocks only the sellable part to the original warehouse.
-- received/sellable/quarantine stay NULL until inspection; a line received
-- 0 refunds 0, and a case whose received total is 0 approves with amount 0
-- and no payment_refund row (same shape as a positive-difference EXCHANGE),
-- so the amount CHECK is widened for PARTIAL_REFUND as well.
ALTER TABLE aftersale_case DROP CHECK ck_aftersale_amount;
ALTER TABLE aftersale_case ADD CONSTRAINT ck_aftersale_amount
    CHECK(amount>0 OR (case_type IN ('EXCHANGE','PARTIAL_REFUND') AND amount>=0));

ALTER TABLE aftersale_item
    ADD COLUMN received_quantity INT NULL AFTER amount,
    ADD COLUMN sellable_quantity INT NULL AFTER received_quantity,
    ADD COLUMN quarantine_quantity INT NULL AFTER sellable_quantity;
ALTER TABLE aftersale_item ADD CONSTRAINT ck_aftersale_item_received
    CHECK(received_quantity IS NULL
        OR (received_quantity>=0 AND received_quantity<=quantity));
ALTER TABLE aftersale_item ADD CONSTRAINT ck_aftersale_item_disposition
    CHECK((sellable_quantity IS NULL AND quarantine_quantity IS NULL)
        OR (received_quantity IS NOT NULL
            AND sellable_quantity IS NOT NULL AND quarantine_quantity IS NOT NULL
            AND sellable_quantity>=0 AND quarantine_quantity>=0
            AND sellable_quantity+quarantine_quantity<=received_quantity));

-- Package-level twin of kuaidi100_map_track_query (V41): map-track throttle
-- cache for package waybills, whose rows live in logistics_package_waybill
-- instead of logistics_waybill. Same 30-minute / 48-per-day provider limit,
-- keyed by (merchant, package waybill).
CREATE TABLE kuaidi100_package_map_track_query (
    merchant_id BIGINT UNSIGNED NOT NULL,
    package_waybill_id BIGINT UNSIGNED NOT NULL,
    trail_url VARCHAR(1024) NULL,
    nodes_json JSON NULL,
    queried_at DATETIME(3) NOT NULL,
    PRIMARY KEY(merchant_id,package_waybill_id),
    CONSTRAINT fk_package_maptrack_waybill
        FOREIGN KEY(merchant_id,package_waybill_id)
        REFERENCES logistics_package_waybill(merchant_id,id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci
  COMMENT='快递100包裹面单地图轨迹查询节流缓存';
