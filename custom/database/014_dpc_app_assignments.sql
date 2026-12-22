CREATE TABLE dpc_app_assignments (
    id BIGINT UNSIGNED AUTO_INCREMENT PRIMARY KEY,
    app_id BIGINT UNSIGNED NOT NULL,
    scope_type ENUM('global','team','host') NOT NULL,
    scope_id BIGINT UNSIGNED NOT NULL DEFAULT 0,
    policy ENUM('available','unavailable','required') NOT NULL,
    updated_by BIGINT UNSIGNED NOT NULL DEFAULT 0,
    created_at DATETIME(6) NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    deleted_at DATETIME(6),
    UNIQUE KEY by_app_scope (app_id,scope_type,scope_id),
    INDEX by_scope (scope_type,scope_id,deleted_at),
    FOREIGN KEY (app_id) REFERENCES dpc_apps(id),
    CHECK ((scope_type = 'global' AND scope_id = 0) OR (scope_type IN ('team','host') AND scope_id > 0)),
    CHECK (deleted_at IS NULL OR deleted_at >= created_at)
) ENGINE=InnoDB;
