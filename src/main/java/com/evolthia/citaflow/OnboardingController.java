package com.evolthia.citaflow;

import com.evolthia.citaflow.PlatformController.Company;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/v1/companies/{slug}/onboarding")
class OnboardingController {
    private final PlatformController platform;
    private final TenantRegistry tenants;
    private final JdbcClient master;
    private final CatalogService catalog;

    OnboardingController(PlatformController platform, TenantRegistry tenants, JdbcClient master, CatalogService catalog) {
        this.platform = platform;
        this.tenants = tenants;
        this.master = master;
        this.catalog = catalog;
    }

    private record Admin(Company company, long account) {}

    private Admin admin(String slug, Jwt jwt) {
        var company = platform.company(slug, true);
        var access = platform.access(company, jwt);
        access.requireCompanyAdmin();
        return new Admin(company, access.account());
    }

    record Progress(String name, String zone, String type, String city, int step, String state,
                    long version, boolean ready, Long ownerId) {}

    @GetMapping
    Progress read(@PathVariable String slug, @AuthenticationPrincipal Jwt jwt) {
        var admin = admin(slug, jwt);
        var company = admin.company();
        var db = tenants.database(company.database()).jdbc();
        boolean ready = ready(db);
        var owner = db.sql("SELECT id FROM employee WHERE account_id=?").param(admin.account())
                .query(Long.class).optional().orElse(null);
        return master.sql("""
                SELECT name, business_type, city, onboarding_step, onboarding_state, onboarding_version
                FROM company WHERE id=?
                """).param(company.id()).query((rs, i) -> new Progress(rs.getString(1), company.zone(),
                        rs.getString(2), rs.getString(3), rs.getInt(4), rs.getString(5), rs.getLong(6),
                        ready, owner)).single();
    }

    private boolean ready(JdbcClient db) {
        return db.sql("""
                SELECT EXISTS (SELECT 1 FROM employee e
                    JOIN employee_service es ON es.employee_id=e.id
                    JOIN service s ON s.id=es.service_id
                    JOIN employee_schedule h ON h.employee_id=e.id
                    WHERE e.active AND TIME_TO_SEC(h.ends)-TIME_TO_SEC(h.starts)>=60*s.duration_minutes)
                """).query(Boolean.class).single();
    }

    enum Action { NEXT, BACK, PAUSE, FINISH }
    record Change(@NotNull @PositiveOrZero Long version, @NotNull Action action,
                  @Size(max=160) String name, @Size(max=60) String type, @Size(max=120) String city) {}

    static int advance(int step, Action action, boolean ready) {
        return switch (action) {
            case NEXT -> Math.min(5, step + 1);
            case BACK -> Math.max(1, step - 1);
            case PAUSE -> step;
            case FINISH -> {
                if (step != 5 || !ready) throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY);
                yield 5;
            }
        };
    }

    private static String optional(String value) {
        return value == null || value.isBlank() ? null : value.strip();
    }

    @PutMapping
    @Transactional("transactionManager")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void update(@PathVariable String slug, @AuthenticationPrincipal Jwt jwt, @Valid @RequestBody Change change) {
        var company = admin(slug, jwt).company();
        int step = master.sql("SELECT onboarding_step FROM company WHERE id=? AND onboarding_version=? FOR UPDATE")
                .params(company.id(), change.version()).query(Integer.class).optional()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT));
        int next = advance(step, change.action(), change.action() == Action.FINISH
                && ready(tenants.database(company.database()).jdbc()));
        boolean edit = step == 1 && change.action() == Action.NEXT;
        String state = switch (change.action()) {
            case FINISH -> "DONE";
            case PAUSE -> "PAUSED";
            default -> "GUIDED";
        };
        master.sql("""
                UPDATE company SET onboarding_step=:step, onboarding_state=:state,
                    onboarding_version=onboarding_version+1, name=COALESCE(:name,name),
                    business_type=COALESCE(:type,business_type), city=COALESCE(:city,city)
                WHERE id=:id
                """).param("step", next).param("state", state).param("id", company.id())
                .param("name", edit ? optional(change.name()) : null)
                .param("type", edit ? optional(change.type()) : null)
                .param("city", edit ? optional(change.city()) : null).update();
    }

    record Owner(@NotBlank @Size(max=160) String name) {}

    @PostMapping("/owner")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void owner(@PathVariable String slug, @AuthenticationPrincipal Jwt jwt, @Valid @RequestBody Owner input) {
        var admin = admin(slug, jwt);
        // Booking needs a professional, not an extra login or a second role.
        platform.withEmployeeSeat(admin.company(), jwt.getSubject(), () -> {
            tenants.database(admin.company().database()).jdbc().sql("""
                    INSERT INTO employee(account_id,name) VALUES (?,?) ON DUPLICATE KEY UPDATE id=id
                    """).params(admin.account(), input.name().strip()).update();
            return null;
        });
    }

    @PostMapping("/services")
    @Transactional("transactionManager")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void service(@PathVariable String slug, @AuthenticationPrincipal Jwt jwt,
                 @Valid @RequestBody OperationsController.Service input) {
        var company = admin(slug, jwt).company();
        // Serialize guided additions from multiple administrators of this company.
        master.sql("SELECT id FROM company WHERE id=? FOR UPDATE").param(company.id()).query(Long.class).single();
        var db = tenants.database(company.database()).jdbc();
        if (db.sql("SELECT EXISTS(SELECT 1 FROM service WHERE TRIM(name)=? AND category_id <=> ?)")
                .params(input.name().strip(), input.categoryId()).query(Boolean.class).single()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT);
        }
        catalog.createService(company.database(), input);
    }
}
