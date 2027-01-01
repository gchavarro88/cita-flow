package com.evolthia.citaflow;

import com.fasterxml.jackson.databind.JsonNode;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.server.ResponseStatusException;

final class Memberships {
    private Memberships() {}

    static Instant expiry(JdbcClient master, String slug) {
        return master.sql("""
                SELECT s.expires_at_utc FROM subscription s JOIN company c ON c.id = s.company_id
                WHERE c.slug = ? AND s.expires_at_utc IS NOT NULL
                """).param(slug).query((rs, i) -> rs.getObject(1, LocalDateTime.class).toInstant(ZoneOffset.UTC))
                .optional().orElse(null);
    }

    static final class Expired extends ResponseStatusException {
        Expired() { super(HttpStatus.PAYMENT_REQUIRED, "Membresía vencida"); }
    }

    static void requireCurrent(Instant expiry, Instant now) {
        if (expiry != null && !expiry.isAfter(now)) {
            throw new Expired();
        }
    }

    record Plan(String code, String name, int monthlyCop, int maxEmployees, int maxCampaignsPerMonth) {}
    static final List<Plan> PLANS = List.of(new Plan("BASIC", "Básico", 29900, 8, 7),
            new Plan("PREMIUM", "Premium", 69900, 16, 15),
            new Plan("ULTIMATE", "Ultimate", 109900, 50, 50));

    // Legacy or not-yet-assigned subscriptions cannot exceed the entry-level entitlement.
    static Plan planFor(String planCode) {
        return PLANS.stream().filter(plan -> plan.code().equals(planCode)).findFirst().orElse(PLANS.getFirst());
    }

    static Plan currentPlan(JdbcClient master, long companyId) {
        return planFor(master.sql("SELECT plan_code FROM subscription WHERE company_id = ?")
                .param(companyId).query(String.class).optional().orElse(null));
    }

    static String employeeUpgradeSuggestion(Plan plan) {
        return switch (plan.code()) {
            case "BASIC" -> "Cambia a Premium para registrar hasta 16 empleados.";
            case "PREMIUM" -> "Cambia a Ultimate para registrar hasta 50 empleados.";
            default -> "Contacta a soporte de CitaFlow si necesitas mayor capacidad.";
        };
    }

    static final class EmployeeLimit extends ResponseStatusException {
        EmployeeLimit(Plan plan) {
            super(HttpStatus.CONFLICT, "Alcanzaste el límite de " + plan.maxEmployees()
                    + " empleados del plan " + plan.name() + ". " + employeeUpgradeSuggestion(plan));
            getBody().setProperty("code", "EMPLOYEE_LIMIT");
            getBody().setProperty("limit", plan.maxEmployees());
        }
    }

    static void requireEmployeeSeat(Plan plan, long count, boolean alreadyRegistered) {
        if (!alreadyRegistered && count >= plan.maxEmployees()) throw new EmployeeLimit(plan);
    }

    record Change(String planCode, JsonNode months) {
        int validatedMonths() {
            if (PLANS.stream().noneMatch(plan -> plan.code().equals(planCode))
                    || months == null || !months.isIntegralNumber() || !months.canConvertToInt()
                    || months.intValue() < 1 || months.intValue() > 120) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Plan o número de meses inválido");
            }
            return months.intValue();
        }
    }

    record Period(String planCode, Instant startedAt, Instant expiresAt, boolean trial) {
        static Period trialAt(Instant now) {
            var start = now.truncatedTo(ChronoUnit.SECONDS);
            return new Period("BASIC", start, start.plus(30, ChronoUnit.DAYS), true);
        }

        static Period grant(Change change, String zone, Instant now) {
            var start = now.truncatedTo(ChronoUnit.SECONDS);
            var end = start.atZone(ZoneId.of(zone)).plusMonths(change.validatedMonths()).toInstant();
            return new Period(change.planCode(), start, end, false);
        }

        View view(String zone, Instant now) {
            if (expiresAt == null) return new View(planCode, startedAt, null, zone,
                    planCode == null ? "MISSING" : "LEGACY", null, null, false);
            long days = now.isBefore(expiresAt) ? ChronoUnit.DAYS.between(now, expiresAt.minusNanos(1)) + 1 : 0;
            var local = ZoneId.of(zone);
            boolean today = expiresAt.atZone(local).toLocalDate().equals(now.atZone(local).toLocalDate());
            Integer threshold = null;
            if (days <= 7 && PLANS.stream().anyMatch(plan -> plan.code().equals(planCode))) {
                threshold = days == 0 ? 0 : days == 1 ? 1 : days <= 3 ? 3 : 7;
            }
            return new View(planCode, startedAt, expiresAt, zone,
                    days == 0 ? "EXPIRED" : trial ? "TRIAL" : "ACTIVE", days, threshold, today);
        }

        void save(JdbcClient master, long companyId) {
            master.sql("""
                    INSERT INTO subscription (company_id, plan_code, started_at, expires_at_utc, trial)
                    VALUES (:company, :plan, :start, :end, :trial)
                    ON DUPLICATE KEY UPDATE plan_code = :plan, started_at = :start,
                        expires_at_utc = :end, trial = :trial
                    """).param("company", companyId).param("plan", planCode)
                    .param("start", Timestamp.from(startedAt))
                    .param("end", LocalDateTime.ofInstant(expiresAt, ZoneOffset.UTC)).param("trial", trial).update();
        }
    }

    record View(String planCode, Instant startedAt, Instant expiresAt, String timeZone, String status, Long daysLeft,
                Integer renewalThreshold, boolean dueToday) {
        @com.fasterxml.jackson.annotation.JsonProperty("plans")
        public List<Plan> plans() { return PLANS; }
    }

    record CompanyRow(String slug, String name, String status, View subscription) {}

    static final String QUERY = """
            SELECT c.slug, c.name, c.zone_id, c.status, s.plan_code, s.started_at, s.expires_at_utc, s.trial
            FROM company c LEFT JOIN subscription s ON s.company_id = c.id
            """;

    static CompanyRow row(ResultSet rs, int index) throws SQLException {
        return new CompanyRow(rs.getString("slug"), rs.getString("name"), rs.getString("status"),
                period(rs).view(rs.getString("zone_id"), Instant.now()));
    }

    static Period period(ResultSet rs) throws SQLException {
        var start = rs.getTimestamp("started_at");
        var end = rs.getObject("expires_at_utc", LocalDateTime.class);
        return new Period(rs.getString("plan_code"), start == null ? null : start.toInstant(),
                end == null ? null : end.toInstant(ZoneOffset.UTC), rs.getBoolean("trial"));
    }
}
