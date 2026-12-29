CREATE TABLE employee_email_request (
    account_id BIGINT PRIMARY KEY,
    company_id BIGINT NOT NULL,
    old_email VARCHAR(254) NOT NULL,
    new_email VARCHAR(254) NOT NULL,
    requested_at DATETIME(6) NOT NULL,
    expires_at DATETIME(6) NOT NULL,
    FOREIGN KEY (account_id) REFERENCES account(id) ON DELETE CASCADE,
    FOREIGN KEY (company_id) REFERENCES company(id)
) ENGINE=InnoDB;
