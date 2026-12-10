ALTER TABLE payment_control
    ADD COLUMN close_requested_at DATETIME(3) NULL AFTER close_requested,
    ADD KEY idx_control_close (close_requested,close_requested_at);
