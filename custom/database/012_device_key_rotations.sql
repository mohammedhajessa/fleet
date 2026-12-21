CREATE TABLE device_key_rotations (
    previous_key_id BINARY(32) PRIMARY KEY,
    operation_id VARBINARY(64) NOT NULL,
    generation BIGINT UNSIGNED NOT NULL,
    previous_key_version BIGINT UNSIGNED NOT NULL,
    replacement_key_id BINARY(32) NOT NULL,
    authorization_digest BINARY(32) NOT NULL UNIQUE,
    challenge_digest BINARY(32) NOT NULL,
    authorized_at DATETIME(6) NOT NULL,
    expires_at DATETIME(6) NOT NULL,
    consumed_at DATETIME(6),
    INDEX rotation_fence (operation_id,previous_key_version,consumed_at),
    FOREIGN KEY (operation_id) REFERENCES enrollment(operation_id),
    CHECK (generation > 0),
    CHECK (previous_key_version > 0),
    CHECK (previous_key_id <> replacement_key_id),
    CHECK (expires_at > authorized_at),
    CHECK (consumed_at IS NULL OR (consumed_at >= authorized_at AND consumed_at < expires_at))
) ENGINE=InnoDB;
