CREATE TABLE dpc_profiles (
    id BIGINT UNSIGNED AUTO_INCREMENT PRIMARY KEY,
    name VARCHAR(255) NOT NULL,
    description VARCHAR(1024) NOT NULL DEFAULT '',
    profile_json JSON NOT NULL,
    checksum CHAR(64) CHARACTER SET ascii NOT NULL,
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    created_by BIGINT UNSIGNED NOT NULL DEFAULT 0,
    updated_by BIGINT UNSIGNED NOT NULL DEFAULT 0,
    created_at DATETIME(6) NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    deleted_at DATETIME(6),
    active_name VARCHAR(255) AS (IF(deleted_at IS NULL, name, NULL)) STORED UNIQUE,
    CHECK (CHAR_LENGTH(name) > 0),
    CHECK (CHAR_LENGTH(checksum) = 64),
    CHECK (deleted_at IS NULL OR deleted_at >= created_at)
) ENGINE=InnoDB;
