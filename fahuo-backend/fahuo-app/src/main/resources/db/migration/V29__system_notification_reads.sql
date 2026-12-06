CREATE TABLE sys_notification_read (
 merchant_id BIGINT UNSIGNED NOT NULL, staff_id BIGINT UNSIGNED NOT NULL, event_key VARCHAR(96) NOT NULL,
 read_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 PRIMARY KEY(merchant_id,staff_id,event_key),
 CONSTRAINT fk_notice_merchant FOREIGN KEY(merchant_id) REFERENCES sys_merchant(id),
 CONSTRAINT fk_notice_staff FOREIGN KEY(staff_id) REFERENCES sys_staff(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
