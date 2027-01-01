package com.evolthia.citaflow;

import com.evolthia.citaflow.persistence.master.*;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/v1")
class PlatformController {
    private final JdbcClient master;
    private final CompanyRepository companies;
    private final AccountRepository accounts;
    private final TenantRegistry registry;
    private final TransactionTemplate transactions;
    private final String superAdmin;
    private final LocalAccounts localAccounts;
    private final boolean localAuth;

    private final AppointmentEmails emails;
    private final CompanyActivation.Confirmations activationConfirmations = new CompanyActivation.Confirmations();

    PlatformController(JdbcClient master, TenantRegistry registry, TransactionTemplate transactions,
                       CompanyRepository companies, AccountRepository accounts,
                       @Value("${citaflow.super-admin-subject:}") String superAdmin,
                       LocalAccounts localAccounts, AppointmentEmails emails, @Value("${citaflow.auth.mode:local}") String mode) {
        this.master = master;
        this.companies = companies;
        this.accounts = accounts;
        this.registry = registry;
        this.transactions = transactions;
        this.superAdmin = superAdmin;
        this.localAccounts = localAccounts;
        this.emails = emails;
        this.localAuth = "local".equals(mode);
    }

    @GetMapping("/me")
    Map<String, Object> me(@AuthenticationPrincipal Jwt token) {
        if (isSuperAdmin(token)) {
            return Map.of("subject", token.getSubject(), "platformRole", "SUPER_ADMIN");
        }
        Long id = account(token);
        return Map.of("accountId", id, "memberships", master.sql("""
                SELECT c.slug, m.role FROM membership m JOIN company c ON c.id = m.company_id
                WHERE m.account_id = ? AND c.status = 'ACTIVE' ORDER BY c.slug, m.role
                """).param(id).query().listOfRows());
    }

    @GetMapping("/companies/{slug}/subscription")
    Memberships.View subscription(@PathVariable String slug, @AuthenticationPrincipal Jwt token) {
        var company = registeredCompany(slug, true);
        access(company, token).requireAdmin();
        return master.sql(Memberships.QUERY + " WHERE c.id = ?").param(company.id())
                .query(Memberships::row).single().subscription();
    }

    @GetMapping("/platform/companies")
    List<Memberships.CompanyRow> companies(@AuthenticationPrincipal Jwt token) {
        requireSuperAdmin(token);
        return master.sql(Memberships.QUERY + " ORDER BY c.id LIMIT 200").query(Memberships::row).list();
    }

    record AppointmentCount(long count) {}

    @GetMapping("/platform/companies/{slug}/appointment-count")
    AppointmentCount appointmentCount(@PathVariable String slug, @AuthenticationPrincipal Jwt token) {
        requireSuperAdmin(token);
        // Resolve the registered database server-side, including inactive companies.
        var company = registeredCompany(slug, false);
        return new AppointmentCount(registry.appointmentCount(company.database()));
    }

    record StatusChange(@NotBlank @Pattern(regexp = "ACTIVE|INACTIVE") String status) {}

    @PutMapping("/platform/companies/{slug}/status")
    StatusChange updateStatus(@PathVariable String slug, @AuthenticationPrincipal Jwt token,
                              @Valid @RequestBody StatusChange input) {
        requireSuperAdmin(token);
        return transactions.execute(tx -> {
            var company = registeredCompany(slug, false);
            boolean deactivate = "INACTIVE".equals(input.status());
            int changed = master.sql("UPDATE company SET status = ? WHERE id = ? AND status = ?")
                    .params(input.status(), company.id(), deactivate ? "ACTIVE" : "INACTIVE").update();
            if (changed != 1) throw new ResponseStatusException(HttpStatus.CONFLICT, "Company status changed");
            if (deactivate) {
                master.sql("DELETE FROM browser_session WHERE company_slug = ?")
                        .param(company.slug()).update();
            }
            audit(token, company, deactivate ? "DEACTIVATED" : "REACTIVATED");
            return input;
        });
    }

    @PostMapping("/platform/companies/{slug}/subscription/preview")
    Memberships.View preview(@PathVariable String slug, @AuthenticationPrincipal Jwt token,
                             @RequestBody Memberships.Change change) {
        requireSuperAdmin(token);
        var company = registeredCompany(slug, true);
        var now = Instant.now();
        return Memberships.Period.grant(change, company.zone(), now).view(company.zone(), now);
    }

    @PutMapping("/platform/companies/{slug}/subscription")
    Memberships.View grantSubscription(@PathVariable String slug, @AuthenticationPrincipal Jwt token,
                                       @RequestBody Memberships.Change change) {
        requireSuperAdmin(token);
        var company = registeredCompany(slug, true);
        return withCompanyLock(company, () -> {
            var now = Instant.now();
            var period = Memberships.Period.grant(change, company.zone(), now);
            period.save(master, company.id());
            audit(token, company, "MEMBERSHIP_" + period.planCode() + "_" + change.months().intValue());
            return period.view(company.zone(), now);
        });
    }

    @GetMapping("/platform/companies/{slug}/activation")
    CompanyActivation.View activation(@PathVariable String slug, @AuthenticationPrincipal Jwt token,
                                      @RequestParam(defaultValue = "false") boolean kit) {
        requireSuperAdmin(token);
        var company = registeredCompany(slug, false);
        return registry.activation(company, kit);
    }

    @GetMapping("/platform/companies/{slug}/setup-reminder/preview")
    CompanyActivation.Preview previewSetupReminder(@PathVariable String slug, @AuthenticationPrincipal Jwt token) {
        requireSuperAdmin(token);
        var company = company(slug, true);
        return activationConfirmations.issue(slug, token.getSubject(), setupPreview(company), Instant.now());
    }

    record ReminderConfirmation(@NotBlank String confirmation, boolean confirmed) {}

    @PostMapping("/platform/companies/{slug}/setup-reminder")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void sendSetupReminder(@PathVariable String slug, @AuthenticationPrincipal Jwt token,
                           @Valid @RequestBody ReminderConfirmation input) {
        requireSuperAdmin(token);
        if (!input.confirmed()) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Confirmation required");
        var company = company(slug, true);
        var preview = setupPreview(company);
        activationConfirmations.consume(slug, token.getSubject(), preview, input.confirmation(), Instant.now());
        emails.sendSetupReminder(company, preview);
        audit(token, company, "SETUP_REMINDER_SENT");
    }

    @GetMapping("/platform/companies/{slug}/flyer/preview")
    CompanyActivation.Preview previewActivationFlyer(@PathVariable String slug, @AuthenticationPrincipal Jwt token) {
        requireSuperAdmin(token);
        var company = company(slug, true);
        return activationConfirmations.issue(slug, token.getSubject(), flyerPreview(company), Instant.now());
    }

    record FlyerConfirmation(@NotBlank String confirmation, boolean confirmed,
                             @NotBlank @Size(max = 4_500_000) String png) {}

    @PostMapping("/platform/companies/{slug}/flyer")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void sendActivationFlyer(@PathVariable String slug, @AuthenticationPrincipal Jwt token,
                             @Valid @RequestBody FlyerConfirmation input) {
        requireSuperAdmin(token);
        if (!input.confirmed()) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Confirmation required");
        var company = company(slug, true);
        var preview = flyerPreview(company);
        byte[] png = CompanyActivation.validateFlyer(input.png(), preview.link());
        activationConfirmations.consume(slug, token.getSubject(), preview, input.confirmation(), Instant.now());
        emails.sendActivationFlyer(company, preview, png);
        audit(token, company, "ACTIVATION_FLYER_SENT");
    }

    private CompanyActivation.Preview flyerPreview(Company company) {
        var view = registry.activation(company, false);
        if (view.demo() && !"master-barber".equals(company.slug())) throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "Demo company is excluded");
        var admin = setupRecipient(company);
        return CompanyActivation.flyerPreview(company, view, admin.email(), admin.name());
    }

    private CompanyActivation.Preview setupPreview(Company company) {
        var view = registry.activation(company, false);
        if (view.demo() && !"master-barber".equals(company.slug())) throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "Demo company is excluded");
        var admin = setupRecipient(company);
        return CompanyActivation.preview(company, view, admin.email(), admin.name());
    }

    private ReminderRecipient setupRecipient(Company company) {
        return master.sql("""
                SELECT l.email, l.display_name
                FROM membership m
                JOIN account a ON a.id = m.account_id
                JOIN local_credential l ON l.account_id = a.id
                JOIN company c ON c.id = m.company_id
                WHERE c.id = ? AND m.role = 'COMPANY_ADMIN' AND a.enabled = TRUE AND l.email <> ''
                ORDER BY (a.subject = c.initial_admin_subject) DESC, a.id
                LIMIT 1
                """).param(company.id())
                .query((rs, row) -> new ReminderRecipient(rs.getString("email"), rs.getString("display_name")))
                .optional().orElseThrow(() -> new ResponseStatusException(
                        HttpStatus.UNPROCESSABLE_ENTITY, "Company has no active administrator with an email address"));
    }

    private record ReminderRecipient(String email, String name) {}

    @PostMapping("/platform/companies")
    Company provision(@AuthenticationPrincipal Jwt token, @Valid @RequestBody CompanyRequest request) {
        requireSuperAdmin(token);
        try {
            ZoneId.of(request.timeZone());
            java.util.Currency.getInstance(request.currency());
        } catch (DateTimeException | IllegalArgumentException exception) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid time zone or currency");
        }
        if (localAuth ? request.admin() == null || request.adminSubject() != null
                : request.admin() != null || request.adminSubject() == null || request.adminSubject().isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Provide the initial admin for the configured authentication mode");
        }
        String adminSubject = localAuth ? "citaflow:company:" + request.slug() : request.adminSubject();
        String database = "citaflow_tenant_" + request.slug().replace('-', '_');
        Company company = transactions.execute(status -> {
            master.sql("""
                    INSERT INTO company (slug, name, zone_id, currency, database_name, initial_admin_subject)
                    VALUES (?, ?, ?, ?, ?, ?) ON DUPLICATE KEY UPDATE id = id
                    """).params(request.slug(), request.name(), request.timeZone(), request.currency(), database, adminSubject).update();
            Company registered = registeredCompany(request.slug(), false);
            if (master.sql("SELECT status FROM company WHERE id = ?").param(registered.id())
                    .query(String.class).single().equals("INACTIVE")) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "Reactivate the existing company");
            }
            String initialAdmin = master.sql("SELECT initial_admin_subject FROM company WHERE id = ?")
                    .param(registered.id()).query(String.class).single();
            if (!initialAdmin.equals(adminSubject) || !registered.name().equals(request.name()) || !registered.zone().equals(request.timeZone())
                    || !registered.currency().equals(request.currency())) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "Company parameters differ from registration");
            }
            if (localAuth) {
                localAccounts.create(adminSubject, request.admin(), false);
            }
            if (!registered.active()) {
                audit(token, registered, "PROVISION_ATTEMPT");
            }
            return registered;
        });

        if (!Objects.requireNonNull(company).active()) {
            registry.provisionAndMigrate(company.database());
            registry.database(company.database()).jdbc().sql("SELECT id FROM service LIMIT 0").query().listOfRows();
        }
        return transactions.execute(status -> {
            int activated = master.sql("""
                    UPDATE company SET status = 'ACTIVE', onboarding_state = 'GUIDED' WHERE id = ? AND status = 'PROVISIONING'
                    """).param(company.id()).update();
            if (activated == 1) {
                var activation = Instant.now();
                grant(company, adminSubject, Role.COMPANY_ADMIN,
                        localAuth ? request.admin().password() : null);
                Memberships.Period.trialAt(activation).save(master, company.id());
                audit(token, company, "ACTIVATED");
            }
            return registeredCompany(request.slug(), true);
        });
    }

    Company company(String slug, boolean activeOnly) {
        var company = registeredCompany(slug, activeOnly);
        Memberships.requireCurrent(Memberships.expiry(master, slug), Instant.now());
        return company;
    }

    // Every staff registration path and plan change acquires the same database row lock.
    // This is per tenant and works across multiple application instances.
    <T> T withCompanyLock(Company company, java.util.function.Supplier<T> operation) {
        return transactions.execute(status -> {
            var current = master.sql("SELECT status FROM company WHERE id = ? FOR UPDATE")
                    .param(company.id()).query(String.class).optional().orElse("");
            if (!"ACTIVE".equals(current)) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Company not found");
            return operation.get();
        });
    }

    <T> T withEmployeeSeat(Company company, String subject, java.util.function.Supplier<T> registration) {
        return withCompanyLock(company, () -> {
            Memberships.requireCurrent(Memberships.expiry(master, company.slug()), Instant.now());
            var plan = Memberships.currentPlan(master, company.id());
            var db = registry.database(company.database()).jdbc();
            // Count actual professional records, including the owner if registered as a professional,
            // once per account. Disabling availability does not create additional paid seats.
            var account = master.sql("SELECT id FROM account WHERE subject = ?").param(subject)
                    .query(Long.class).optional().orElse(null);
            boolean existing = account != null && db.sql("SELECT COUNT(*) FROM employee WHERE account_id = ?")
                    .param(account).query(Long.class).single() > 0;
            long count = db.sql("SELECT COUNT(*) FROM employee").query(Long.class).single();
            Memberships.requireEmployeeSeat(plan, count, existing);
            return registration.get();
        });
    }

    Company registeredCompany(String slug, boolean activeOnly) {
        return companies.findBySlug(slug)
                .filter(company -> !activeOnly || "ACTIVE".equals(company.status()))
                .map(company -> new Company(company.id(), company.slug(), company.name(), company.zone(),
                        company.currency(), company.database(), "ACTIVE".equals(company.status())))
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Company not found"));
    }

    Access access(Company company, Jwt token) {
        boolean platform = isSuperAdmin(token);
        if (platform) {
            audit(token, company, "TENANT_ACCESS");
            return new Access(null, List.of(Role.COMPANY_ADMIN));
        }
        if (nativeToken(token) && !company.slug().equals(token.getClaimAsString("company"))) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        Long id = account(token);
        List<Role> roles = master.sql("SELECT role FROM membership WHERE company_id = ? AND account_id = ?")
                .params(company.id(), id).query(Role.class).list();
        if (nativeToken(token)) {
            roles = roles.stream().filter(role -> role.name().equals(token.getClaimAsString("role"))).toList();
        }
        if (roles.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        return new Access(id, roles);
    }

    long grant(Company company, String subject, Role role) {
        return grant(company, subject, role, null);
    }

    long grant(Company company, String subject, Role role, String initialPassword) {
        return grant(company, subject, role, initialPassword, true);
    }

    long grant(Company company, String subject, Role role, String initialPassword, boolean notify) {
        master.sql("INSERT INTO account (subject) VALUES (?) ON DUPLICATE KEY UPDATE id = id")
                .param(subject).update();
        Long id = master.sql("SELECT id FROM account WHERE subject = ? AND enabled = TRUE")
                .param(subject).query(Long.class).optional()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT, "Account is disabled"));
        int inserted = master.sql("""
                INSERT IGNORE INTO membership (company_id, account_id, role) VALUES (?, ?, ?)
                """).params(company.id(), id, role.name()).update();
        if (notify && inserted == 1 && localAuth && (role == Role.COMPANY_ADMIN || role == Role.EMPLOYEE)) {
            localAccounts.findBySubject(subject).ifPresent(identity ->
                    emails.accountCreated(company, identity.email(), identity.name(), role,
                            localAccounts.matchesPassword(identity, initialPassword) ? initialPassword : null));
        }
        return id;
    }

    private void audit(Jwt token, Company company, String action) {
        master.sql("INSERT INTO platform_audit (actor, company_id, action) VALUES (?, ?, ?)")
                .params(token.getSubject(), company.id(), action).update();
    }

    private boolean nativeToken(Jwt token) {
        return localAuth && LocalTokenConfiguration.ISSUER.equals(token.getClaimAsString("iss"));
    }

    private boolean isSuperAdmin(Jwt token) {
        if (nativeToken(token)) {
            return "SUPER_ADMIN".equals(token.getClaimAsString("role")) && localAccounts.findBySubject(token.getSubject())
                    .filter(account -> account.enabled() && account.superAdmin()).isPresent();
        }
        return !localAuth && !superAdmin.isBlank() && superAdmin.equals(token.getSubject());
    }

    void requireSuperAdmin(Jwt token) {
        if (!isSuperAdmin(token)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
    }

    private Long account(Jwt token) {
        if (token.getSubject() == null || token.getSubject().isBlank()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        return accounts.findBySubjectAndEnabledTrue(token.getSubject()).map(AccountEntity::id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.FORBIDDEN));
    }

    enum Role { COMPANY_ADMIN, EMPLOYEE, CUSTOMER }

    record Company(long id, String slug, String name, String zone, String currency, String database, boolean active) {}

    record Access(Long account, List<Role> roles) {
        boolean admin() {
            return roles.contains(Role.COMPANY_ADMIN);
        }

        void requireCompanyAdmin() {
            requireAdmin();
            // Platform-wide access has no tenant membership account.
            if (account == null) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }

        void requireAdmin() {
            if (!admin()) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN);
            }
        }
    }

    record CompanyRequest(@NotBlank @Pattern(regexp = "[a-z0-9]+(?:-[a-z0-9]+)*") @Size(max = 48) String slug,
                          @NotBlank @Size(max = 160) String name, @NotBlank @Size(max = 64) String timeZone,
                          @NotBlank @Pattern(regexp = "[A-Z]{3}") String currency,
                          @Size(max = 255) String adminSubject, @Valid LocalAccounts.Credentials admin) {}
}
