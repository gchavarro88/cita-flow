package com.evolthia.citaflow;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.function.Supplier;
import org.springframework.jdbc.datasource.AbstractDataSource;

final class TenantDataSource extends AbstractDataSource {
    private final TenantRegistry registry;
    private final ThreadLocal<String> current = new ThreadLocal<>();

    TenantDataSource(TenantRegistry registry) {
        this.registry = registry;
    }

    <T> T within(String database, Supplier<T> operation) {
        String previous = current.get();
        if (previous != null && !previous.equals(database)) {
            throw new IllegalStateException("Cannot switch database within tenant work");
        }
        current.set(database);
        try {
            return operation.get();
        } finally {
            if (previous == null) {
                current.remove();
            }
        }
    }

    @Override
    public Connection getConnection() throws SQLException {
        String database = current.get();
        if (database == null) {
            throw new SQLException("Tenant context required");
        }
        return registry.database(database).pool().getConnection();
    }

    @Override
    public Connection getConnection(String user, String password) throws SQLException {
        throw new java.sql.SQLFeatureNotSupportedException("Credentials are resolved by the tenant registry");
    }
}
