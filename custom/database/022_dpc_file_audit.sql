CREATE TABLE dpc_file_audit (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT PRIMARY KEY,
    session_uuid BINARY(16) NOT NULL,
    host_id BIGINT UNSIGNED NOT NULL,
    actor_user_id BIGINT UNSIGNED NOT NULL DEFAULT 0,
    event_type VARCHAR(64) NOT NULL,
    path VARCHAR(1024) NOT NULL DEFAULT '',
    bytes BIGINT UNSIGNED NOT NULL DEFAULT 0,
    detail VARCHAR(512) NOT NULL DEFAULT '',
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    INDEX idx_file_audit_session (session_uuid, created_at),
    INDEX idx_file_audit_host (host_id, created_at),
    FOREIGN KEY (session_uuid) REFERENCES dpc_file_sessions(session_uuid)
) ENGINE=InnoDB;
