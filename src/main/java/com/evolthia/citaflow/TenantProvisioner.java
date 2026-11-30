package com.evolthia.citaflow;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.HexFormat;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

@Component
class TenantProvisioner {
    private static final String PREFIX = "citaflow.provisioning.";
    private final Environment environment;

    TenantProvisioner(Environment environment) {
        this.environment = environment;
    }

    void create(String database, Credentials application, Credentials migration) {
        validateName(database);
        try (var connection = DriverManager.getConnection(url(""),
                required("user"), required("password"));
             var statement = connection.prepareStatement(
                     "CALL citaflow_provisioning.provision_tenant(?, ?, ?)")) {
            statement.setString(1, database);
            statement.setString(2, application.password());
            statement.setString(3, migration.password());
            statement.execute();
        } catch (SQLException ex) {
            LoggerFactory.getLogger(TenantProvisioner.class).warn(
                    "MySQL provisioning failed for {} (SQL state {}, error {})",
                    database, ex.getSQLState(), ex.getErrorCode());
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Tenant database provisioning failed");
        }
    }

    Credentials credentials(String database, String role) {
        validateName(database);
        try {
            byte[] name = database.getBytes(StandardCharsets.UTF_8);
            var hex = HexFormat.of();
            String username = "cf_" + role + "_" + hex.formatHex(MessageDigest.getInstance("SHA-256").digest(name), 0, 12);
            byte[] key = required("credential-key").getBytes(StandardCharsets.UTF_8);
            if (key.length < 32) {
                throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Tenant credential key is too short");
            }
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            String password = "Cf1!" + hex.formatHex(mac.doFinal((role + ":" + database).getBytes(StandardCharsets.UTF_8)));
            return new Credentials(username, password);
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("Cannot derive tenant credentials", ex);
        }
    }

    String url(String database) {
        return jdbcUrl(required("host"), database, environment.getProperty(PREFIX + "ssl-mode", "VERIFY_IDENTITY"));
    }

    private String required(String property) {
        String value = environment.getProperty(PREFIX + property, "");
        if (value.isBlank()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Automatic tenant provisioning is not configured");
        }
        return value;
    }

    static String jdbcUrl(String host, String name, String sslMode) {
        if (!host.matches("[a-zA-Z0-9.-]+(:[0-9]{1,5})?")
                || !sslMode.matches("DISABLED|PREFERRED|REQUIRED|VERIFY_CA|VERIFY_IDENTITY")) {
            throw new IllegalArgumentException("Invalid tenant connection configuration");
        }
        return "jdbc:mysql://" + host + "/" + name + "?connectionTimeZone=UTC"
                + "&forceConnectionTimeZoneToSession=true&sslMode=" + sslMode;
    }

    static void validateName(String name) {
        if (!name.matches("citaflow_tenant_[a-z0-9_]{1,48}")) {
            throw new IllegalArgumentException("Invalid tenant database name");
        }
    }

    record Credentials(String username, String password) {
        @Override
        public String toString() {
            return username;
        }
    }
}
