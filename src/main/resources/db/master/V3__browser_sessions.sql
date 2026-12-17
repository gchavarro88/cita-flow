CREATE TABLE browser_session (
    token_hash BINARY(32) PRIMARY KEY,
    account_id BIGINT NOT NULL,
    role ENUM('SUPER_ADMIN', 'COMPANY_ADMIN', 'EMPLOYEE') NOT NULL,
    company_slug VARCHAR(63),
    expires_at DATETIME(6) NOT NULL,
    FOREIGN KEY (account_id) REFERENCES account(id) ON DELETE CASCADE,
    INDEX ix_browser_session_account (account_id),
    INDEX ix_browser_session_expiration (expires_at)
) ENGINE=InnoDB;
