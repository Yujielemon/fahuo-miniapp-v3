-- Issue #101 V6 C group (V6-04/06/08/25), Flyway V58 (V57 is taken by
-- the V6 A group migration; renumbered in C v2 per joint review):
-- reconciliation run trace,
-- raw-vs-deduped totals, desensitized failure location and durable alerts.
-- Existing payment_count/payment_amount/refund_* keep their raw meaning
-- (in-scope bill rows including duplicates); deduped_* exclude duplicate
-- bill rows so both totals are visible side by side (V6-08).
ALTER TABLE payment_reconciliation_run
    ADD COLUMN trigger_source VARCHAR(16) NOT NULL DEFAULT 'MANUAL'
        COMMENT 'MANUAL/SCHEDULED',
    ADD COLUMN operator_id BIGINT UNSIGNED NULL
        COMMENT 'staff id for manual runs, NULL for scheduled',
    ADD COLUMN attempt_count INT NOT NULL DEFAULT 1
        COMMENT 'download attempts including bounded transient retries',
    ADD COLUMN error_detail VARCHAR(255) NULL
        COMMENT 'desensitized failure locator, e.g. line=3 field=订单金额 reason=AMOUNT_FORMAT_INVALID',
    ADD COLUMN deduped_payment_count INT NOT NULL DEFAULT 0,
    ADD COLUMN deduped_refund_count INT NOT NULL DEFAULT 0,
    ADD COLUMN deduped_payment_amount DECIMAL(18,2) NOT NULL DEFAULT 0,
    ADD COLUMN deduped_refund_requested_amount DECIMAL(18,2) NOT NULL DEFAULT 0,
    ADD COLUMN duplicate_count INT NOT NULL DEFAULT 0,
    ADD CONSTRAINT ck_recon_trigger CHECK(trigger_source IN ('MANUAL','SCHEDULED')),
    ADD KEY idx_recon_operator(merchant_id,operator_id,id);

-- Active notification for scheduled reconciliation (V6-04). There is no
-- staff push channel configured in this system, so notification is a
-- durable, deduplicated alert row surfaced in the admin reconciliation
-- page plus a WARN log line; it is never only a transient log.
ALTER TABLE payment_reconciliation_item
    ADD COLUMN detail VARCHAR(255) NULL
        COMMENT 'amount breakdown for settlement/cumulative review codes';

-- One row per (merchant, bill_date, alert_type): repeats bump
-- occurrence_count/last_seen_at instead of creating new open alerts,
-- and a later successful run resolves RUN_FAILED/RUN_MISSING and leaves
-- a RECOVERED row so recovery is notified too.
CREATE TABLE payment_reconciliation_alert (
 id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
 merchant_id BIGINT UNSIGNED NOT NULL,
 bill_date DATE NOT NULL,
 alert_type VARCHAR(24) NOT NULL
    COMMENT 'RUN_FAILED/RUN_MISSING/DIFFERENCES_FOUND/RECOVERED',
 status VARCHAR(16) NOT NULL DEFAULT 'OPEN'
    COMMENT 'OPEN/RESOLVED',
 occurrence_count INT NOT NULL DEFAULT 1,
 first_seen_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 last_seen_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 notified_at DATETIME(3) NULL
    COMMENT 'when this alert was first raised as a notification',
 resolved_at DATETIME(3) NULL,
 last_run_id BIGINT UNSIGNED NULL,
 detail VARCHAR(255) NULL
    COMMENT 'desensitized detail only: error codes and locators, no trade numbers or amounts',
 PRIMARY KEY(id),
 UNIQUE KEY uk_recon_alert(merchant_id,bill_date,alert_type),
 KEY idx_recon_alert_open(merchant_id,status,bill_date),
 CONSTRAINT fk_recon_alert_merchant FOREIGN KEY(merchant_id) REFERENCES sys_merchant(id),
 CONSTRAINT ck_recon_alert_type CHECK(alert_type IN ('RUN_FAILED','RUN_MISSING','DIFFERENCES_FOUND','RECOVERED')),
 CONSTRAINT ck_recon_alert_status CHECK(status IN ('OPEN','RESOLVED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
