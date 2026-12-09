-- Ejecutar sobre citaflow_master después de V2__local_accounts.sql.
-- Define @super_email, @super_hash, @barber_email y @barber_hash en la misma sesión.
-- Los hashes son PBKDF2-HMAC-SHA256 en hex: sal de 16 bytes + hash de 32 bytes.
-- Solo se aprovisiona el Company Admin si la empresa activa ya existe.
START TRANSACTION;

INSERT INTO account (subject)
SELECT 'citaflow:super-admin'
WHERE @super_email IS NOT NULL AND REGEXP_LIKE(@super_hash, '^[0-9a-f]{96}$', 'c')
ON DUPLICATE KEY UPDATE id = id;

INSERT INTO local_credential (account_id, email, display_name, password_hash, super_admin)
SELECT a.id, LOWER(TRIM(@super_email)), 'Super Admin', @super_hash, TRUE
FROM account a LEFT JOIN local_credential existing ON existing.account_id = a.id
WHERE a.subject = 'citaflow:super-admin' AND a.enabled = TRUE
  AND @super_email IS NOT NULL AND REGEXP_LIKE(@super_hash, '^[0-9a-f]{96}$', 'c')
  AND existing.account_id IS NULL;

INSERT INTO account (subject)
SELECT initial_admin_subject FROM company
WHERE slug = 'master-barber' AND status = 'ACTIVE'
  AND @barber_email IS NOT NULL AND REGEXP_LIKE(@barber_hash, '^[0-9a-f]{96}$', 'c')
ON DUPLICATE KEY UPDATE id = id;

INSERT INTO local_credential (account_id, email, display_name, password_hash, super_admin)
SELECT a.id, LOWER(TRIM(@barber_email)), 'Master Barber Admin', @barber_hash, FALSE
FROM company c JOIN account a ON a.subject = c.initial_admin_subject
LEFT JOIN local_credential existing ON existing.account_id = a.id
WHERE c.slug = 'master-barber' AND c.status = 'ACTIVE' AND a.enabled = TRUE
  AND a.subject <> 'citaflow:super-admin'
  AND @barber_email IS NOT NULL AND REGEXP_LIKE(@barber_hash, '^[0-9a-f]{96}$', 'c')
  AND existing.account_id IS NULL;

INSERT INTO membership (company_id, account_id, role)
SELECT c.id, a.id, 'COMPANY_ADMIN'
FROM company c
JOIN account a ON a.subject = c.initial_admin_subject
JOIN local_credential l ON l.account_id = a.id
WHERE c.slug = 'master-barber' AND c.status = 'ACTIVE' AND a.enabled = TRUE
  AND l.super_admin = FALSE AND l.email = LOWER(TRIM(@barber_email))
ON DUPLICATE KEY UPDATE account_id = membership.account_id;

COMMIT;
