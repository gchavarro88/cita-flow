ALTER TABLE employee ADD COLUMN active BOOLEAN NOT NULL DEFAULT TRUE;

CREATE TABLE business_closure (
    closed_on DATE PRIMARY KEY,
    kind ENUM('HOLIDAY', 'CLOSED') NOT NULL
) ENGINE=InnoDB;

-- Serialize calendar changes against booking transactions even on dates without a closure row.
CREATE TABLE calendar_guard (id TINYINT PRIMARY KEY) ENGINE=InnoDB;
INSERT INTO calendar_guard VALUES (1);
CREATE INDEX appointment_day_status ON appointment(starts, status);
