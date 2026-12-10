ALTER TABLE appointment_email_template
    ADD COLUMN image_type VARCHAR(16),
    ADD COLUMN image_data MEDIUMBLOB;
