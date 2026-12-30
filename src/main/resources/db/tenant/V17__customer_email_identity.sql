-- Preserve each original duplicate profile and its canonical mapping.
-- A second linked account is ambiguous: CHECK rejects the entire INSERT before any remapping.
CREATE TABLE IF NOT EXISTS customer_email_merge_archive (
    original_id BIGINT PRIMARY KEY,
    canonical_id BIGINT NOT NULL,
    account_id BIGINT,
    name VARCHAR(160) NOT NULL,
    email VARCHAR(254),
    phone VARCHAR(40),
    archived_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    CONSTRAINT customer_merge_no_linked_account CHECK (account_id IS NULL)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS customer_email_merge_reference (
    reference_kind VARCHAR(24) NOT NULL,
    reference_key VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    original_customer_id BIGINT NOT NULL,
    canonical_customer_id BIGINT NOT NULL,
    PRIMARY KEY (reference_kind, reference_key)
) ENGINE=InnoDB;

START TRANSACTION;
INSERT INTO customer_email_merge_archive (original_id, canonical_id, account_id, name, email, phone)
SELECT id, canonical_id, account_id, name, email, phone
FROM (
    SELECT c.*, FIRST_VALUE(id) OVER (
        PARTITION BY CAST(LOWER(TRIM(email)) AS BINARY)
        ORDER BY (account_id IS NOT NULL) DESC, id DESC
    ) AS canonical_id
    FROM customer c WHERE NULLIF(TRIM(email), '') IS NOT NULL
) ranked
WHERE id <> canonical_id;

INSERT INTO customer_email_merge_reference
SELECT 'appointment', CAST(a.id AS CHAR), m.original_id, m.canonical_id
FROM appointment a JOIN customer_email_merge_archive m ON a.customer_id=m.original_id;
INSERT INTO customer_email_merge_reference
SELECT 'reminder', CAST(r.id AS CHAR), m.original_id, m.canonical_id
FROM scheduled_reminder r JOIN customer_email_merge_archive m ON r.customer_id=m.original_id;
INSERT INTO customer_email_merge_reference
SELECT 'marketing', CONCAT(r.campaign_id, ':', HEX(r.email_hash)), m.original_id, m.canonical_id
FROM marketing_recipient r JOIN customer_email_merge_archive m ON r.customer_id=m.original_id;

UPDATE appointment a JOIN customer_email_merge_archive m ON a.customer_id = m.original_id
SET a.customer_id = m.canonical_id;
UPDATE scheduled_reminder r JOIN customer_email_merge_archive m ON r.customer_id = m.original_id
SET r.customer_id = m.canonical_id;
UPDATE marketing_recipient r JOIN customer_email_merge_archive m ON r.customer_id = m.original_id
SET r.customer_id = m.canonical_id;
DELETE c FROM customer c JOIN customer_email_merge_archive m ON c.id = m.original_id;
UPDATE customer SET email = NULLIF(LOWER(TRIM(email)), '') WHERE email IS NOT NULL;
COMMIT;

-- Binary comparison prevents accidental accent-insensitive identity collisions.
-- NULL identities retain independent rows for customers without email.
ALTER TABLE customer
    ADD COLUMN email_identity VARBINARY(1016)
        GENERATED ALWAYS AS (CAST(NULLIF(LOWER(TRIM(email)), '') AS BINARY)) STORED,
    ADD UNIQUE INDEX uq_customer_email_identity (email_identity);
