package com.evolthia.citaflow;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/v1")
class AvailabilityController {
    private final PlatformController platform;
    private final TenantRegistry registry;

    AvailabilityController(PlatformController platform, TenantRegistry registry) {
        this.platform = platform;
        this.registry = registry;
    }

    record Closure(@NotNull LocalDate date, @NotNull @Pattern(regexp = "HOLIDAY|CLOSED") String kind) {}
    record EmployeeStatus(@NotNull @Pattern(regexp = "ACTIVE|INACTIVE") String status) {}
    record Impact(long appointments) {}

    private PlatformController.Company admin(String slug, Jwt jwt) {
        var company = platform.company(slug, true);
        platform.access(company, jwt).requireCompanyAdmin();
        return company;
    }

    @PutMapping("/companies/{slug}/employees/{id}/status")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void employee(@PathVariable String slug, @PathVariable long id, @AuthenticationPrincipal Jwt jwt,
                  @Valid @RequestBody EmployeeStatus input) {
        var jdbc = registry.database(admin(slug, jwt).database()).jdbc();
        boolean active = "ACTIVE".equals(input.status());
        if (jdbc.sql("UPDATE employee SET active = ? WHERE id = ? AND active <> ?")
                .params(active, id, active).update() != 1) throw new ResponseStatusException(HttpStatus.CONFLICT);
    }

    @GetMapping("/public/{slug}/closures")
    List<Closure> calendar(@PathVariable String slug, @RequestParam LocalDate from, @RequestParam LocalDate to) {
        if (to.isBefore(from) || ChronoUnit.DAYS.between(from, to) > 366)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        var jdbc = registry.database(platform.company(slug, true).database()).jdbc();
        return jdbc.sql("SELECT closed_on, kind FROM business_closure WHERE closed_on BETWEEN ? AND ? ORDER BY closed_on")
                .params(from, to).query((rs, i) -> new Closure(rs.getObject(1, LocalDate.class), rs.getString(2))).list();
    }

    @GetMapping("/companies/{slug}/closures")
    List<Closure> list(@PathVariable String slug, @AuthenticationPrincipal Jwt jwt) {
        return registry.database(admin(slug, jwt).database()).jdbc()
                .sql("SELECT closed_on, kind FROM business_closure ORDER BY closed_on")
                .query((rs, i) -> new Closure(rs.getObject(1, LocalDate.class), rs.getString(2))).list();
    }

    @GetMapping("/companies/{slug}/closures/impact")
    Impact impact(@PathVariable String slug, @AuthenticationPrincipal Jwt jwt, @RequestParam LocalDate date) {
        var company = admin(slug, jwt);
        return count(registry.database(company.database()).jdbc(), company.zone(), date);
    }

    static Impact count(JdbcClient jdbc, String zone, LocalDate date) {
        var start = date.atStartOfDay(ZoneId.of(zone));
        var end = date.plusDays(1).atStartOfDay(ZoneId.of(zone));
        return new Impact(jdbc.sql("""
                SELECT COUNT(*) FROM appointment WHERE starts >= ? AND starts < ?
                    AND status IN ('PENDING', 'CONFIRMED')
                """).params(BookingService.utc(start.toInstant()), BookingService.utc(end.toInstant()))
                .query(Long.class).single());
    }

    @PostMapping("/companies/{slug}/closures")
    Impact save(@PathVariable String slug, @AuthenticationPrincipal Jwt jwt,
                @RequestParam(required = false) LocalDate previous, @Valid @RequestBody Closure input) {
        var company = admin(slug, jwt);
        if (input.date().getYear() < 1000 || input.date().getYear() > 9999)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        var db = registry.database(company.database());
        return db.transaction().execute(tx -> {
            var jdbc = db.jdbc();
            lockCalendar(jdbc);
            if (previous == null) {
                jdbc.sql("INSERT INTO business_closure (closed_on, kind) VALUES (?, ?)")
                        .params(input.date(), input.kind()).update();
            } else if (jdbc.sql("UPDATE business_closure SET closed_on = ?, kind = ? WHERE closed_on = ?")
                    .params(input.date(), input.kind(), previous).update() != 1) {
                throw new ResponseStatusException(HttpStatus.CONFLICT);
            }
            return count(jdbc, company.zone(), input.date());
        });
    }

    @DeleteMapping("/companies/{slug}/closures/{date}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void remove(@PathVariable String slug, @AuthenticationPrincipal Jwt jwt, @PathVariable LocalDate date) {
        var db = registry.database(admin(slug, jwt).database());
        db.transaction().executeWithoutResult(tx -> {
            lockCalendar(db.jdbc());
            if (db.jdbc().sql("DELETE FROM business_closure WHERE closed_on = ?").param(date).update() != 1)
                throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        });
    }

    private static void lockCalendar(JdbcClient jdbc) {
        jdbc.sql("SELECT id FROM calendar_guard WHERE id = 1 FOR UPDATE").query(Integer.class).single();
    }
}
