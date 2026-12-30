package com.evolthia.citaflow;

import com.evolthia.citaflow.PlatformController.Access;
import com.evolthia.citaflow.PlatformController.Role;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Locale;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

/** Read-only agenda helpers. No account/contact data from other tenants or other employee calendars. */
@RestController
@RequestMapping("/api/v1/companies/{slug}")
class AgendaReadController {
    private final PlatformController platform;
    private final TenantRegistry registry;

    AgendaReadController(PlatformController platform, TenantRegistry registry) {
        this.platform = platform;
        this.registry = registry;
    }

    @PostMapping("/booking-customers/search")
    List<CustomerMatch> search(@PathVariable String slug, @AuthenticationPrincipal Jwt jwt,
                               @Valid @RequestBody ContactQuery query) {
        var company = platform.company(slug, true);
        var access = platform.access(company, jwt);
        return contactMatches(registry.database(company.database()).jdbc(), access, query.contact());
    }

    /** Employees may locate an existing booking customer by an exact contact they already know.
        Return only the same minimal identifier/name projection as the staff booking roster. */
    static List<CustomerMatch> contactMatches(JdbcClient jdbc, Access access, String contact) {
        requireStaff(jdbc, access);
        if (contact == null || contact.isBlank() || contact.length() > 254) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Enter a complete email or phone number");
        }
        var value = contact.strip();
        boolean email = value.contains("@");
        if (email) {
            if (!value.matches(ContactValidation.EMAIL)) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Enter a complete email address");
            }
            value = value.toLowerCase(Locale.ROOT);
        } else {
            value = value.replaceAll("[\\s().-]", "");
            if (!value.matches("\\+?[0-9]{7,15}")) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Enter a complete phone number with country code");
            }
            value = value.replaceFirst("^\\+", "");
        }
        // Exact equality, parameterized. No prefix/wildcard contact enumeration.
        String comparison = email ? "LOWER(TRIM(email)) = ?" : "REPLACE(phone, '+', '') = ?";
        return jdbc.sql("SELECT id, name FROM customer WHERE " + comparison + " ORDER BY name,id LIMIT 20")
                .param(value).query((rs, row) -> new CustomerMatch(rs.getLong("id"), rs.getString("name"))).list();
    }

    @GetMapping("/appointments/{id}/history")
    List<HistoryEntry> history(@PathVariable String slug, @PathVariable long id, @AuthenticationPrincipal Jwt jwt) {
        var company = platform.company(slug, true);
        var access = platform.access(company, jwt);
        return historyEntries(registry.database(company.database()).jdbc(), access, id);
    }

    static List<HistoryEntry> historyEntries(JdbcClient jdbc, Access access, long id) {
        requireStaff(jdbc, access);
        // LEFT JOIN distinguishes an authorized appointment with no history from an inaccessible one.
        // Ownership is checked in the same SQL statement so a concurrent reassignment cannot leak history.
        var entries = jdbc.sql("""
                SELECT h.id AS history_id, h.action, h.starts, h.changed_at
                FROM appointment a
                LEFT JOIN appointment_history h ON h.appointment_id = a.id
                WHERE a.id = ? AND (? OR a.employee_id IN (SELECT id FROM employee WHERE account_id = ?))
                ORDER BY h.changed_at DESC, h.id DESC
                """).params(id, access.admin(), access.account())
                .query((rs, row) -> rs.getObject("history_id") == null
                        ? new HistoryEntry(null, null, null)
                        : new HistoryEntry(rs.getString("action"),
                            rs.getObject("starts", LocalDateTime.class).toInstant(ZoneOffset.UTC),
                            rs.getTimestamp("changed_at").toInstant())).list();
        if (entries.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Appointment not found");
        return entries.stream().filter(entry -> entry.action() != null).toList();
    }

    private static void requireStaff(JdbcClient jdbc, Access access) {
        if (!access.admin()) {
            if (!access.roles().contains(Role.EMPLOYEE)) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
            BookingService.requireEmployeeRecord(jdbc, access);
        }
    }

    record ContactQuery(@NotBlank @Size(max = 254) String contact) {}
    record CustomerMatch(long id, String name) {}
    record HistoryEntry(String action, Instant start, Instant changedAt) {}
}
