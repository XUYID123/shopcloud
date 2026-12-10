ALTER TABLE order_main
    ADD COLUMN close_requested_at DATETIME(3) NULL AFTER close_reason,
    ADD COLUMN close_attempts INT NOT NULL DEFAULT 0 AFTER close_requested_at,
    ADD KEY idx_order_closing (order_status,close_requested_at);
