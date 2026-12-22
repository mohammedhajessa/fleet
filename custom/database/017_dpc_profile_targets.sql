CREATE TABLE dpc_profile_targets (
    id BIGINT UNSIGNED AUTO_INCREMENT PRIMARY KEY,
    profile_id BIGINT UNSIGNED NOT NULL,
    scope_type ENUM('global','team','host') NOT NULL,
    scope_id BIGINT UNSIGNED NOT NULL DEFAULT 0,
    mode ENUM('include','exclude') NOT NULL DEFAULT 'include',
    updated_by BIGINT UNSIGNED NOT NULL DEFAULT 0,
    created_at DATETIME(6) NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    deleted_at DATETIME(6),
    UNIQUE KEY uq_profile_target (profile_id, scope_type, scope_id),
    INDEX by_scope (scope_type, scope_id),
    FOREIGN KEY (profile_id) REFERENCES dpc_profiles(id),
    CHECK ((scope_type = 'global' AND scope_id = 0) OR (scope_type <> 'global' AND scope_id > 0)),
    CHECK (deleted_at IS NULL OR deleted_at >= created_at)
) ENGINE=InnoDB;
