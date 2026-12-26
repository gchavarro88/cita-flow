-- Existing companies opt in manually. Only activation sets the welcome flag.
ALTER TABLE company
    ADD COLUMN onboarding_step TINYINT NOT NULL DEFAULT 1 CHECK (onboarding_step BETWEEN 1 AND 5),
    ADD COLUMN onboarding_state ENUM('LEGACY','GUIDED','PAUSED','DONE') NOT NULL DEFAULT 'LEGACY',
    ADD COLUMN onboarding_version BIGINT NOT NULL DEFAULT 0,
    ADD COLUMN business_type VARCHAR(60),
    ADD COLUMN city VARCHAR(120);
