CREATE TABLE consumer_cart_add_request (
 merchant_id BIGINT UNSIGNED NOT NULL, cart_id BIGINT UNSIGNED NOT NULL,
 request_key VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 sku_id BIGINT UNSIGNED NOT NULL, quantity INT NOT NULL, livestream_activity_id BIGINT UNSIGNED NULL,
 created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 PRIMARY KEY(merchant_id,cart_id,request_key),
 CONSTRAINT fk_cart_add_request_cart FOREIGN KEY(merchant_id,cart_id) REFERENCES consumer_cart(merchant_id,id),
 CONSTRAINT ck_cart_add_request_qty CHECK(quantity BETWEEN 1 AND 999)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
