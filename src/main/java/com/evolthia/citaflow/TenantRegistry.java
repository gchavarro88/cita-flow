package com.evolthia.citaflow;

import com.zaxxer.hikari.HikariDataSource;
import jakarta.annotation.PreDestroy;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.Map;
import org.flywaydb.core.Flyway;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

@Component
class TenantRegistry {
    private final Environment environment;
    private final TenantProvisioner provisioner;
    private final Map<String, TenantDatabase> databases = new HashMap<>();

    TenantRegistry(Environment environment, TenantProvisioner provisioner) {
        this.environment = environment;
        this.provisioner = provisioner;
    }

    synchronized TenantDatabase database(String name) {
        TenantProvisioner.validateName(name);
        return databases.computeIfAbsent(name, this::connect);
    }

    // A platform metrics read must not create a tenant pool or run Flyway.
    long appointmentCount(String name) {
        TenantProvisioner.validateName(name);
        var settings = settings(name);
        try (var connection = DriverManager.getConnection(
                settings.url() + "&connectTimeout=3000&socketTimeout=4000",
                settings.application().username(), settings.application().password())) {
            connection.setReadOnly(true);
            return countAppointments(connection);
        } catch (SQLException error) {
            // Do not expose connection details or misrepresent an unavailable database as empty.
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Appointment count unavailable");
        }
    }

    CompanyActivation.View activation(PlatformController.Company company, boolean kit) {
        String name = company.database();
        TenantProvisioner.validateName(name);
        var settings = settings(name);
        try (var connection = DriverManager.getConnection(
                settings.url() + "&connectTimeout=3000&socketTimeout=4000",
                settings.application().username(), settings.application().password())) {
            connection.setReadOnly(true);
            return CompanyActivation.read(connection, company, kit);
        } catch (SQLException | org.springframework.dao.DataAccessException error) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Activation unavailable");
        }
    }

    static long countAppointments(Connection connection) throws SQLException {
        try (var statement = connection.prepareStatement("SELECT COUNT(*) FROM appointment")) {
            statement.setQueryTimeout(3);
            try (var result = statement.executeQuery()) {
                result.next();
                return result.getLong(1);
            }
        }
    }

    void provisionAndMigrate(String name) {
        TenantProvisioner.validateName(name);
        var settings = settings(name);
        var migration = migrationCredentials(name);
        if (!environment.containsProperty(prefix(name) + "host")) {
            provisioner.create(name, settings.application(), migration);
        }
        migrate(settings, migration);
    }

    private TenantProvisioner.Credentials migrationCredentials(String name) {
        String prefix = prefix(name);
        if (!environment.containsProperty(prefix + "host")) return provisioner.credentials(name, "mig");
        return new TenantProvisioner.Credentials(environment.getRequiredProperty(prefix + "migration-user"),
                environment.getRequiredProperty(prefix + "migration-password"));
    }

    private void migrate(Settings settings, TenantProvisioner.Credentials migration) {
        Flyway.configure().dataSource(settings.url(), migration.username(), migration.password())
                .locations("classpath:db/tenant").load().migrate();
    }

    private Settings settings(String name) {
        String prefix = prefix(name);
        if (!environment.containsProperty(prefix + "host")) {
            return new Settings(provisioner.url(name), provisioner.credentials(name, "app"));
        }
        return new Settings(TenantProvisioner.jdbcUrl(environment.getRequiredProperty(prefix + "host"), name,
                environment.getProperty(prefix + "ssl-mode", "VERIFY_IDENTITY")),
                new TenantProvisioner.Credentials(environment.getRequiredProperty(prefix + "user"),
                        environment.getRequiredProperty(prefix + "password")));
    }

    private String prefix(String name) {
        return "citaflow.tenants." + name + ".";
    }

    private TenantDatabase connect(String name) {
        if (databases.size() >= environment.getProperty("citaflow.max-tenant-pools", Integer.class, 32)) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Tenant connection pool limit reached");
        }

        var settings = settings(name);
        migrate(settings, migrationCredentials(name));
        HikariDataSource pool = new HikariDataSource();
        pool.setJdbcUrl(settings.url());
        pool.setUsername(settings.application().username());
        pool.setPassword(settings.application().password());
        pool.setMaximumPoolSize(4);
        pool.setMinimumIdle(0);
        pool.setConnectionTimeout(4000);
        var transaction = new TransactionTemplate(new DataSourceTransactionManager(pool));
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        return new TenantDatabase(pool, JdbcClient.create(pool), transaction);
    }

    @PreDestroy
    synchronized void close() {
        databases.values().forEach(database -> database.pool().close());
    }

    private record Settings(String url, TenantProvisioner.Credentials application) {}

    record TenantDatabase(HikariDataSource pool, JdbcClient jdbc, TransactionTemplate transaction) {}
}
