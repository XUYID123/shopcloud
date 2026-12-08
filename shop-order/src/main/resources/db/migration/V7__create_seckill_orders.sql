ALTER TABLE order_main
    MODIFY COLUMN quote_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
    ADD COLUMN seckill_campaign_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    ADD KEY idx_order_seckill_campaign (seckill_campaign_id);

CREATE TABLE seckill_campaign (
    campaign_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    sku_id BIGINT NOT NULL,
    seckill_price_fen BIGINT NOT NULL,
    total_quota INT NOT NULL,
    max_per_user INT NOT NULL,
    starts_at DATETIME(3) NOT NULL,
    ends_at DATETIME(3) NOT NULL,
    status VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    CHECK (seckill_price_fen >= 0),
    CHECK (total_quota > 0),
    CHECK (max_per_user > 0)
) ENGINE=InnoDB;

CREATE TABLE seckill_request (
    request_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    campaign_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    user_id BIGINT NOT NULL,
    sku_id BIGINT NOT NULL,
    quantity INT NOT NULL,
    address_id BIGINT NOT NULL,
    idempotency_key VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    request_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    order_no VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    status VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    failure_code VARCHAR(40) CHARACTER SET ascii COLLATE ascii_bin NULL,
    redis_compensated TINYINT(1) NOT NULL DEFAULT 0,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    UNIQUE KEY uk_seckill_idempotency (user_id, idempotency_key),
    UNIQUE KEY uk_seckill_order (order_no),
    KEY idx_seckill_comp_pending (redis_compensated, status, updated_at),
    CONSTRAINT fk_seckill_campaign FOREIGN KEY (campaign_id) REFERENCES seckill_campaign(campaign_id)
) ENGINE=InnoDB;
