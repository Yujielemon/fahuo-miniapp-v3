-- V45-4 W08: a zero-delta stocktake approval must leave an ADJUST flow
-- row so the stocktake fence (expected_flow_id) advances; otherwise a
-- second pending stocktake taken from the same snapshot could still
-- approve afterwards and silently override the first conclusion.
-- Relax the delta check for ADJUST rows only; every other movement must
-- still move on-hand or reserved quantity.
ALTER TABLE inventory_txn DROP CHECK ck_inventory_txn_delta;
ALTER TABLE inventory_txn ADD CONSTRAINT ck_inventory_txn_delta
    CHECK (on_hand_delta <> 0 OR reserved_delta <> 0 OR txn_type = 'ADJUST');
