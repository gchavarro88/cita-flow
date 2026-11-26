package com.evolthia.citaflow;

import com.evolthia.citaflow.persistence.master.CompanyRepository;
import com.evolthia.citaflow.persistence.tenant.CustomerRepository;
import jakarta.persistence.EntityManagerFactory;
import javax.sql.DataSource;
import java.util.Map;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.jdbc.DataSourceProperties;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.orm.jpa.LocalContainerEntityManagerFactoryBean;
import org.springframework.orm.jpa.vendor.HibernateJpaVendorAdapter;
import org.springframework.transaction.support.TransactionTemplate;
import com.zaxxer.hikari.HikariDataSource;

@Configuration(proxyBeanMethods = false)
class JpaConfiguration {
    @Bean
    @Primary
    @ConfigurationProperties("spring.datasource.hikari")
    HikariDataSource dataSource(DataSourceProperties properties) {
        return properties.initializeDataSourceBuilder().type(HikariDataSource.class).build();
    }

    @Configuration(proxyBeanMethods = false)
    @EnableJpaRepositories(basePackageClasses = CompanyRepository.class)
    static class Master {
        @Bean
        @Primary
        LocalContainerEntityManagerFactoryBean entityManagerFactory(DataSource dataSource) {
            return factory("master", dataSource, CompanyRepository.class);
        }

        @Bean
        @Primary
        JpaTransactionManager transactionManager(@Qualifier("entityManagerFactory") EntityManagerFactory factory) {
            return new JpaTransactionManager(factory);
        }

        @Bean
        TransactionTemplate transactionTemplate(@Qualifier("transactionManager") JpaTransactionManager manager) {
            return new TransactionTemplate(manager);
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableJpaRepositories(basePackageClasses = CustomerRepository.class,
            entityManagerFactoryRef = "tenantEntityManagerFactory", transactionManagerRef = "tenantTransactionManager")
    static class Tenant {
        @Bean(defaultCandidate = false)
        TenantDataSource tenantDataSource(TenantRegistry registry) {
            return new TenantDataSource(registry);
        }

        @Bean
        LocalContainerEntityManagerFactoryBean tenantEntityManagerFactory(
                @Qualifier("tenantDataSource") TenantDataSource dataSource) {
            return factory("tenant", dataSource, CustomerRepository.class);
        }

        @Bean
        JpaTransactionManager tenantTransactionManager(
                @Qualifier("tenantEntityManagerFactory") EntityManagerFactory factory) {
            return new JpaTransactionManager(factory);
        }
    }

    private static LocalContainerEntityManagerFactoryBean factory(String name, DataSource dataSource, Class<?> model) {
        var factory = new LocalContainerEntityManagerFactoryBean();
        factory.setPersistenceUnitName(name);
        factory.setDataSource(dataSource);
        factory.setPackagesToScan(model.getPackageName());
        factory.setJpaVendorAdapter(new HibernateJpaVendorAdapter());
        factory.setJpaPropertyMap(Map.of(
                "hibernate.dialect", "org.hibernate.dialect.MySQLDialect",
                "hibernate.boot.allow_jdbc_metadata_access", false,
                "hibernate.hbm2ddl.auto", "none",
                "hibernate.jdbc.time_zone", "UTC",
                "hibernate.connection.handling_mode", "DELAYED_ACQUISITION_AND_HOLD",
                "hibernate.cache.use_second_level_cache", false,
                "hibernate.cache.use_query_cache", false));
        return factory;
    }
}
