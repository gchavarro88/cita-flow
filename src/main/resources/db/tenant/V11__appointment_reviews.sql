CREATE TABLE appointment_review (
    appointment_id BIGINT PRIMARY KEY,
    service_id BIGINT NOT NULL,
    service_name VARCHAR(160) NOT NULL,
    professional_name VARCHAR(160) NOT NULL,
    appointment_start DATETIME(6) NOT NULL,
    token_hash BINARY(32) NOT NULL,
    invited_customer BINARY(32) NOT NULL,
    reviewed_customer BINARY(32),
    expires_at DATETIME(6) NOT NULL,
    rating TINYINT,
    comment VARCHAR(1000),
    published_at DATETIME(6),
    CONSTRAINT uq_review_token UNIQUE (token_hash),
    CONSTRAINT uq_review_customer_service UNIQUE (service_id, reviewed_customer),
    CHECK (rating BETWEEN 1 AND 5),
    FOREIGN KEY (appointment_id) REFERENCES appointment(id) ON DELETE CASCADE,
    INDEX ix_review_public (published_at, appointment_id)
) ENGINE=InnoDB;
