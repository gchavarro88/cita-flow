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
@RequestMapping("/api/v1/companies/{slug}/users")
@ConditionalOnProperty(name = "citaflow.auth.mode", havingValue = "local", matchIfMissing = true)
class LocalUserController {
    private final PlatformController platform;
    private final LocalAccounts accounts;
    private final CatalogService catalog;
    private final TransactionTemplate transactions;

    LocalUserController(PlatformController platform, LocalAccounts accounts, CatalogService catalog,
                        TransactionTemplate transactions) {
        this.platform = platform;
        this.accounts = accounts;
        this.catalog = catalog;
        this.transactions = transactions;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    User create(@PathVariable String slug, @AuthenticationPrincipal Jwt token, @Valid @RequestBody NewUser input) {
        var company = platform.company(slug, true);
        platform.access(company, token).requireAdmin();

        String email = LocalAccounts.normalize(input.credentials().email());
        String subject = "citaflow:user:" + UUID.nameUUIDFromBytes((company.id() + ":" + email)
                .getBytes(StandardCharsets.UTF_8));
        long id = java.util.Objects.requireNonNull(
                transactions.execute(status -> accounts.create(subject, input.credentials(), false)));

        if (input.role() == Role.EMPLOYEE) {
            catalog.saveEmployee(company.database(), id,
                    new OperationsController.Employee(subject, input.credentials().name(), input.specialization(), null));
        }
        transactions.executeWithoutResult(status -> platform.grant(company, subject,
                PlatformController.Role.valueOf(input.role().name()), input.credentials().password()));
        return new User(id, subject, email, input.role());
    }

    enum Role { COMPANY_ADMIN, EMPLOYEE }
    record NewUser(@NotNull @Valid LocalAccounts.Credentials credentials, @NotNull Role role,
                   @Size(max = 160) String specialization) {}
    record User(long id, String subject, String email, Role role) {}
}
