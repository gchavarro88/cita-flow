INSERT INTO plan (code) VALUES ('BASIC'), ('PREMIUM'), ('ULTIMATE')
ON DUPLICATE KEY UPDATE code = code;

-- Older subscriptions retain their plan and have no inferred deadline.
ALTER TABLE subscription
    ADD COLUMN expires_at_utc DATETIME NULL,
    ADD COLUMN trial BOOLEAN NOT NULL DEFAULT FALSE;
