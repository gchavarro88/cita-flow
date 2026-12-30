-- Explicit opt-in by a tenant administrator for its saved business contact number only.
ALTER TABLE company_profile ADD COLUMN booking_whatsapp_phone VARCHAR(15) NULL;
ALTER TABLE company_profile ADD COLUMN booking_whatsapp_opted_at DATETIME(6) NULL;
ALTER TABLE company_profile ADD COLUMN booking_whatsapp_account BIGINT NULL;
