ALTER TABLE order_cart_cleanup
    ADD COLUMN trace_id VARCHAR(64) CHARACTER SET ascii NULL,
    ADD COLUMN available_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    ADD KEY idx_cart_cleanup_due (completed_at, available_at, order_no);
