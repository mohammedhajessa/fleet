CREATE TABLE device_commands (
    command_uuid BINARY(16) PRIMARY KEY,
    operation_id VARBINARY(64) NOT NULL,
    generation BIGINT UNSIGNED NOT NULL,
    command_type VARCHAR(64) CHARACTER SET ascii NOT NULL,
    payload JSON,
    status ENUM('pending','acknowledged','error') NOT NULL DEFAULT 'pending',
    error_code VARCHAR(128),
    error_message VARCHAR(1024),
    created_at DATETIME(6) NOT NULL,
    expires_at DATETIME(6) NOT NULL,
    resolved_at DATETIME(6),
    INDEX work_by_device (operation_id,generation,status,created_at,command_uuid),
    FOREIGN KEY (operation_id) REFERENCES enrollment(operation_id),
    CHECK (generation > 0),
    CHECK ((status = 'pending') = (resolved_at IS NULL))
) ENGINE=InnoDB;
