CREATE TABLE enrollment_tokens (
    digest BINARY(32) PRIMARY KEY,
    team_id BIGINT UNSIGNED NOT NULL,
    expires_at DATETIME(6),
    max_uses BIGINT UNSIGNED,
    uses BIGINT UNSIGNED NOT NULL DEFAULT 0,
    pending BIGINT UNSIGNED NOT NULL DEFAULT 0,
    revoked BOOLEAN NOT NULL DEFAULT FALSE,
    CHECK (max_uses IS NULL OR uses + pending <= max_uses)
) ENGINE=InnoDB;
