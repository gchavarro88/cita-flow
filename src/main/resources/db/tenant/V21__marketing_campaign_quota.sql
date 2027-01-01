-- Serialize campaign quota checks and insertions for each tenant, independently of bookings.
CREATE TABLE marketing_campaign_guard (
    id TINYINT PRIMARY KEY
) ENGINE=InnoDB;
INSERT INTO marketing_campaign_guard (id) VALUES (1);
CREATE INDEX ix_marketing_campaign_created_at ON marketing_campaign (created_at);
