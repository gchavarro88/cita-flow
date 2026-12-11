CREATE TABLE scheduled_reminder (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    customer_id BIGINT NULL,
    recipient_name VARCHAR(160) NOT NULL,
    destination VARCHAR(254) NOT NULL,
    channel VARCHAR(16) NOT NULL,
    subject VARCHAR(200) NOT NULL,
    body TEXT NOT NULL,
    scheduled_at DATETIME(6) NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'PENDING',
    claimed_at DATETIME(6),
    sent_at DATETIME(6),
    failure_reason VARCHAR(200),
    INDEX reminder_due (status, scheduled_at)
) ENGINE=InnoDB;

CREATE TABLE scheduled_reminder_attachment (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    reminder_id BIGINT NOT NULL,
    file_name VARCHAR(255) NOT NULL,
    image_type VARCHAR(16) NOT NULL,
    image_data MEDIUMBLOB NOT NULL,
    CONSTRAINT fk_reminder_attachment FOREIGN KEY (reminder_id)
        REFERENCES scheduled_reminder(id) ON DELETE CASCADE
) ENGINE=InnoDB;
