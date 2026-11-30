#!/usr/bin/env bash
(
    set -eu
    app_password=${CITAFLOW_DEMO_APP_PASSWORD//\'/\'\'}
    migration_password=${CITAFLOW_DEMO_MIGRATION_PASSWORD//\'/\'\'}

    MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql --protocol=socket -u root <<SQL
SET SESSION sql_mode = 'NO_BACKSLASH_ESCAPES';
CREATE DATABASE IF NOT EXISTS citaflow_tenant_demo CHARACTER SET utf8mb4;
CREATE USER IF NOT EXISTS 'citaflow_demo_app'@'%' IDENTIFIED BY '${app_password}';
CREATE USER IF NOT EXISTS 'citaflow_demo_migration'@'%' IDENTIFIED BY '${migration_password}';
GRANT SELECT, INSERT, UPDATE, DELETE ON \`citaflow\\_tenant\\_demo\`.* TO 'citaflow_demo_app'@'%';
GRANT ALL PRIVILEGES ON \`citaflow\\_tenant\\_demo\`.* TO 'citaflow_demo_migration'@'%';
SQL
)
