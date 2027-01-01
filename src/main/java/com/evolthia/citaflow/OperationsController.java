package com.evolthia.citaflow;

import com.evolthia.citaflow.PlatformController.Role;
import com.evolthia.citaflow.TenantRegistry.TenantDatabase;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.time.LocalTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.format.annotation.DateTimeFormat;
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

    private final LocalAccounts accounts;
    private final AppointmentEmails emails;

    OperationsController(PlatformController platform, TenantRegistry registry, CatalogService catalog,
                         LocalAccounts accounts, AppointmentEmails emails) {
        this.platform = platform;
        this.registry = registry;
        this.catalog = catalog;
        this.accounts = accounts;
        this.emails = emails;
    }

    @PutMapping("/theme")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void saveTheme(@PathVariable String slug, @AuthenticationPrincipal Jwt jwt,
                   @RequestBody CompanyProfile.Theme theme) {
        var company = platform.company(slug, true);
        platform.access(company, jwt).requireCompanyAdmin();
        CompanyProfile.saveTheme(registry.database(company.database()).jdbc(), theme);
    }

    @GetMapping("/profile")
    CompanyProfile.View companyProfile(@PathVariable String slug, @AuthenticationPrincipal Jwt jwt) {
        return CompanyProfile.get(registry.database(adminCompany(slug, jwt).database()).jdbc());
    }

    @PutMapping("/profile")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void saveCompanyProfile(@PathVariable String slug, @AuthenticationPrincipal Jwt jwt,
                            @Valid @RequestBody CompanyProfile.Input input) {
        CompanyProfile.save(registry.database(adminCompany(slug, jwt).database()).jdbc(), input);
    }

    @GetMapping("/appointment-email-templates")
    List<AppointmentEmailTemplates.View> emailTemplates(@PathVariable String slug, @AuthenticationPrincipal Jwt jwt) {
        return AppointmentEmailTemplates.list(registry.database(adminCompany(slug, jwt).database()).jdbc());
    }

    @GetMapping("/appointment-email-templates/{event}/images")
    List<AppointmentEmailTemplates.PreviewImage> emailTemplateImages(@PathVariable String slug,
            @PathVariable AppointmentEmails.Event event, @AuthenticationPrincipal Jwt jwt) {
        return AppointmentEmailTemplates.previewImages(registry.database(adminCompany(slug, jwt).database()).jdbc(), event);
    }

    @PutMapping("/appointment-email-templates/{event}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void saveEmailTemplate(@PathVariable String slug, @PathVariable AppointmentEmails.Event event,
                           @AuthenticationPrincipal Jwt jwt, @Valid @RequestBody AppointmentEmailTemplates.Input input) {
        var database = registry.database(adminCompany(slug, jwt).database());
        database.transaction().executeWithoutResult(status -> AppointmentEmailTemplates.save(database.jdbc(), event, input));
    }

    @PostMapping("/appointment-email-templates/{event}/test")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void testEmailTemplate(@PathVariable String slug, @PathVariable AppointmentEmails.Event event,
                           @AuthenticationPrincipal Jwt jwt, @Valid @RequestBody AppointmentEmailTemplates.Input input) {
        var company = adminCompany(slug, jwt);
        String address = accounts.findBySubject(jwt.getSubject()).filter(LocalAccounts.Identity::enabled)
                .map(LocalAccounts.Identity::email).filter(email -> !email.isBlank())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                        "The administrator account has no email address"));
        var saved = AppointmentEmailTemplates.resolve(registry.database(company.database()).jdbc(), event);
        emails.sendTest(company, address, AppointmentEmailTemplates.draft(event, input, saved.images()), event);
    }

    @DeleteMapping("/appointment-email-templates/{event}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void resetEmailTemplate(@PathVariable String slug, @PathVariable AppointmentEmails.Event event,
                            @AuthenticationPrincipal Jwt jwt) {
        AppointmentEmailTemplates.reset(registry.database(adminCompany(slug, jwt).database()).jdbc(), event);
    }

    @ExceptionHandler(ResponseStatusException.class)
    org.springframework.http.ProblemDetail operationError(ResponseStatusException exception) { return exception.getBody(); }

    @GetMapping("/customers")
    List<CatalogService.CustomerView> customers(@PathVariable String slug, @AuthenticationPrincipal Jwt jwt) {
        return catalog.customers(adminCompany(slug, jwt).database());
    }

    @GetMapping("/assigned-customers")
    List<AssignedCustomer> assignedCustomers(@PathVariable String slug, @AuthenticationPrincipal Jwt jwt) {
        var company = platform.company(slug, true);
        var access = platform.access(company, jwt);
        if (!access.roles().contains(Role.EMPLOYEE)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        var jdbc = registry.database(company.database()).jdbc();
        BookingService.requireEmployeeRecord(jdbc, access);
        // Employees need the company-wide customer list for internal bookings. Only names
        // and identifiers are shared; contact information and customer editing remain admin-only.
        return jdbc.sql("SELECT id, name FROM customer ORDER BY name, id")
                .query((rs, row) -> new AssignedCustomer(rs.getLong("id"), rs.getString("name"))).list();
    }

    @PostMapping("/customers")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void customer(@PathVariable String slug, @AuthenticationPrincipal Jwt jwt, @Valid @RequestBody Profile profile) {
        var company = adminCompany(slug, jwt);
        Long account = profile.subject() == null ? null : platform.grant(company, profile.subject(), Role.CUSTOMER);
        catalog.saveCustomer(company.database(), account, profile);
    }

    @PutMapping("/customers/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void updateCustomer(@PathVariable String slug, @PathVariable long id, @AuthenticationPrincipal Jwt jwt,
                        @Valid @RequestBody CustomerUpdate input) {
        catalog.updateCustomer(adminCompany(slug, jwt).database(), id, input);
    }

    @GetMapping("/employees")
    List<CatalogService.EmployeeView> employees(@PathVariable String slug, @AuthenticationPrincipal Jwt jwt) {
        return catalog.employees(adminCompany(slug, jwt).database());
    }

    @PostMapping("/employees")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void employee(@PathVariable String slug, @AuthenticationPrincipal Jwt jwt, @Valid @RequestBody Employee employee) {
        var company = adminCompany(slug, jwt);
        platform.withEmployeeSeat(company, employee.subject(), () -> {
            long account = platform.grant(company, employee.subject(), Role.EMPLOYEE);
            catalog.saveEmployee(company.database(), account, employee);
            return null;
        });
    }

    @PostMapping("/categories")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void category(@PathVariable String slug, @AuthenticationPrincipal Jwt jwt, @Valid @RequestBody Category category) {
        catalog.createCategory(adminCompany(slug, jwt).database(), category.name());
    }

    @DeleteMapping("/categories/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void deleteCategory(@PathVariable String slug, @PathVariable long id, @AuthenticationPrincipal Jwt jwt) {
        catalog.deleteCategory(adminCompany(slug, jwt).database(), id);
    }

    @GetMapping("/categories")
    List<CatalogService.CategoryView> categories(@PathVariable String slug, @AuthenticationPrincipal Jwt jwt) {
        return catalog.categories(adminCompany(slug, jwt).database());
    }

    @GetMapping("/services")
    BookingController.PublicCatalog serviceCatalog(@PathVariable String slug, @AuthenticationPrincipal Jwt jwt) {
        var company = adminCompany(slug, jwt);
        return new BookingController.PublicCatalog(company.name(), company.currency(), company.zone(),
                catalog.allServices(company.database()), CompanyProfile.get(registry.database(company.database()).jdbc()), null, false);
    }

    @PutMapping("/services/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void updateService(@PathVariable String slug, @PathVariable long id, @AuthenticationPrincipal Jwt jwt,
                       @Valid @RequestBody Service service) {
        catalog.updateService(adminCompany(slug, jwt).database(), id, service);
    }

    @DeleteMapping("/services/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void deleteService(@PathVariable String slug, @PathVariable long id, @AuthenticationPrincipal Jwt jwt) {
        catalog.deleteService(adminCompany(slug, jwt).database(), id);
    }

    @PostMapping("/services")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void service(@PathVariable String slug, @AuthenticationPrincipal Jwt jwt, @Valid @RequestBody Service service) {
        catalog.createService(adminCompany(slug, jwt).database(), service);
    }

    @GetMapping("/employees/{employeeId}/services")
    List<AssignedService> assignedServices(@PathVariable String slug, @PathVariable long employeeId,
                                          @AuthenticationPrincipal Jwt jwt) {
        var db = registry.database(adminCompany(slug, jwt).database());
        return db.jdbc().sql("""
                SELECT s.id, s.name, sc.name AS category FROM service s
                JOIN employee_service es ON es.service_id = s.id
                LEFT JOIN service_category sc ON sc.id = s.category_id
                WHERE es.employee_id = ? ORDER BY s.name, s.id
                """).param(employeeId).query((rs, row) ->
                new AssignedService(rs.getLong("id"), rs.getString("name"), rs.getString("category"))).list();
    }

    @PostMapping("/employees/{employeeId}/services")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void assignServices(@PathVariable String slug, @PathVariable long employeeId,
                        @AuthenticationPrincipal Jwt jwt, @Valid @RequestBody ServiceAssignments assignments) {
        saveAssignments(slug, employeeId, jwt, assignments.serviceIds().stream().distinct().sorted().toList());
    }

    @DeleteMapping("/employees/{employeeId}/services")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void removeServices(@PathVariable String slug, @PathVariable long employeeId,
                        @AuthenticationPrincipal Jwt jwt, @Valid @RequestBody ServiceAssignments assignments) {
        var db = registry.database(adminCompany(slug, jwt).database());
        db.transaction().executeWithoutResult(status -> {
            lockEmployee(db.jdbc(), employeeId);
            db.jdbc().sql("""
                    DELETE FROM employee_service WHERE employee_id = :employee AND service_id IN (:services)
                    """).param("employee", employeeId).param("services", assignments.serviceIds()).update();
        });
    }

    @PutMapping("/employees/{employeeId}/services/{serviceId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void assign(@PathVariable String slug, @PathVariable long employeeId, @PathVariable long serviceId,
                @AuthenticationPrincipal Jwt jwt) {
        saveAssignments(slug, employeeId, jwt, List.of(serviceId));
    }

    private void saveAssignments(String slug, long employeeId, Jwt jwt, List<Long> serviceIds) {
        var db = registry.database(adminCompany(slug, jwt).database());
        db.transaction().executeWithoutResult(status -> {
            lockEmployee(db.jdbc(), employeeId);
            for (long serviceId : serviceIds) {
                db.jdbc().sql("""
                        INSERT INTO employee_service (employee_id, service_id) VALUES (?, ?)
                        ON DUPLICATE KEY UPDATE service_id = service_id
                        """).params(employeeId, serviceId).update();
            }
        });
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

    @PostMapping("/employees/{employeeId}/schedule/groups")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void addScheduleGroup(@PathVariable String slug, @PathVariable long employeeId,
                          @AuthenticationPrincipal Jwt jwt, @Valid @RequestBody ScheduleGroup group) {
        var db = workforce(slug, employeeId, jwt);
        validateScheduleGroup(group);
        db.transaction().executeWithoutResult(status -> {
            lockEmployee(db.jdbc(), employeeId);
            for (int day : group.days()) {
                var existing = db.jdbc().sql("""
                        SELECT starts, ends FROM employee_schedule WHERE employee_id = ? AND weekday = ?
                        """).params(employeeId, day).query((rs, row) -> new Shift(
                        rs.getObject("starts", LocalTime.class), rs.getObject("ends", LocalTime.class))).optional();
                if (existing.isPresent()) {
                    if (!existing.get().equals(new Shift(group.start(), group.end()))) {
                        throw new ResponseStatusException(HttpStatus.CONFLICT, "Day already has working hours");
                    }
                } else {
                    db.jdbc().sql("""
                            INSERT INTO employee_schedule (employee_id, weekday, starts, ends) VALUES (?, ?, ?, ?)
                            """).params(employeeId, day, group.start(), group.end()).update();
                }
            }
        });
    }

    @DeleteMapping("/employees/{employeeId}/schedule/groups")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void removeScheduleGroup(@PathVariable String slug, @PathVariable long employeeId,
                             @AuthenticationPrincipal Jwt jwt, @Valid @RequestBody ScheduleGroup group) {
        var db = workforce(slug, employeeId, jwt);
        validateScheduleGroup(group);
        db.transaction().executeWithoutResult(status -> {
            lockEmployee(db.jdbc(), employeeId);
            db.jdbc().sql("""
                    DELETE FROM employee_schedule WHERE employee_id = :employee AND weekday IN (:days)
                    AND starts = :start AND ends = :end
                    """)
                    .param("employee", employeeId).param("days", group.days())
                    .param("start", group.start()).param("end", group.end()).update();
        });
    }

    private static void validateScheduleGroup(ScheduleGroup group) {
        if (!group.end().isAfter(group.start())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid working hours");
        }
    }

    record AgendaBlock(long id, long employeeId, String employeeName, String reason, Instant start, Instant end) {}

    @GetMapping("/agenda-blocks")
    List<AgendaBlock> agendaBlocks(@PathVariable String slug, @AuthenticationPrincipal Jwt jwt,
                                  @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
                                  @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        var company = platform.company(slug, true);
        var access = platform.access(company, jwt);
        if (!access.admin() && !access.roles().contains(Role.EMPLOYEE)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        if (from.isAfter(to) || from.getYear() < 1001 || to.getYear() > 9998 || ChronoUnit.DAYS.between(from, to) > 365) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid agenda date range");
        }
        var zone = ZoneId.of(company.zone());
        return agendaBlocks(registry.database(company.database()).jdbc(), access,
                from.atStartOfDay(zone).toInstant(), to.plusDays(1).atStartOfDay(zone).toInstant());
    }

    static List<AgendaBlock> agendaBlocks(JdbcClient jdbc, PlatformController.Access access, Instant start, Instant end) {
        return jdbc.sql("""
                SELECT t.id, t.employee_id, e.name, t.reason, t.starts, t.ends
                FROM employee_time_off t JOIN employee e ON e.id = t.employee_id
                WHERE t.starts < :end AND t.ends > :start
                  AND (:admin OR e.account_id = :account)
                ORDER BY t.starts, t.id
                """).param("start", BookingService.utc(start)).param("end", BookingService.utc(end))
                .param("admin", access.admin()).param("account", access.account())
                .query((rs, row) -> new AgendaBlock(rs.getLong("id"), rs.getLong("employee_id"), rs.getString("name"),
                        rs.getString("reason"), rs.getObject("starts", LocalDateTime.class).toInstant(ZoneOffset.UTC),
                        rs.getObject("ends", LocalDateTime.class).toInstant(ZoneOffset.UTC))).list();
    }

    static boolean timeOffOverlaps(JdbcClient jdbc, long employeeId, Instant start, Instant end) {
        return jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM employee_time_off WHERE employee_id = ? AND starts < ? AND ends > ?)
                """).params(employeeId, BookingService.utc(end), BookingService.utc(start)).query(Boolean.class).single();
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
            if (BookingService.overlaps(db.jdbc(), employeeId, request.start(), request.end(), 0)
                    || timeOffOverlaps(db.jdbc(), employeeId, request.start(), request.end())) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "Time off overlaps an appointment");
            }
            db.jdbc().sql("INSERT INTO employee_time_off (employee_id, starts, ends, reason) VALUES (?, ?, ?, ?)")
                    .params(employeeId, BookingService.utc(request.start()), BookingService.utc(request.end()),
                            request.reason() == null || request.reason().isBlank() ? "No disponible" : request.reason().strip()).update();
        });
    }

    @DeleteMapping("/employees/{employeeId}/time-off/{blockId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void removeTimeOff(@PathVariable String slug, @PathVariable long employeeId, @PathVariable long blockId,
                       @AuthenticationPrincipal Jwt jwt) {
        var db = workforce(slug, employeeId, jwt);
        db.transaction().executeWithoutResult(status -> {
            lockEmployee(db.jdbc(), employeeId);
            int removed = db.jdbc().sql("DELETE FROM employee_time_off WHERE id = ? AND employee_id = ?")
                    .params(blockId, employeeId).update();
            if (removed != 1) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Agenda block not found");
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

    record AssignedCustomer(long id, String name) {}

    record AssignedService(long id, String name, String category) {}
    record ServiceAssignments(@NotEmpty @Size(max = 200) List<@NotNull @Positive Long> serviceIds) {}

    record Category(@NotBlank @Size(max = 160) String name) {}
    record Service(@Positive Long categoryId, @NotBlank @Size(max = 160) String name,
                   @NotNull @PositiveOrZero @Digits(integer = 10, fraction = 2) BigDecimal price,
                   @NotNull @Min(5) @Max(480) Integer durationMinutes) {}
    record Employee(@NotBlank @Size(max = 255) String subject, @NotBlank @Size(max = 160) String name,
                    @Size(max = 160) String specialization,
                    @Pattern(regexp = "\\+?[1-9][0-9]{6,14}") String phone) {}
    record Profile(@Pattern(regexp = "(?s).*\\S.*") @Size(max = 255) String subject,
                   @NotBlank @Size(max = 160) String name, @Email(regexp = ContactValidation.EMAIL) @Size(max = 254) String email,
                   @Pattern(regexp = ContactValidation.PHONE) String phone) {
        Profile { email = CustomerIdentity.normalize(email); }
    }
    record CustomerUpdate(@NotBlank @Size(max = 160) String name, @Email(regexp = ContactValidation.EMAIL) @Size(max = 254) String email,
                          @Pattern(regexp = ContactValidation.PHONE) String phone) {
        CustomerUpdate { email = CustomerIdentity.normalize(email); }
    }
    record ScheduleGroup(@NotEmpty @Size(max = 7) Set<@NotNull @Min(1) @Max(7) Integer> days,
                         @NotNull LocalTime start, @NotNull LocalTime end) {}
    record Shift(@NotNull LocalTime start, @NotNull LocalTime end) {}
    record TimeOff(@NotNull Instant start, @NotNull Instant end, @Size(max = 160) String reason) {}
}
