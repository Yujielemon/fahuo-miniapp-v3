-- V41: package-scoped Kuaidi100 waybills and per-package shipment lifecycle.
-- Legacy SINGLE shipping_task waybills remain valid; MULTI package waybills use package scope.

-- V40 allowed manual selection without binding a warehouse account. Normalize any
-- incomplete legacy manual selections before enforcing the V41 account invariant.
UPDATE logistics_package
SET selection_mode='AUTO',carrier_code=NULL,account_id=NULL
WHERE selection_mode='MANUAL' AND (carrier_code IS NULL OR account_id IS NULL);

ALTER TABLE logistics_package
    ADD COLUMN carrier_selected_by BIGINT UNSIGNED NULL AFTER account_id,
    ADD COLUMN carrier_selected_at DATETIME(3) NULL AFTER carrier_selected_by,
    ADD COLUMN shipped_by BIGINT UNSIGNED NULL AFTER packed_at,
    ADD COLUMN shipped_at DATETIME(3) NULL AFTER shipped_by,
    DROP CHECK ck_logistics_package_selection,
    ADD CONSTRAINT ck_logistics_package_selection CHECK(
        selection_mode IN ('AUTO','MANUAL')
        AND (selection_mode<>'MANUAL' OR (carrier_code IS NOT NULL AND account_id IS NOT NULL))
        AND (account_id IS NULL OR carrier_code IS NOT NULL)
    ),
    ADD CONSTRAINT ck_logistics_package_shipping_fields CHECK(
        (status IN ('SHIPPED','SIGNED') AND shipped_by IS NOT NULL AND shipped_at IS NOT NULL)
        OR (status NOT IN ('SHIPPED','SIGNED') AND shipped_by IS NULL AND shipped_at IS NULL)
    );

-- Existing waybills keep task_id. New multi-warehouse waybills bind to exactly one package.
ALTER TABLE logistics_waybill
    MODIFY COLUMN task_id BIGINT UNSIGNED NULL,
    ADD COLUMN fulfillment_id BIGINT UNSIGNED NULL AFTER task_id,
    ADD COLUMN package_id BIGINT UNSIGNED NULL AFTER fulfillment_id,
    ADD COLUMN active_package_id BIGINT UNSIGNED
        GENERATED ALWAYS AS (CASE WHEN status='ACTIVE' THEN package_id ELSE NULL END) STORED AFTER active_task_id,
    ADD UNIQUE KEY uk_waybill_active_package(merchant_id,active_package_id),
    ADD KEY idx_waybill_package(merchant_id,fulfillment_id,package_id,id),
    ADD CONSTRAINT fk_waybill_package_scope
        FOREIGN KEY(merchant_id,fulfillment_id,package_id)
        REFERENCES logistics_package(merchant_id,fulfillment_id,id),
    ADD CONSTRAINT ck_waybill_scope CHECK(
        (task_id IS NOT NULL AND fulfillment_id IS NULL AND package_id IS NULL)
        OR (task_id IS NULL AND fulfillment_id IS NOT NULL AND package_id IS NOT NULL)
    );

ALTER TABLE logistics_label_order
    MODIFY COLUMN task_id BIGINT UNSIGNED NULL,
    ADD COLUMN fulfillment_id BIGINT UNSIGNED NULL AFTER task_id,
    ADD COLUMN package_id BIGINT UNSIGNED NULL AFTER fulfillment_id,
    ADD KEY idx_logistics_label_package(merchant_id,fulfillment_id,package_id,id),
    ADD CONSTRAINT fk_logistics_label_package_scope
        FOREIGN KEY(merchant_id,fulfillment_id,package_id)
        REFERENCES logistics_package(merchant_id,fulfillment_id,id),
    ADD CONSTRAINT ck_logistics_label_scope CHECK(
        (task_id IS NOT NULL AND fulfillment_id IS NULL AND package_id IS NULL)
        OR (task_id IS NULL AND fulfillment_id IS NOT NULL AND package_id IS NOT NULL)
    );

ALTER TABLE order_fulfillment_event
    DROP CHECK ck_order_fulfillment_event_action,
    ADD CONSTRAINT ck_order_fulfillment_event_action CHECK(action IN (
        'AUTO_CREATE','START_PICKING','PACK','CANCEL_REFUND',
        'PACKAGE_CREATE','PACKAGE_UPDATE','PACKAGE_PACK','PACKAGE_CANCEL',
        'PACKAGE_CARRIER','PACKAGE_LABEL','PACKAGE_LABEL_CANCEL',
        'PACKAGE_PRINT','PACKAGE_SHIP','PACKAGE_TRACK'
    ));

-- Keep the existing single-task uniqueness. active_package_id independently guarantees
-- at most one active waybill per package, while allowing many packages per warehouse task.
