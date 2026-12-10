CREATE TABLE appointment_email_template (
    event_type VARCHAR(24) PRIMARY KEY,
    subject VARCHAR(200) NOT NULL,
    body TEXT NOT NULL
) ENGINE=InnoDB;
