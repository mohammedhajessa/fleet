CREATE TABLE device_signing_keys (
    key_id BINARY(32) PRIMARY KEY,
    operation_id VARBINARY(64) NOT NULL,
    key_version BIGINT UNSIGNED NOT NULL,
    public_key_der VARBINARY(128) NOT NULL,
    trust_level ENUM('attested','supervised_limited') NOT NULL,
    activated_at DATETIME(6) NOT NULL,
    revoked_at DATETIME(6),
    active_operation VARBINARY(64) AS (IF(revoked_at IS NULL,operation_id,NULL)) STORED UNIQUE,
    UNIQUE (operation_id,key_version),
    FOREIGN KEY (operation_id) REFERENCES enrollment(operation_id),
    CHECK (key_version > 0),
    CHECK (revoked_at IS NULL OR revoked_at >= activated_at)
) ENGINE=InnoDB;
