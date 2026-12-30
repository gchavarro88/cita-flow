-- A professional opts into operational booking notifications once, for their own number.
ALTER TABLE employee ADD COLUMN booking_whatsapp VARCHAR(15) NULL;
ALTER TABLE employee ADD COLUMN booking_whatsapp_opted_at DATETIME(6) NULL;
