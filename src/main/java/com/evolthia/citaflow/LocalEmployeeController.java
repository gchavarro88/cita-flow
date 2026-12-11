package com.evolthia.citaflow;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/companies/{slug}/employees")
@ConditionalOnProperty(name = "citaflow.auth.mode", havingValue = "local", matchIfMissing = true)
class LocalEmployeeController {
    private final PlatformController platform;
    private final LocalAccounts accounts;
    private final CatalogService catalog;
    private final TransactionTemplate masterTransaction;

    LocalEmployeeController(PlatformController platform, LocalAccounts accounts, CatalogService catalog,
                            TransactionTemplate masterTransaction) {
        this.platform = platform;
        this.accounts = accounts;
        this.catalog = catalog;
        this.masterTransaction = masterTransaction;
    }

    @PostMapping("/local")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void create(@PathVariable String slug, @AuthenticationPrincipal Jwt jwt,
                @Valid @RequestBody NewEmployee request) {
        var company = platform.company(slug, true);
        platform.access(company, jwt).requireAdmin();

        var credentials = request.credentials();
        var identity = slug + ":" + LocalAccounts.normalize(credentials.email());
        var subject = "citaflow:employee:" + UUID.nameUUIDFromBytes(identity.getBytes(StandardCharsets.UTF_8));

        // Keep the same account ID on retry. Login is enabled by granting the role after the tenant write.
        long account = masterTransaction.execute(status -> accounts.create(subject, credentials, false));
        catalog.saveEmployee(company.database(), account,
                new OperationsController.Employee(subject, credentials.name(), request.specialization()));
        platform.grant(company, subject, PlatformController.Role.EMPLOYEE, credentials.password());
    }

    record NewEmployee(@NotNull @Valid LocalAccounts.Credentials credentials,
                       @Size(max = 160) String specialization) {}
}
