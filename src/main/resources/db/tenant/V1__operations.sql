CREATE TABLE customer (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    account_id BIGINT UNIQUE,
    name VARCHAR(160) NOT NULL,
    email VARCHAR(254),
    phone VARCHAR(40)
) ENGINE=InnoDB;
CREATE TABLE employee (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    account_id BIGINT NOT NULL UNIQUE,
    name VARCHAR(160) NOT NULL,
    specialization VARCHAR(160)
) ENGINE=InnoDB;
CREATE TABLE service_category (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    name VARCHAR(160) NOT NULL UNIQUE
) ENGINE=InnoDB;
CREATE TABLE service (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    category_id BIGINT,
    name VARCHAR(160) NOT NULL,
    price DECIMAL(12,2) NOT NULL CHECK (price >= 0),
    duration_minutes INT NOT NULL CHECK (duration_minutes BETWEEN 5 AND 480),
    FOREIGN KEY (category_id) REFERENCES service_category(id)
) ENGINE=InnoDB;
CREATE TABLE employee_service (
    employee_id BIGINT NOT NULL,
    service_id BIGINT NOT NULL,
    PRIMARY KEY (employee_id, service_id),
    FOREIGN KEY (employee_id) REFERENCES employee(id),
    FOREIGN KEY (service_id) REFERENCES service(id)
) ENGINE=InnoDB;
CREATE TABLE employee_schedule (
    employee_id BIGINT NOT NULL,
    weekday INT NOT NULL CHECK (weekday BETWEEN 1 AND 7),
    starts TIME NOT NULL,
    ends TIME NOT NULL,
    CHECK (ends > starts),
    PRIMARY KEY (employee_id, weekday),
    FOREIGN KEY (employee_id) REFERENCES employee(id)
) ENGINE=InnoDB;
CREATE TABLE employee_time_off (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    employee_id BIGINT NOT NULL,
    starts DATETIME(6) NOT NULL,
    ends DATETIME(6) NOT NULL,
    CHECK (ends > starts),
    INDEX (employee_id, starts),
    FOREIGN KEY (employee_id) REFERENCES employee(id)
) ENGINE=InnoDB;
CREATE TABLE appointment (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    customer_id BIGINT NOT NULL,
    employee_id BIGINT NOT NULL,
    service_id BIGINT NOT NULL,
    starts DATETIME(6) NOT NULL,
    ends DATETIME(6) NOT NULL,
    CHECK (ends > starts),
    price DECIMAL(12,2) NOT NULL,
    status ENUM('CONFIRMED', 'CANCELLED', 'COMPLETED', 'NO_SHOW') NOT NULL,
    guest_token_hash BINARY(32),
    INDEX (employee_id, starts),
    INDEX (customer_id, starts),
    FOREIGN KEY (customer_id) REFERENCES customer(id),
    FOREIGN KEY (employee_id) REFERENCES employee(id),
    FOREIGN KEY (service_id) REFERENCES service(id)
) ENGINE=InnoDB;
CREATE TABLE appointment_history (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    appointment_id BIGINT NOT NULL,
    actor_account_id BIGINT,
    action ENUM('BOOKED', 'RESCHEDULED', 'CANCELLED', 'COMPLETED', 'NO_SHOW') NOT NULL,
    starts DATETIME(6) NOT NULL,
    changed_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    FOREIGN KEY (appointment_id) REFERENCES appointment(id)
) ENGINE=InnoDB;
