ALTER TABLE dpc_app_assignments
    MODIFY COLUMN policy ENUM('available','unavailable','required','uninstall') NOT NULL;
