CREATE TABLE marketing_campaign (
    id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    subject VARCHAR(200) NOT NULL,
    body TEXT NOT NULL,
    image_data MEDIUMBLOB,
    created_by BIGINT NOT NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6)
) ENGINE=InnoDB;

CREATE TABLE marketing_recipient (
    campaign_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    customer_id BIGINT NOT NULL,
    destination VARCHAR(254) NOT NULL,
    email_hash BINARY(32) NOT NULL,
    token_hash BINARY(32) UNIQUE,
    status ENUM('PENDING','SENDING','ACCEPTED','FAILED','SKIPPED') NOT NULL DEFAULT 'PENDING',
    claimed_at DATETIME(6),
    updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (campaign_id, email_hash),
    INDEX (status, updated_at),
    FOREIGN KEY (campaign_id) REFERENCES marketing_campaign(id)
) ENGINE=InnoDB;

CREATE TABLE marketing_opt_out (
    email_hash BINARY(32) PRIMARY KEY,
    opted_out_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6)
) ENGINE=InnoDB;
