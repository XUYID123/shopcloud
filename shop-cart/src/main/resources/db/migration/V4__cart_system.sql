ALTER TABLE cart_item DROP FOREIGN KEY fk_cart_item_owner;
ALTER TABLE cart_item ADD CONSTRAINT fk_cart_item_owner
    FOREIGN KEY (user_id) REFERENCES cart_owner(user_id) ON DELETE CASCADE;

ALTER TABLE cart_cache_invalidation ADD COLUMN attempts INT NOT NULL DEFAULT 0,
    ADD COLUMN next_attempt_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    ADD COLUMN trace_id VARCHAR(64) CHARACTER SET ascii,
    ADD KEY idx_cart_due (next_attempt_at,user_id);

CREATE TABLE cart_request (
    user_id BIGINT NOT NULL,
    request_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    fingerprint CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    result_quantity SMALLINT UNSIGNED NOT NULL,
    expires_at DATETIME(3) NOT NULL,
    PRIMARY KEY (user_id,request_id),
    KEY idx_cart_request_expiry (expires_at,user_id,request_id)
) ENGINE=InnoDB;

CREATE TABLE cart_audit (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    actor_id BIGINT,
    user_id BIGINT,
    operation VARCHAR(24) CHARACTER SET ascii NOT NULL,
    sku_id BIGINT,
    before_quantity SMALLINT UNSIGNED,
    after_quantity SMALLINT UNSIGNED,
    reference VARCHAR(96) CHARACTER SET ascii,
    trace_id VARCHAR(64) CHARACTER SET ascii,
    result VARCHAR(24) CHARACTER SET ascii NOT NULL DEFAULT 'OK',
    occurred_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    KEY idx_cart_audit_recent (occurred_at,user_id),
    KEY idx_cart_audit_owner (user_id),
    KEY idx_cart_audit_actor (actor_id)
) ENGINE=InnoDB;

CREATE TABLE cart_activity (
    user_id BIGINT NOT NULL PRIMARY KEY,
    last_active_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    KEY idx_cart_inactive (last_active_at,user_id),
    FOREIGN KEY (user_id) REFERENCES cart_owner(user_id) ON DELETE CASCADE
) ENGINE=InnoDB;

INSERT INTO cart_activity(user_id) SELECT user_id FROM cart_owner;

CREATE TABLE cart_retired_user (
    user_id BIGINT NOT NULL PRIMARY KEY,
    retired_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    KEY idx_cart_retired_at (retired_at)
) ENGINE=InnoDB;

CREATE TABLE cart_guest_merge (
    guest_id CHAR(64) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    user_id BIGINT,
    fingerprint CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    item_count TINYINT UNSIGNED NOT NULL,
    committed_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    KEY idx_cart_guest_expiry (committed_at),
    KEY idx_cart_guest_owner (user_id)
) ENGINE=InnoDB;
