-- Empty unless explicitly provisioned in the isolated demonstration database.
CREATE TABLE demo_instance (
    company_id BIGINT PRIMARY KEY,
    account_id BIGINT NOT NULL UNIQUE,
    FOREIGN KEY (company_id) REFERENCES company(id),
    FOREIGN KEY (account_id) REFERENCES account(id)
) ENGINE=InnoDB;
CREATE TABLE demo_invitation (
    digest BINARY(32) PRIMARY KEY,
    company_id BIGINT NOT NULL,
    expires_at DATETIME NOT NULL,
    FOREIGN KEY (company_id) REFERENCES demo_instance(company_id),
    INDEX ix_demo_expiry(expires_at)
) ENGINE=InnoDB;
