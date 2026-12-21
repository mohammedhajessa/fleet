CREATE TABLE enrollment (
    operation_id VARBINARY(64) PRIMARY KEY,
    token_digest BINARY(32) NOT NULL,
    device_identifier VARBINARY(255) NOT NULL,
    assignment_to VARCHAR(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci NOT NULL,
    management_mode ENUM('device_owner','profile_owner') NOT NULL,
    inventory JSON NOT NULL,
    secret_digest BINARY(32),
    released BOOLEAN NOT NULL DEFAULT FALSE,
    live_device VARBINARY(255) AS (IF(released,NULL,device_identifier)) STORED UNIQUE,
    live_assignment VARCHAR(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci
        AS (IF(released,NULL,assignment_to)) STORED UNIQUE,
    FOREIGN KEY (operation_id) REFERENCES reservations(operation_id),
    FOREIGN KEY (token_digest) REFERENCES enrollment_tokens(digest),
    CHECK (NOT released OR secret_digest IS NULL)
) ENGINE=InnoDB;
