CREATE TABLE membership_notice (
    company_id BIGINT NOT NULL,
    expires_at_utc DATETIME NOT NULL,
    threshold_days TINYINT NOT NULL,
    channel VARCHAR(12) NOT NULL,
    status VARCHAR(20) NOT NULL,
    attempts TINYINT NOT NULL DEFAULT 0,
    retry_at_utc DATETIME NULL,
    reason VARCHAR(64),
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (company_id, expires_at_utc, threshold_days, channel),
    FOREIGN KEY (company_id) REFERENCES company(id)
) ENGINE=InnoDB;

CREATE INDEX ix_subscription_expiry ON subscription(expires_at_utc);
