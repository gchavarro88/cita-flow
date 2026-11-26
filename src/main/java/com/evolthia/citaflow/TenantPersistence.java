package com.evolthia.citaflow;

import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

@Component
class TenantPersistence {
    private final TenantDataSource dataSource;
    private final JdbcClient jdbc;
    private final TransactionTemplate write;
    private final TransactionTemplate read;

    TenantPersistence(@Qualifier("tenantDataSource") TenantDataSource dataSource,
                      @Qualifier("tenantTransactionManager") JpaTransactionManager manager) {
        this.dataSource = dataSource;
        this.jdbc = JdbcClient.create(dataSource);
        this.write = new TransactionTemplate(manager);
        this.write.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.read = new TransactionTemplate(manager);
        this.read.setReadOnly(true);
    }

    JdbcClient jdbc() {
        return jdbc;
    }

    <T> T read(String database, Supplier<T> operation) {
        return dataSource.within(database, () -> read.execute(status -> operation.get()));
    }

    <T> T write(String database, Supplier<T> operation) {
        return dataSource.within(database, () -> write.execute(status -> operation.get()));
    }
}
