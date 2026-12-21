CREATE TABLE device_request_replays (
    key_id BINARY(32) NOT NULL,
    nonce BINARY(16) NOT NULL,
    expires_at DATETIME(6) NOT NULL,
    PRIMARY KEY (key_id,nonce),
    INDEX expiry (expires_at),
    FOREIGN KEY (key_id) REFERENCES device_signing_keys(key_id)
) ENGINE=InnoDB;
