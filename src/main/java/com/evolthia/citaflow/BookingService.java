package com.evolthia.citaflow;

import com.evolthia.citaflow.PlatformController.Access;
import com.evolthia.citaflow.PlatformController.Company;
import com.evolthia.citaflow.PlatformController.Role;
import com.evolthia.citaflow.TenantRegistry.TenantDatabase;
import com.evolthia.citaflow.persistence.tenant.AppointmentEntity;
import com.evolthia.citaflow.persistence.tenant.AppointmentRepository;
import com.evolthia.citaflow.persistence.tenant.EmployeeRepository;
import com.evolthia.citaflow.persistence.tenant.CustomerEntity;
import com.evolthia.citaflow.persistence.tenant.CustomerRepository;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.*;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
class BookingService {
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final String SELECT = """
            SELECT id, customer_id, employee_id, service_id, starts, ends, price, status, guest_token_hash
            FROM appointment
            """;

    private final TenantPersistence persistence;
    private final AppointmentRepository appointments;
    private final CustomerRepository customers;
    private final EmployeeRepository employees;

    BookingService(TenantPersistence persistence, AppointmentRepository appointments, EmployeeRepository employees,
                   CustomerRepository customers) {
        this.persistence = persistence;
        this.appointments = appointments;
        this.customers = customers;
        this.employees = employees;
    }

    private void lockEmployee(long id) {
        employees.lock(id).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Employee not found"));
    }

    List<Long> available(JdbcClient jdbc, Company company, long service, Instant start) {
        validateStart(start);
        var offering = offering(jdbc, service);
        Instant end = start.plusSeconds(offering.minutes() * 60L);
        return jdbc.sql("SELECT employee_id FROM employee_service WHERE service_id = ? ORDER BY employee_id")
                .param(service).query(Long.class).list().stream()
                .filter(id -> available(jdbc, company, id, start, end, 0))
                .toList();
    }

    Reservation book(Company company, Access access, Guest guest, Booking request) {
        validateStart(request.start());
        return persistence.write(company.database(), () -> {
            JdbcClient jdbc = persistence.jdbc();
            lockEmployee(request.employeeId());
            var offering = offering(jdbc, request.serviceId());
            Instant start = request.start();
            Instant end = start.plusSeconds(offering.minutes() * 60L);
            boolean provides = jdbc.sql("""
                    SELECT EXISTS (SELECT 1 FROM employee_service WHERE employee_id = ? AND service_id = ?)
                    """).params(request.employeeId(), request.serviceId()).query(Boolean.class).single();
            if (!provides || !available(jdbc, company, request.employeeId(), start, end, 0)) {
                throw conflict("Employee is unavailable for this service and time");
            }

            long customer = guest == null ? customerId(jdbc, access, request.customerId())
                    : customers.save(new CustomerEntity(guest.name(), guest.email(), guest.phone())).id();
            String token = guest == null ? null : guestToken();
            long id = appointments.save(new AppointmentEntity(customer, request.employeeId(), request.serviceId(),
                    utc(start), utc(end), offering.price(), AppointmentEntity.Status.CONFIRMED,
                    token == null ? null : hash(token))).id();
            history(jdbc, id, access, "BOOKED", start);
            return new Reservation(new Appointment(id, customer, request.employeeId(), request.serviceId(),
                    start, end, offering.price(), State.CONFIRMED), token);
        });
    }

    List<Appointment> list(JdbcClient jdbc, Access access) {
        if (access.admin()) {
            return jdbc.sql(SELECT + " ORDER BY starts DESC, id DESC LIMIT 200").query(BookingService::read)
                    .list().stream().map(Stored::appointment).toList();
        }
        return jdbc.sql(SELECT + """
                WHERE (? AND employee_id IN (SELECT id FROM employee WHERE account_id = ?))
                   OR (? AND customer_id IN (SELECT id FROM customer WHERE account_id = ?))
                ORDER BY starts DESC, id DESC LIMIT 200
                """).params(access.roles().contains(Role.EMPLOYEE), access.account(),
                access.roles().contains(Role.CUSTOMER), access.account()).query(BookingService::read)
                .list().stream().map(Stored::appointment).toList();
    }

    Appointment manage(TenantDatabase db, Company company, long id, Access access, Change change) {
        var initial = find(db.jdbc(), id);
        authorize(db.jdbc(), initial, access, change.token(), change.action());
        if (change.action() == Action.VIEW) {
            return initial.appointment();
        }
        return persistence.write(company.database(), () -> {
            JdbcClient jdbc = persistence.jdbc();
            lockEmployee(initial.appointment().employeeId());
            var stored = find(jdbc, id);
            authorize(jdbc, stored, access, change.token(), change.action());
            var appointment = stored.appointment();
            if (appointment.state() != State.CONFIRMED) {
                throw conflict("Only confirmed appointments can change");
            }
            Instant start = appointment.start();
            Instant end = appointment.end();
            State next = appointment.state();
            switch (change.action()) {
                case RESCHEDULE -> {
                    validateStart(change.start());
                    if (!appointment.start().isAfter(Instant.now())) {
                        throw conflict("Past appointments cannot be rescheduled");
                    }
                    start = change.start();
                    end = start.plus(Duration.between(appointment.start(), appointment.end()));
                    if (!available(jdbc, company, appointment.employeeId(), start, end, id)) {
                        throw conflict("Requested time is unavailable");
                    }
                }
                case CANCEL -> {
                    if ((access == null || !access.admin()) && !start.isAfter(Instant.now())) {
                        throw conflict("Past appointments cannot be cancelled by the customer");
                    }
                    next = State.CANCELLED;
                }
                case COMPLETE, NO_SHOW -> {
                    if (start.isAfter(Instant.now())) {
                        throw conflict("The appointment has not started");
                    }
                    next = change.action() == Action.COMPLETE ? State.COMPLETED : State.NO_SHOW;
                }
                default -> throw new IllegalStateException("Unexpected appointment action");
            }
            appointments.findById(id).orElseThrow()
                    .change(utc(start), utc(end), AppointmentEntity.Status.valueOf(next.name()));
            history(jdbc, id, access, switch (change.action()) {
                case RESCHEDULE -> "RESCHEDULED";
                case CANCEL -> "CANCELLED";
                case COMPLETE -> "COMPLETED";
                case NO_SHOW -> "NO_SHOW";
                default -> throw new IllegalStateException("Unexpected appointment action");
            }, start);
            return new Appointment(id, appointment.customerId(), appointment.employeeId(), appointment.serviceId(),
                    start, end, appointment.price(), next);
        });
    }

    private void authorize(JdbcClient jdbc, Stored stored, Access access, String token, Action action) {
        boolean owner = false;
        boolean operator = false;
        var appointment = stored.appointment();
        if (access == null) {
            owner = token != null && stored.tokenHash() != null && MessageDigest.isEqual(stored.tokenHash(), hash(token));
        } else if (access.admin()) {
            operator = true;
        } else {
            owner = access.roles().contains(Role.CUSTOMER) && ownsCustomer(jdbc, access, appointment.customerId());
            operator = access.roles().contains(Role.EMPLOYEE) && jdbc.sql("""
                    SELECT EXISTS (SELECT 1 FROM employee WHERE id = ? AND account_id = ?)
                    """).params(appointment.employeeId(), access.account()).query(Boolean.class).single();
        }
        if (!(owner || operator) || ((action == Action.COMPLETE || action == Action.NO_SHOW) && !operator)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Appointment not found");
        }
    }

    private long customerId(JdbcClient jdbc, Access access, Long requested) {
        if (access.admin() && requested != null) {
            return jdbc.sql("SELECT id FROM customer WHERE id = ?").param(requested).query(Long.class).optional()
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Customer not found"));
        }
        if (!access.roles().contains(Role.CUSTOMER)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        long own = jdbc.sql("SELECT id FROM customer WHERE account_id = ?").param(access.account())
                .query(Long.class).optional().orElseThrow(() -> new ResponseStatusException(HttpStatus.FORBIDDEN));
        if (requested != null && requested != own) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        return own;
    }

    private boolean ownsCustomer(JdbcClient jdbc, Access access, long id) {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM customer WHERE id = ? AND account_id = ?)")
                .params(id, access.account()).query(Boolean.class).single();
    }

    private boolean available(JdbcClient jdbc, Company company, long id, Instant start, Instant end, long except) {
        ZoneId zone = ZoneId.of(company.zone());
        var localStart = start.atZone(zone);
        var localEnd = end.atZone(zone);
        if (!localStart.toLocalDate().equals(localEnd.toLocalDate())
                || !localStart.getOffset().equals(localEnd.getOffset())) {
            return false;
        }
        boolean scheduled = jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM employee_schedule WHERE employee_id = ? AND weekday = ?
                AND starts <= ? AND ends >= ?)
                """).params(id, localStart.getDayOfWeek().getValue(), localStart.toLocalTime(), localEnd.toLocalTime())
                .query(Boolean.class).single();
        return scheduled && !jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM employee_time_off WHERE employee_id = ? AND starts < ? AND ends > ?)
                """).params(id, utc(end), utc(start)).query(Boolean.class).single()
                && !overlaps(jdbc, id, start, end, except);
    }

    static boolean overlaps(JdbcClient jdbc, long id, Instant start, Instant end, long except) {
        return jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM appointment WHERE employee_id = ? AND id <> ?
                AND status = 'CONFIRMED' AND starts < ? AND ends > ?)
                """).params(id, except, utc(end), utc(start)).query(Boolean.class).single();
    }

    static LocalDateTime utc(Instant instant) {
        return LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    private void validateStart(Instant start) {
        Instant now = Instant.now();
        if (start == null || !start.isAfter(now) || start.isAfter(now.plus(365, ChronoUnit.DAYS))
                || start.getNano() != 0 || start.getEpochSecond() % 60 != 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Choose a future minute within one year");
        }
    }

    private Offering offering(JdbcClient jdbc, long service) {
        return jdbc.sql("SELECT price, duration_minutes FROM service WHERE id = ?").param(service)
                .query((rs, row) -> new Offering(rs.getBigDecimal(1), rs.getInt(2))).optional()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Service not found"));
    }

    private Stored find(JdbcClient jdbc, long id) {
        return jdbc.sql(SELECT + " WHERE id = ?").param(id).query(BookingService::read).optional()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Appointment not found"));
    }

    private static Stored read(java.sql.ResultSet rs, int row) throws java.sql.SQLException {
        return new Stored(new Appointment(rs.getLong("id"), rs.getLong("customer_id"), rs.getLong("employee_id"),
                rs.getLong("service_id"), rs.getObject("starts", LocalDateTime.class).toInstant(ZoneOffset.UTC),
                rs.getObject("ends", LocalDateTime.class).toInstant(ZoneOffset.UTC), rs.getBigDecimal("price"),
                State.valueOf(rs.getString("status"))), rs.getBytes("guest_token_hash"));
    }

    private void history(JdbcClient jdbc, long id, Access access, String action, Instant start) {
        jdbc.sql("INSERT INTO appointment_history (appointment_id, actor_account_id, action, starts) VALUES (?, ?, ?, ?)")
                .param(id).param(access == null ? null : access.account()).param(action).param(utc(start)).update();
    }

    private String guestToken() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private byte[] hash(String token) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }

    private ResponseStatusException conflict(String message) {
        return new ResponseStatusException(HttpStatus.CONFLICT, message);
    }

    enum Action { VIEW, RESCHEDULE, CANCEL, COMPLETE, NO_SHOW }
    enum State { CONFIRMED, CANCELLED, COMPLETED, NO_SHOW }

    record Booking(@Positive Long customerId, @Positive long employeeId, @Positive long serviceId,
                   @NotNull @Schema(example = "2027-01-15T15:30:00Z") Instant start) {}
    record Guest(@NotBlank @Size(max = 160) String name, @NotBlank @Email @Size(max = 254) String email,
                 @Size(max = 40) String phone) {}
    record Change(@NotNull Action action, Instant start, @Size(max = 128) String token) {}
    record Appointment(long id, long customerId, long employeeId, long serviceId, Instant start, Instant end,
                       BigDecimal price, State state) {}
    record Reservation(Appointment appointment, String guestToken) {}
    private record Stored(Appointment appointment, byte[] tokenHash) {}
    private record Offering(BigDecimal price, int minutes) {}
}
