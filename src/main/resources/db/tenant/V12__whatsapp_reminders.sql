ALTER TABLE appointment
    ADD COLUMN whatsapp_opt_in_phone VARCHAR(16);

ALTER TABLE scheduled_reminder
    ADD COLUMN automatic_reminder BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN whatsapp_phone VARCHAR(16),
    ADD COLUMN whatsapp_status VARCHAR(16),
    ADD COLUMN whatsapp_claimed_at DATETIME(6),
    ADD COLUMN whatsapp_sent_at DATETIME(6),
    ADD COLUMN whatsapp_failure_reason VARCHAR(200),
    ADD INDEX reminder_whatsapp_due (whatsapp_status, scheduled_at);
