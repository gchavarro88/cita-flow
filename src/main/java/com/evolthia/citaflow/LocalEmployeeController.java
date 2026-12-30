package com.evolthia.citaflow;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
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
        register(slug, jwt, request, true);
    }

    @PostMapping("/onboarding")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void onboarding(@PathVariable String slug, @AuthenticationPrincipal Jwt jwt,
                    @Valid @RequestBody NewEmployee request) {
        register(slug, jwt, request, false);
    }

    private void register(String slug, Jwt jwt, NewEmployee request, boolean notify) {
        var company = platform.company(slug, true);
        var access = platform.access(company, jwt);
        if (notify) access.requireAdmin();
        else access.requireCompanyAdmin();

        var credentials = request.credentials();
        var identity = slug + ":" + LocalAccounts.normalize(credentials.email());
        var subject = "citaflow:employee:" + UUID.nameUUIDFromBytes(identity.getBytes(StandardCharsets.UTF_8));

        // Keep the same account ID on retry. Login is enabled by granting the role after the tenant write.
        long account = masterTransaction.execute(status -> accounts.create(subject, credentials, false));
        catalog.saveEmployee(company.database(), account,
                new OperationsController.Employee(subject, credentials.name(), request.specialization(), request.phone()));
        platform.grant(company, subject, PlatformController.Role.EMPLOYEE, credentials.password(), notify);
    }

    record NewEmployee(@NotNull @Valid LocalAccounts.Credentials credentials,
                       @Size(max = 160) String specialization,
                       @Pattern(regexp = "\\+?[1-9][0-9]{6,14}") String phone) {}
}
