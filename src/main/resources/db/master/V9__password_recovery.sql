CREATE TABLE password_recovery (
    account_id BIGINT PRIMARY KEY,
    token_hash BINARY(32) NOT NULL UNIQUE,
    code_hash VARCHAR(255) NOT NULL,
    credential_fingerprint BINARY(32) NOT NULL,
    company_slug VARCHAR(63) NOT NULL,
    role ENUM('COMPANY_ADMIN','EMPLOYEE') NOT NULL,
    requested_at DATETIME(6) NOT NULL,
    expires_at DATETIME(6) NOT NULL,
    attempts INT NOT NULL DEFAULT 0,
    used_at DATETIME(6) NULL,
    FOREIGN KEY (account_id) REFERENCES account(id) ON DELETE CASCADE
) ENGINE=InnoDB;
