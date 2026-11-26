package com.evolthia.citaflow;

import com.zaxxer.hikari.HikariDataSource;
import jakarta.annotation.PreDestroy;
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
    private final Map<String, TenantDatabase> databases = new HashMap<>();

    TenantRegistry(Environment environment) {
        this.environment = environment;
    }

    synchronized TenantDatabase database(String name) {
        if (!name.matches("citaflow_tenant_[a-z0-9_]{1,48}")) {
            throw new IllegalArgumentException("Invalid tenant database name");
        }
        return databases.computeIfAbsent(name, this::connect);
    }

    void migrate(String name) {
        String prefix = "citaflow.tenants." + name + ".";
        Flyway.configure().dataSource(url(name), environment.getRequiredProperty(prefix + "migration-user"),
                        environment.getRequiredProperty(prefix + "migration-password"))
                .locations("classpath:db/tenant").load().migrate();
    }

    private String url(String name) {
        String prefix = "citaflow.tenants." + name + ".";
        String host = environment.getRequiredProperty(prefix + "host");
        if (!host.matches("[a-zA-Z0-9.-]+(:[0-9]{1,5})?")) {
            throw new IllegalStateException("Invalid tenant host configuration");
        }
        return "jdbc:mysql://" + host + "/" + name + "?connectionTimeZone=UTC"
                + "&forceConnectionTimeZoneToSession=true&sslMode="
                + environment.getProperty(prefix + "ssl-mode", "VERIFY_IDENTITY");
    }

    private TenantDatabase connect(String name) {
        if (databases.size() >= environment.getProperty("citaflow.max-tenant-pools", Integer.class, 32)) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Tenant connection pool limit reached");
        }

        String prefix = "citaflow.tenants." + name + ".";
        HikariDataSource pool = new HikariDataSource();
        pool.setJdbcUrl(url(name));
        pool.setUsername(environment.getRequiredProperty(prefix + "user"));
        pool.setPassword(environment.getRequiredProperty(prefix + "password"));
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

    record TenantDatabase(HikariDataSource pool, JdbcClient jdbc, TransactionTemplate transaction) {}
}
