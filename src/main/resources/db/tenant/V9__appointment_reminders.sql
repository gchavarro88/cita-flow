ALTER TABLE scheduled_reminder
    ADD COLUMN appointment_id BIGINT NULL,
    ADD COLUMN appointment_start DATETIME(6) NULL,
    ADD INDEX reminder_appointment (appointment_id);
