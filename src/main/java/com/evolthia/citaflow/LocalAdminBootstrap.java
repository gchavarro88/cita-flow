package com.evolthia.citaflow;

import jakarta.validation.Validator;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.support.TransactionTemplate;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "citaflow.auth.mode", havingValue = "local", matchIfMissing = true)
class LocalAdminBootstrap {
    @Bean
    ApplicationRunner superAdminBootstrap(LocalAccounts accounts, TransactionTemplate transactions,
                                          Validator validator,
                                          @Value("${CITAFLOW_SUPER_ADMIN_EMAIL:}") String email,
                                          @Value("${CITAFLOW_SUPER_ADMIN_PASSWORD:}") String password) {
        return arguments -> {
            if ((email.isBlank() && password.isBlank())
                    || accounts.findBySubject(LocalAccounts.SUPER_SUBJECT).isPresent()) {
                return;
            }
            var credentials = new LocalAccounts.Credentials(email, "Super Admin", password);
            if (!validator.validate(credentials).isEmpty()) {
                throw new IllegalStateException("Invalid bootstrap super admin credentials");
            }
            transactions.executeWithoutResult(status -> accounts.create(LocalAccounts.SUPER_SUBJECT, credentials, true));
        };
    }
}
