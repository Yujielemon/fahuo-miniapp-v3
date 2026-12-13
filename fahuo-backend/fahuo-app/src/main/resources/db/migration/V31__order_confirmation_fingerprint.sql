ALTER TABLE sales_order ADD COLUMN confirmation_fingerprint CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL COMMENT '确认页结算内容摘要';
