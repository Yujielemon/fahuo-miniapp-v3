-- V33: consumer-facing customer number and profile data.
-- Existing customer IDs are retained for internal relations; customer_no is the
-- stable, human-readable identifier shown to consumers and merchant staff.

ALTER TABLE customer
    ADD COLUMN customer_no VARCHAR(24) NULL AFTER id,
    ADD COLUMN avatar_url VARCHAR(512) NULL AFTER display_name;

UPDATE customer
SET customer_no = CONCAT(
    'KH',
    CASE
        WHEN CHAR_LENGTH(CAST(id AS CHAR)) < 6
            THEN CONCAT(REPEAT('0', 6 - CHAR_LENGTH(CAST(id AS CHAR))), CAST(id AS CHAR))
        ELSE CAST(id AS CHAR)
    END
)
WHERE customer_no IS NULL OR customer_no = '';

ALTER TABLE customer
    MODIFY COLUMN customer_no VARCHAR(24) NOT NULL,
    ADD UNIQUE KEY uk_customer_merchant_customer_no (merchant_id, customer_no);

CREATE TABLE customer_no_sequence (
    merchant_id BIGINT UNSIGNED NOT NULL,
    next_number BIGINT UNSIGNED NOT NULL,
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3)
        ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (merchant_id),
    CONSTRAINT fk_customer_no_sequence_merchant
        FOREIGN KEY (merchant_id) REFERENCES sys_merchant (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci
  COMMENT='消费者客户编号序列';

INSERT INTO customer_no_sequence (merchant_id, next_number)
SELECT merchant_id, MAX(id) + 1
FROM customer
GROUP BY merchant_id
ON DUPLICATE KEY UPDATE
    next_number = GREATEST(next_number, VALUES(next_number));
