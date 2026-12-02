CREATE TABLE cart_cache_invalidation (
    user_id BIGINT NOT NULL,
    token CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    queued_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (user_id),
    KEY idx_cart_cache_invalidation_pending (queued_at, user_id)
) ENGINE=InnoDB;
