-- A stocktake must not overwrite intervening movements even if quantity returns
-- to the same value and DATETIME(3) timestamps coincide.
ALTER TABLE inventory_operation ADD COLUMN expected_flow_id BIGINT UNSIGNED NULL;
