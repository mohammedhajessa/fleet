CREATE TABLE device_key_recoveries (
    authorization_digest BINARY(32) PRIMARY KEY,
    operation_id VARBINARY(64) NOT NULL,
    challenge_digest BINARY(32) NOT NULL,
    approved_key_id BINARY(32) NOT NULL,
    generation BIGINT UNSIGNED NOT NULL,
    previous_key_version BIGINT UNSIGNED NOT NULL,
    approved_by BIGINT UNSIGNED NOT NULL,
    approved_at DATETIME(6) NOT NULL,
    expires_at DATETIME(6) NOT NULL,
    consumed_at DATETIME(6),
    INDEX recovery_scope (operation_id,generation,consumed_at,expires_at),
    INDEX recovery_revoked_versions (operation_id,previous_key_version),
    FOREIGN KEY (operation_id) REFERENCES enrollment(operation_id),
    CHECK (generation > 0),
    CHECK (approved_by > 0),
    CHECK (expires_at > approved_at),
    CHECK (consumed_at IS NULL OR (consumed_at >= approved_at AND consumed_at < expires_at))
) ENGINE=InnoDB;
