CREATE TABLE appointment_email_attachment (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    event_type VARCHAR(24) NOT NULL,
    file_name VARCHAR(255) NOT NULL,
    image_type VARCHAR(16) NOT NULL,
    image_data MEDIUMBLOB NOT NULL,
    CONSTRAINT fk_email_attachment_template FOREIGN KEY (event_type)
        REFERENCES appointment_email_template(event_type) ON DELETE CASCADE
) ENGINE=InnoDB;

INSERT INTO appointment_email_attachment (event_type, file_name, image_type, image_data)
SELECT event_type,
       CASE WHEN image_type = 'image/png' THEN 'imagen-guardada.png' ELSE 'imagen-guardada.jpg' END,
       image_type, image_data
FROM appointment_email_template
WHERE image_data IS NOT NULL;

UPDATE appointment_email_template SET image_type = NULL, image_data = NULL
WHERE image_data IS NOT NULL;
