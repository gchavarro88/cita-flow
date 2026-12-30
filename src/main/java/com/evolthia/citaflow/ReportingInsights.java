package com.evolthia.citaflow;

import com.evolthia.citaflow.BookingService.State;
import com.evolthia.citaflow.PlatformController.Access;
import com.evolthia.citaflow.PlatformController.Company;
import java.math.BigDecimal;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.server.ResponseStatusException;

/** All monetary figures use the price recorded on the appointment, not today's catalog price.
 * No payment ledger exists, so these figures must not be represented as cash collected. */
final class ReportingInsights {
    private ReportingInsights() {}
    static final String SCOPE = """
            AND (:admin OR a.employee_id IN (SELECT id FROM employee WHERE account_id = :account))
            AND (:employeeId IS NULL OR a.employee_id = :employeeId)
            AND (:serviceId IS NULL OR a.service_id = :serviceId)
            """;

    record Amount(long count, BigDecimal value) {}
    record Summary(long total, BigDecimal projected, Map<State, Amount> states, long pastUnresolved) {}
    record Breakdown(long id, String name, Summary summary) {}
    record Comparison(LocalDate from, LocalDate to, Summary summary) {}
    record Insights(Summary current, Comparison previous, List<Breakdown> professionals, List<Breakdown> services) {}
    record ReportData(Map<LocalDate, Long> activity, Map<State, Long> states, Insights insights) {}
    record Visit(long customerId, String customer, long employeeId, String employee, long serviceId,
                 String service, LocalDateTime start, LocalDateTime end, BigDecimal price, State state) {}

    static void validateRange(LocalDate from, LocalDate to) {
        if (from.isAfter(to) || from.getYear() < 1001 || to.getYear() > 9998) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid report range");
        }
    }
    static void authorizeReport(Access access) {
        if (!access.admin() && !access.roles().contains(PlatformController.Role.EMPLOYEE)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
    }
    static LocalDateTime utc(Instant instant) { return LocalDateTime.ofInstant(instant, ZoneOffset.UTC); }

    static ReportData report(JdbcClient jdbc, Company company, Access access, LocalDate from, LocalDate to,
                             Long employeeId, Long serviceId, Instant now) {
        authorizeReport(access);
        validateRange(from, to);
        ZoneId zone = ZoneId.of(company.zone());
        var current = new Accumulator();
        Map<Long, NamedAccumulator> professionals = new HashMap<>(), services = new HashMap<>();
        Map<LocalDate, Long> activity = new TreeMap<>();
        try (var entries = entries(jdbc, zone, access, from, to, employeeId, serviceId).stream()) {
            entries.forEach(visit -> {
                current.accept(visit, now);
                professionals.computeIfAbsent(visit.employeeId(), id -> new NamedAccumulator(id, visit.employee())).totals.accept(visit, now);
                services.computeIfAbsent(visit.serviceId(), id -> new NamedAccumulator(id, visit.service())).totals.accept(visit, now);
                activity.merge(visit.start().toInstant(ZoneOffset.UTC).atZone(zone).toLocalDate(), 1L, Long::sum);
            });
        }
        long days = ChronoUnit.DAYS.between(from, to) + 1;
        LocalDate previousFrom = from.minusDays(days), previousTo = from.minusDays(1);
        Comparison comparison = null;
        if (previousFrom.getYear() >= 1000) {
            var previous = new Accumulator();
            try (var entries = entries(jdbc, zone, access, previousFrom, previousTo, employeeId, serviceId).stream()) {
                entries.forEach(visit -> previous.accept(visit, now));
            }
            comparison = new Comparison(previousFrom, previousTo, previous.summary());
        }
        var summary = current.summary();
        Map<State, Long> states = new EnumMap<>(State.class);
        summary.states().forEach((state, amount) -> states.put(state, amount.count()));
        return new ReportData(activity, states, new Insights(summary, comparison, breakdown(professionals), breakdown(services)));
    }
    private static List<Breakdown> breakdown(Map<Long, NamedAccumulator> map) {
        return map.values().stream().map(item -> new Breakdown(item.id, item.name, item.totals.summary()))
                .sorted(Comparator.comparing((Breakdown item) -> item.summary().states().get(State.COMPLETED).value()).reversed()
                        .thenComparing(Breakdown::name, String.CASE_INSENSITIVE_ORDER).thenComparingLong(Breakdown::id)).toList();
    }
    private record NamedAccumulator(long id, String name, Accumulator totals) {
        NamedAccumulator(long id, String name) { this(id, name, new Accumulator()); }
    }
    private static class Accumulator {
        private final Map<State, Amount> states = new EnumMap<>(State.class);
        private long unresolved;
        void accept(Visit visit, Instant now) {
            var state = visit.state();
            var value = visit.price();
            states.merge(state, new Amount(1, value), (left, right) -> new Amount(left.count() + right.count(), left.value().add(right.value())));
            if ((state == State.CONFIRMED || state == State.PENDING) && !visit.end().toInstant(ZoneOffset.UTC).isAfter(now)) unresolved++;
        }
        Summary summary() {
            Map<State, Amount> result = new EnumMap<>(State.class);
            for (var state : State.values()) result.put(state, states.getOrDefault(state, new Amount(0, BigDecimal.ZERO)));
            long total = result.values().stream().mapToLong(Amount::count).sum();
            BigDecimal projected = result.values().stream().map(Amount::value).reduce(BigDecimal.ZERO, BigDecimal::add);
            return new Summary(total, projected, result, unresolved);
        }
    }

    private static final String VISITS = """
            SELECT a.customer_id, c.name AS customer_name, a.employee_id, e.name AS employee_name,
                   a.service_id, s.name AS service_name, a.starts, a.ends, a.price, a.status
            FROM appointment a
            JOIN customer c ON c.id=a.customer_id
            JOIN employee e ON e.id=a.employee_id
            JOIN service s ON s.id=a.service_id
            """;
    private static JdbcClient.MappedQuerySpec<Visit> entries(JdbcClient jdbc, ZoneId zone, Access access,
                                                             LocalDate from, LocalDate to, Long employeeId, Long serviceId) {
        return jdbc.sql(VISITS + " WHERE a.starts >= :start AND a.starts < :end " + SCOPE)
                .param("start", utc(from.atStartOfDay(zone).toInstant()))
                .param("end", utc(to.plusDays(1).atStartOfDay(zone).toInstant()))
                .param("admin", access.admin()).param("account", access.account())
                .param("employeeId", employeeId).param("serviceId", serviceId).query(ReportingInsights::visit);
    }
    private static Visit visit(java.sql.ResultSet rs, int row) throws java.sql.SQLException {
        return new Visit(rs.getLong("customer_id"), rs.getString("customer_name"), rs.getLong("employee_id"),
                rs.getString("employee_name"), rs.getLong("service_id"), rs.getString("service_name"),
                rs.getObject("starts", LocalDateTime.class), rs.getObject("ends", LocalDateTime.class),
                rs.getBigDecimal("price"), State.valueOf(rs.getString("status")));
    }

    record RetentionRow(long customerId, String name, long visitsInPeriod, long visits, BigDecimal valueInPeriod,
                        BigDecimal totalValue, LocalDate firstVisit, LocalDate lastVisit,
                        Double averageIntervalDays, Double medianIntervalDays, long daysSinceLast, String segment) {}
    record Retention(LocalDate asOf, long activeCustomers, long newCustomers, long returningCustomers, long atRisk,
                     long insufficientHistory, Long withoutVisits, List<RetentionRow> rows) {}

    static Retention retention(JdbcClient jdbc, Company company, Access access, LocalDate from, LocalDate to,
                               Long employeeId, Long serviceId, Instant now) {
        access.requireAdmin();
        validateRange(from, to);
        ZoneId zone = ZoneId.of(company.zone());
        LocalDate today = now.atZone(zone).toLocalDate();
        LocalDate asOf = to.isBefore(today) ? to : today;
        Map<Long, ClientVisits> history = new HashMap<>();
        Instant cutoff = asOf.plusDays(1).atStartOfDay(zone).toInstant();
        if (now.isBefore(cutoff)) cutoff = now;
        // Completed appointments only. Filters apply equally to the cohort and its historical visits.
        try (var entries = jdbc.sql(VISITS + """
                        WHERE a.status = 'COMPLETED' AND a.starts < :cutoff
                        """ + SCOPE + " ORDER BY a.customer_id, a.starts, a.id")
                .param("cutoff", utc(cutoff))
                .param("admin", true).param("account", access.account())
                .param("employeeId", employeeId).param("serviceId", serviceId).query(ReportingInsights::visit).stream()) {
            entries.forEach(v -> {
                LocalDate day = v.start().toInstant(ZoneOffset.UTC).atZone(zone).toLocalDate();
                history.computeIfAbsent(v.customerId(), id -> new ClientVisits(id, v.customer())).add(v, day, from);
            });
        }
        var rows = history.values().stream().map(client -> client.row(asOf))
                .sorted(Comparator.comparingLong(RetentionRow::visits).reversed()
                        .thenComparing(RetentionRow::totalValue, Comparator.reverseOrder())
                        .thenComparing(RetentionRow::name, String.CASE_INSENSITIVE_ORDER).thenComparingLong(RetentionRow::customerId)).toList();
        long activeCustomers = rows.stream().filter(row -> row.visitsInPeriod() > 0).count();
        long newCustomers = rows.stream().filter(row -> row.visitsInPeriod() > 0 && row.visits() == 1).count();
        long returningCustomers = rows.stream().filter(row -> row.visitsInPeriod() > 0 && row.visits() >= 2).count();
        // Customer creation dates aren't recorded. Only show registry-level no-visit counts at current date, unfiltered.
        Long withoutVisits = employeeId == null && serviceId == null && asOf.equals(today)
                ? Math.max(0, jdbc.sql("SELECT COUNT(*) FROM customer").query(Long.class).single() - rows.size()) : null;
        return new Retention(asOf, activeCustomers, newCustomers, returningCustomers,
                rows.stream().filter(row -> row.segment().equals("AT_RISK")).count(),
                rows.stream().filter(row -> row.medianIntervalDays() == null).count(), withoutVisits, rows);
    }

    private static class ClientVisits {
        private final long id;
        private final String name;
        private final SortedSet<LocalDate> days = new TreeSet<>();
        private long count, inPeriod;
        private BigDecimal value = BigDecimal.ZERO, periodValue = BigDecimal.ZERO;
        ClientVisits(long id, String name) { this.id = id; this.name = name; }
        void add(Visit v, LocalDate day, LocalDate from) {
            count++; value = value.add(v.price()); days.add(day);
            if (!day.isBefore(from)) { inPeriod++; periodValue = periodValue.add(v.price()); }
        }
        RetentionRow row(LocalDate asOf) {
            Double average = null, median = null;
            long elapsed = ChronoUnit.DAYS.between(days.last(), asOf);
            // At least 3 distinct visit days are needed for a credible estimate of recurrence.
            if (days.size() >= 3) {
                List<Long> intervals = new ArrayList<>();
                LocalDate previous = null;
                for (LocalDate day : days) {
                    if (previous != null) intervals.add(ChronoUnit.DAYS.between(previous, day));
                    previous = day;
                }
                intervals.sort(Long::compareTo);
                average = intervals.stream().mapToLong(Long::longValue).average().orElseThrow();
                int n = intervals.size();
                median = n % 2 == 0 ? (intervals.get(n/2-1) + intervals.get(n/2)) / 2.0 : intervals.get(n/2).doubleValue();
            }
            String segment = median != null && elapsed > median * 1.5 ? "AT_RISK" : count >= 2 ? "RETURNING" : "FIRST_VISIT";
            return new RetentionRow(id, name, inPeriod, count, periodValue, value, days.first(), days.last(), average, median, elapsed, segment);
        }
    }
}
