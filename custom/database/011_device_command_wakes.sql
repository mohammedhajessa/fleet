CREATE TABLE device_command_wakes (
    command_uuid BINARY(16) PRIMARY KEY,
    next_attempt DATETIME(6) NOT NULL,
    expires_at DATETIME(6) NOT NULL,
    INDEX wake_due (next_attempt,command_uuid),
    FOREIGN KEY (command_uuid) REFERENCES device_commands(command_uuid) ON DELETE CASCADE
) ENGINE=InnoDB;
