CREATE TABLE company_profile (
    id TINYINT PRIMARY KEY,
    contact_email VARCHAR(254),
    contact_phone VARCHAR(40),
    address VARCHAR(255),
    logo_type VARCHAR(16),
    logo_data MEDIUMBLOB
) ENGINE=InnoDB;
