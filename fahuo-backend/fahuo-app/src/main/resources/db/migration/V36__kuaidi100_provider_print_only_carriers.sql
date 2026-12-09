-- V36: some carriers print the waybill at their own branch and do not return a label template/content.
ALTER TABLE logistics_carrier
    ADD COLUMN supports_label_template TINYINT NOT NULL DEFAULT 1 AFTER supports_return_receipt,
    ADD CONSTRAINT ck_logistics_carrier_label_template CHECK(supports_label_template IN (0,1));

UPDATE logistics_carrier
SET supports_label_template=0
WHERE carrier_code IN ('sunjex','gaotian56','honghua','zhengqian','dushisc');
