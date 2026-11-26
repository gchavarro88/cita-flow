package com.evolthia.citaflow;

import com.evolthia.citaflow.PlatformController.Role;
import com.evolthia.citaflow.TenantRegistry.TenantDatabase;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalTime;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/v1/companies/{slug}")
class OperationsController {
    private final PlatformController platform;
    private final TenantRegistry registry;
    private final CatalogService catalog;

    OperationsController(PlatformController platform, TenantRegistry registry, CatalogService catalog) {
        this.platform = platform;
        this.registry = registry;
        this.catalog = catalog;
    }

    @GetMapping("/customers")
    List<CatalogService.CustomerView> customers(@PathVariable String slug, @AuthenticationPrincipal Jwt jwt) {
        return catalog.customers(adminCompany(slug, jwt).database());
    }

    @PostMapping("/customers")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void customer(@PathVariable String slug, @AuthenticationPrincipal Jwt jwt, @Valid @RequestBody Profile profile) {
        var company = adminCompany(slug, jwt);
        Long account = profile.subject() == null ? null : platform.grant(company, profile.subject(), Role.CUSTOMER);
        catalog.saveCustomer(company.database(), account, profile);
    }

    @GetMapping("/employees")
    List<CatalogService.EmployeeView> employees(@PathVariable String slug, @AuthenticationPrincipal Jwt jwt) {
        return catalog.employees(adminCompany(slug, jwt).database());
    }

    @PostMapping("/employees")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void employee(@PathVariable String slug, @AuthenticationPrincipal Jwt jwt, @Valid @RequestBody Employee employee) {
        var company = adminCompany(slug, jwt);
        long account = platform.grant(company, employee.subject(), Role.EMPLOYEE);
        catalog.saveEmployee(company.database(), account, employee);
    }

    @PostMapping("/categories")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void category(@PathVariable String slug, @AuthenticationPrincipal Jwt jwt, @Valid @RequestBody Category category) {
        catalog.createCategory(adminCompany(slug, jwt).database(), category.name());
    }

    @GetMapping("/categories")
    List<CatalogService.CategoryView> categories(@PathVariable String slug, @AuthenticationPrincipal Jwt jwt) {
        return catalog.categories(adminCompany(slug, jwt).database());
    }

    @PostMapping("/services")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void service(@PathVariable String slug, @AuthenticationPrincipal Jwt jwt, @Valid @RequestBody Service service) {
        catalog.createService(adminCompany(slug, jwt).database(), service);
    }

    @PutMapping("/employees/{employeeId}/services/{serviceId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void assign(@PathVariable String slug, @PathVariable long employeeId, @PathVariable long serviceId,
                @AuthenticationPrincipal Jwt jwt) {
        registry.database(adminCompany(slug, jwt).database()).jdbc().sql("""
                INSERT INTO employee_service (employee_id, service_id) VALUES (?, ?)
                ON DUPLICATE KEY UPDATE service_id = service_id
                """).params(employeeId, serviceId).update();
    }

    @GetMapping("/employees/{employeeId}/schedule")
    List<Map<String, Object>> schedule(@PathVariable String slug, @PathVariable long employeeId,
                                      @AuthenticationPrincipal Jwt jwt) {
        var db = workforce(slug, employeeId, jwt);
        return db.jdbc().sql("""
                SELECT weekday, starts, ends FROM employee_schedule WHERE employee_id = ? ORDER BY weekday
                """).param(employeeId).query().listOfRows();
    }

    @PutMapping("/employees/{employeeId}/schedule/{day}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void schedule(@PathVariable String slug, @PathVariable long employeeId, @PathVariable int day,
                  @AuthenticationPrincipal Jwt jwt, @Valid @RequestBody Shift shift) {
        var db = workforce(slug, employeeId, jwt);
        if (day < 1 || day > 7 || !shift.end().isAfter(shift.start())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid working hours");
        }
        db.transaction().executeWithoutResult(status -> {
            lockEmployee(db.jdbc(), employeeId);
            db.jdbc().sql("""
                    INSERT INTO employee_schedule (employee_id, weekday, starts, ends)
                    VALUES (?, ?, ?, ?) ON DUPLICATE KEY UPDATE starts = ?, ends = ?
                    """).params(employeeId, day, shift.start(), shift.end(), shift.start(), shift.end()).update();
        });
    }

    @PostMapping("/employees/{employeeId}/time-off")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void timeOff(@PathVariable String slug, @PathVariable long employeeId, @AuthenticationPrincipal Jwt jwt,
                 @Valid @RequestBody TimeOff request) {
        var db = workforce(slug, employeeId, jwt);
        if (!request.end().isAfter(request.start())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid time off");
        }
        db.transaction().executeWithoutResult(status -> {
            lockEmployee(db.jdbc(), employeeId);
            if (BookingService.overlaps(db.jdbc(), employeeId, request.start(), request.end(), 0)) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "Time off overlaps an appointment");
            }
            db.jdbc().sql("INSERT INTO employee_time_off (employee_id, starts, ends) VALUES (?, ?, ?)")
                    .params(employeeId, BookingService.utc(request.start()), BookingService.utc(request.end())).update();
        });
    }

    static void lockEmployee(JdbcClient jdbc, long id) {
        jdbc.sql("SELECT id FROM employee WHERE id = ? FOR UPDATE").param(id).query(Long.class).optional()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Employee not found"));
    }

    private PlatformController.Company adminCompany(String slug, Jwt jwt) {
        var company = platform.company(slug, true);
        platform.access(company, jwt).requireAdmin();
        return company;
    }

    private TenantDatabase workforce(String slug, long employeeId, Jwt jwt) {
        var company = platform.company(slug, true);
        var access = platform.access(company, jwt);
        var db = registry.database(company.database());
        if (access.admin()) {
            return db;
        }
        if (!access.roles().contains(Role.EMPLOYEE) || !db.jdbc().sql("""
                SELECT EXISTS (SELECT 1 FROM employee WHERE id = ? AND account_id = ?)
                """).params(employeeId, access.account()).query(Boolean.class).single()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        return db;
    }

    record Category(@NotBlank @Size(max = 160) String name) {}
    record Service(@Positive Long categoryId, @NotBlank @Size(max = 160) String name,
                   @NotNull @PositiveOrZero @Digits(integer = 10, fraction = 2) BigDecimal price,
                   @NotNull @Min(5) @Max(480) Integer durationMinutes) {}
    record Employee(@NotBlank @Size(max = 255) String subject, @NotBlank @Size(max = 160) String name,
                    @Size(max = 160) String specialization) {}
    record Profile(@Pattern(regexp = "(?s).*\\S.*") @Size(max = 255) String subject,
                   @NotBlank @Size(max = 160) String name, @Email @Size(max = 254) String email,
                   @Size(max = 40) String phone) {}
    record Shift(@NotNull LocalTime start, @NotNull LocalTime end) {}
    record TimeOff(@NotNull Instant start, @NotNull Instant end) {}
}
