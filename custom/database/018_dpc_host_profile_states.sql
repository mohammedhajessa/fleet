CREATE TABLE dpc_host_profile_states (
    operation_id CHAR(32) CHARACTER SET ascii PRIMARY KEY,
    host_id BIGINT UNSIGNED NOT NULL,
    profile_generation BIGINT UNSIGNED NOT NULL DEFAULT 0,
    desired_checksum CHAR(64) CHARACTER SET ascii NOT NULL,
    desired_profile_json JSON,
    reported_checksum CHAR(64) CHARACTER SET ascii NOT NULL DEFAULT '',
    read_back_checksum CHAR(64) CHARACTER SET ascii NOT NULL DEFAULT '',
    status ENUM('none','pending','verified','failed','conflict') NOT NULL DEFAULT 'none',
    verification_json JSON,
    last_command_uuid BINARY(16),
    last_error VARCHAR(1024) NOT NULL DEFAULT '',
    updated_at DATETIME(6) NOT NULL,
    INDEX by_host_status (host_id, status),
    FOREIGN KEY (operation_id) REFERENCES reservations(operation_id),
    CHECK (CHAR_LENGTH(desired_checksum) = 64)
) ENGINE=InnoDB;
