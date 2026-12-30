-- No destructive phone deduplication: different people may share a number.
-- Serialize tenant customer identity mutations, including staff updates and bookings.
CREATE TABLE customer_identity_guard (id TINYINT PRIMARY KEY) ENGINE=InnoDB;
INSERT INTO customer_identity_guard VALUES (1);
ALTER TABLE customer
    ADD COLUMN phone_identity VARCHAR(40)
        GENERATED ALWAYS AS (TRIM(LEADING '+' FROM TRIM(phone))) STORED,
    ADD INDEX ix_customer_phone_identity (phone_identity);
-- Freeze contact details per guest reservation, never infer email when omitted.
ALTER TABLE appointment ADD COLUMN guest_name VARCHAR(160), ADD COLUMN guest_email VARCHAR(254), ADD COLUMN guest_contact_snapshot BOOLEAN NOT NULL DEFAULT FALSE;
UPDATE appointment a JOIN customer c ON c.id=a.customer_id
SET a.guest_name=c.name, a.guest_email=c.email WHERE a.guest_token_hash IS NOT NULL;
