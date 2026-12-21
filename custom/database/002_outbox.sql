CREATE TABLE outbox (
    event_id VARBINARY(64) PRIMARY KEY,
    operation_id VARBINARY(64) NOT NULL,
    generation BIGINT UNSIGNED NOT NULL,
    epoch BIGINT UNSIGNED NOT NULL DEFAULT 0,
    lease_until DATETIME(6),
    completed_at DATETIME(6),
    FOREIGN KEY (operation_id) REFERENCES reservations(operation_id),
    INDEX pending (completed_at, lease_until)
) ENGINE=InnoDB;
