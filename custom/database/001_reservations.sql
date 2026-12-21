CREATE TABLE reservations (
    operation_id VARBINARY(64) PRIMARY KEY,
    fingerprint BINARY(32) NOT NULL,
    proposed_uuid BINARY(16) NOT NULL UNIQUE,
    host_id BIGINT UNSIGNED UNIQUE,
    team_id BIGINT UNSIGNED NOT NULL,
    generation BIGINT UNSIGNED NOT NULL DEFAULT 1,
    state ENUM('reserved','active','quarantined','revoked') NOT NULL DEFAULT 'reserved',
    CHECK (state <> 'active' OR host_id IS NOT NULL AND host_id > 0),
    CHECK (generation > 0)
) ENGINE=InnoDB;
