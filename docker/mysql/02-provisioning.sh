#!/usr/bin/env bash
(
    set -eu
    if [[ -z "${CITAFLOW_PROVISIONER_PASSWORD:-}" ]]; then
        printf '%s\n' 'Tenant provisioning skipped: CITAFLOW_PROVISIONER_PASSWORD is empty.'
        exit 0
    fi
    provisioner_password=${CITAFLOW_PROVISIONER_PASSWORD//\'/\'\'}

    {
        cat <<'SQL'
CREATE DATABASE IF NOT EXISTS citaflow_provisioning;
DELIMITER //
CREATE PROCEDURE IF NOT EXISTS citaflow_provisioning.provision_tenant(
    IN tenant_db VARCHAR(64),
    IN app_password VARCHAR(68),
    IN migration_password VARCHAR(68)
)
SQL SECURITY DEFINER
BEGIN
    DECLARE app_user VARCHAR(32);
    DECLARE migration_user VARCHAR(32);
    DECLARE grant_schema VARCHAR(128);

    IF tenant_db IS NULL OR NOT REGEXP_LIKE(tenant_db, '^citaflow_tenant_[a-z0-9_]{1,48}$', 'c')
        OR app_password IS NULL OR NOT REGEXP_LIKE(app_password, '^Cf1![a-f0-9]{64}$', 'c')
        OR migration_password IS NULL OR NOT REGEXP_LIKE(migration_password, '^Cf1![a-f0-9]{64}$', 'c') THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'Invalid tenant provisioning parameters';
    END IF;

    SET app_user = CONCAT('cf_app_', LEFT(SHA2(tenant_db, 256), 24));
    SET migration_user = CONCAT('cf_mig_', LEFT(SHA2(tenant_db, 256), 24));
    SET grant_schema = tenant_db;
    IF NOT @@GLOBAL.partial_revokes THEN
        SET grant_schema = REPLACE(tenant_db, '_', CONCAT(CHAR(92), '_'));
    END IF;

    SET @citaflow_ddl = CONCAT('CREATE DATABASE IF NOT EXISTS `', tenant_db, '` CHARACTER SET utf8mb4');
    PREPARE citaflow_stmt FROM @citaflow_ddl;
    EXECUTE citaflow_stmt;
    DEALLOCATE PREPARE citaflow_stmt;

    SET @citaflow_ddl = CONCAT('CREATE USER IF NOT EXISTS ', QUOTE(app_user), '@''%'' IDENTIFIED BY ',
                              QUOTE(app_password), ' REQUIRE SSL');
    PREPARE citaflow_stmt FROM @citaflow_ddl;
    EXECUTE citaflow_stmt;
    DEALLOCATE PREPARE citaflow_stmt;

    SET @citaflow_ddl = CONCAT('CREATE USER IF NOT EXISTS ', QUOTE(migration_user), '@''%'' IDENTIFIED BY ',
                              QUOTE(migration_password), ' REQUIRE SSL');
    PREPARE citaflow_stmt FROM @citaflow_ddl;
    EXECUTE citaflow_stmt;
    DEALLOCATE PREPARE citaflow_stmt;

    SET @citaflow_ddl = CONCAT('GRANT SELECT, INSERT, UPDATE, DELETE ON `', grant_schema,
                              '`.* TO ', QUOTE(app_user), '@''%''');
    PREPARE citaflow_stmt FROM @citaflow_ddl;
    EXECUTE citaflow_stmt;
    DEALLOCATE PREPARE citaflow_stmt;

    SET @citaflow_ddl = CONCAT('GRANT SELECT, INSERT, UPDATE, DELETE, CREATE, ALTER, DROP, INDEX, REFERENCES ON `',
                              grant_schema, '`.* TO ', QUOTE(migration_user), '@''%''');
    PREPARE citaflow_stmt FROM @citaflow_ddl;
    EXECUTE citaflow_stmt;
    DEALLOCATE PREPARE citaflow_stmt;
    SET @citaflow_ddl = NULL;
END//
DELIMITER ;
SQL
        cat <<SQL
SET SESSION sql_mode = 'NO_BACKSLASH_ESCAPES';
CREATE USER IF NOT EXISTS 'citaflow_provisioner'@'%' IDENTIFIED BY '${provisioner_password}' REQUIRE SSL;
ALTER USER 'citaflow_provisioner'@'%' IDENTIFIED BY '${provisioner_password}' REQUIRE SSL;
GRANT EXECUTE ON PROCEDURE citaflow_provisioning.provision_tenant TO 'citaflow_provisioner'@'%';
SQL
    } | MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql --protocol=socket -u root
)
