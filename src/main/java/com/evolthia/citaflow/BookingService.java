package com.evolthia.citaflow;

import com.evolthia.citaflow.AppointmentEmails.Event;
import com.evolthia.citaflow.WhatsAppBookings.StatusNotice;
import com.evolthia.citaflow.PlatformController.Access;
import com.evolthia.citaflow.PlatformController.Company;
import com.evolthia.citaflow.PlatformController.Role;
import com.evolthia.citaflow.TenantRegistry.TenantDatabase;
import com.evolthia.citaflow.persistence.tenant.AppointmentEntity;
import com.evolthia.citaflow.persistence.tenant.AppointmentRepository;
import com.evolthia.citaflow.persistence.tenant.EmployeeRepository;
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
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.hibernate.exception.ConstraintViolationException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
class BookingService {
    private static final String CODE_ALPHABET = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz";
    private static final String CODE_INDEX = "appointment_guest_token_hash";
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final String SELECT = """
            SELECT a.*, s.name AS service_name, sc.name AS service_category, COALESCE(a.guest_name,c.name) AS customer_name,
                   e.name AS employee_name
            FROM appointment a
            JOIN customer c ON c.id = a.customer_id
            JOIN employee e ON e.id = a.employee_id
            JOIN service s ON s.id = a.service_id
            LEFT JOIN service_category sc ON sc.id = s.category_id
            """;

    private final TenantPersistence persistence;
    private final AppointmentRepository appointments;
    private final CustomerRepository customers;
    private final EmployeeRepository employees;
    private final AppointmentEmails emails;
    private final WhatsAppBookings whatsApp;
    private final ScheduledReminders reminders;

    BookingService(TenantPersistence persistence, AppointmentRepository appointments, EmployeeRepository employees,
                   CustomerRepository customers, AppointmentEmails emails, WhatsAppBookings whatsApp,
                   ScheduledReminders reminders) {
        this.persistence = persistence;
        this.appointments = appointments;
        this.customers = customers;
        this.employees = employees;
        this.emails = emails;
        this.whatsApp = whatsApp;
        this.reminders = reminders;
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

    List<Slot> slots(JdbcClient jdbc, Company company, long service, long employee, LocalDate date) {
        return slots(jdbc, company, service, employee, date, 0, null);
    }

    private List<Slot> slots(JdbcClient jdbc, Company company, long service, long employee, LocalDate date, long except, Long durationMinutes) {
        ZoneId zone = ZoneId.of(company.zone());
        Instant now = Instant.now();
        Instant limit = now.plus(365, ChronoUnit.DAYS);
        if (date.isBefore(now.atZone(zone).toLocalDate()) || date.isAfter(limit.atZone(zone).toLocalDate())) {
            return List.of();
        }
        if (closed(jdbc, date)) return List.of();
        var shift = jdbc.sql("""
                SELECT sch.starts, sch.ends, s.duration_minutes FROM employee_schedule sch
                JOIN employee e ON e.id = sch.employee_id AND e.active
                JOIN employee_service es ON es.employee_id = sch.employee_id
                JOIN service s ON s.id = es.service_id
                WHERE sch.employee_id = ? AND sch.weekday = ? AND s.id = ?
                """).params(employee, date.getDayOfWeek().getValue(), service)
                .query((rs, row) -> new Schedule(rs.getObject(1, LocalTime.class),
                        rs.getObject(2, LocalTime.class), rs.getInt(3))).optional();
        if (shift.isEmpty()) return List.of();

        var dayStart = utc(date.atStartOfDay(zone).toInstant());
        var dayEnd = utc(date.plusDays(1).atStartOfDay(zone).toInstant());
        var blocked = jdbc.sql("""
                SELECT starts, ends FROM employee_time_off WHERE employee_id = :employee
                    AND starts < :dayEnd AND ends > :dayStart
                UNION ALL
                SELECT starts, ends FROM appointment WHERE employee_id = :employee AND status <> 'CANCELLED' AND id <> :except
                    AND starts < :dayEnd AND ends > :dayStart
                """).param("employee", employee).param("except", except).param("dayStart", dayStart).param("dayEnd", dayEnd)
                .query((rs, row) -> new Interval(rs.getObject(1, LocalDateTime.class),
                        rs.getObject(2, LocalDateTime.class))).list();
        var schedule = shift.get();
        long minutes = durationMinutes == null ? schedule.minutes() : durationMinutes;
        var first = date.atTime(schedule.start());
        if (first.getSecond() != 0) first = first.plusMinutes(1).withSecond(0);
        var last = date.atTime(schedule.end());
        var results = new ArrayList<Slot>();
        for (var local = first; !local.plusMinutes(minutes).isAfter(last); local = local.plusMinutes(30)) {
            var offsets = zone.getRules().getValidOffsets(local);
            if (offsets.size() != 1) continue;
            Instant start = local.toInstant(offsets.getFirst());
            Instant end = start.plusSeconds(minutes * 60L);
            if (!start.isAfter(now) || start.isAfter(limit)
                    || !end.atZone(zone).getOffset().equals(offsets.getFirst())) continue;
            if (blocked.stream().noneMatch(period -> period.start().isBefore(utc(end))
                    && period.end().isAfter(utc(start)))) {
                results.add(new Slot(local.toLocalTime().toString(), start));
            }
        }
        return results;
    }

    List<Slot> rescheduleSlots(JdbcClient jdbc, Company company, long id, Access access, String email, String token,
                               LocalDate date, Long service, Long employee) {
        var stored = find(jdbc, id);
        authorize(jdbc, stored, access, token, email, Action.VIEW);
        var current = stored.appointment();
        if (access == null || !access.admin()) {
            service = current.serviceId();
            employee = current.employeeId();
        }
        long selectedService = service == null ? current.serviceId() : service;
        long selectedEmployee = employee == null ? current.employeeId() : employee;
        Long duration = selectedService == current.serviceId()
                ? Duration.between(current.start(), current.end()).toMinutes() : null;
        return slots(jdbc, company, selectedService, selectedEmployee, date, id, duration);
    }

    Reservation book(Company company, Access access, Guest guest, Booking request) {
        if (request.price() != null && (guest != null || access == null
                || (!access.admin() && !access.roles().contains(Role.EMPLOYEE)))) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Only staff can set appointment prices");
        }
        if (guest == null) {
            return bookWithCode(company, access, null, request, null);
        }
        // A phone-only guest uses the booking code as a bearer credential; make it harder to guess.
        for (int length = guest.email() == null ? 10 : 6; length <= 128; length++) {
            String code = guestCode(length);
            try {
                return bookWithCode(company, access, guest, request, code);
            } catch (BookingCodeCollision ignored) {
                // Retry the entire write after rollback with a longer code.
            }
        }
        throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Could not allocate booking code");
    }

    private Reservation bookWithCode(Company company, Access access, Guest guest, Booking request, String code) {
        validateStart(request.start());
        byte[] codeHash = code == null ? null : hash(code);
        try {
            return persistence.write(company.database(), () -> {
                JdbcClient jdbc = persistence.jdbc();
                if (codeHash != null && jdbc.sql("""
                        SELECT EXISTS (SELECT 1 FROM appointment WHERE guest_token_hash = ?)
                        """).param(codeHash).query(Boolean.class).single()) {
                    throw new BookingCodeCollision();
                }
                lockEmployee(request.employeeId());
                if (guest == null && !access.admin() && access.roles().contains(Role.EMPLOYEE)) {
                    // Staff can book on behalf of any eligible professional in their tenant.
                    // The authenticated account must still be an employee of this tenant.
                    requireEmployeeRecord(jdbc, access);
                }
                var offering = offering(jdbc, request.serviceId());
                BigDecimal price = request.price() == null ? offering.price() : request.price();
                Instant start = request.start();
                Instant end = start.plusSeconds(offering.minutes() * 60L);
                boolean provides = jdbc.sql("""
                        SELECT EXISTS (SELECT 1 FROM employee_service WHERE employee_id = ? AND service_id = ?)
                        """).params(request.employeeId(), request.serviceId()).query(Boolean.class).single();
                lockCalendar(jdbc);
                if (!provides || !available(jdbc, company, request.employeeId(), start, end, 0)) {
                    throw new Unavailable();
                }

                long customer = guest == null ? customerId(jdbc, access, request.customerId())
                        : CustomerIdentity.reserve(jdbc, guest.name(), guest.email(), guest.phone());
                String whatsAppRecipient = guest != null && guest.whatsAppOptIn()
                        ? WhatsAppBookings.internationalNumber(guest.phone()) : "";
                long id = appointments.save(new AppointmentEntity(customer, request.employeeId(), request.serviceId(),
                        utc(start), utc(end), price, AppointmentEntity.Status.PENDING,
                        codeHash, whatsAppRecipient.isEmpty() ? null : whatsAppRecipient,
                        guest == null ? null : guest.name().strip(), guest == null ? null : guest.email())).id();
                history(jdbc, id, access, "BOOKED", start);
                emails.afterCommit(jdbc, company, id, customer, request.employeeId(), start, end, Event.BOOKED);
                if (!whatsAppRecipient.isEmpty()) {
                    whatsApp.afterCommit(company, id, whatsAppRecipient, code);
                }
                return new Reservation(new Appointment(id, guest == null ? customer : 0, request.employeeId(), request.serviceId(),
                        start, end, price, State.PENDING), code);
            });
        } catch (DataIntegrityViolationException failure) {
            if (codeHash != null && isBookingCodeConflict(failure)) {
                throw new BookingCodeCollision();
            }
            throw failure;
        }
    }

    List<Appointment> list(JdbcClient jdbc, Access access) {
        if (access.admin()) {
            return jdbc.sql(SELECT + " ORDER BY a.starts DESC, a.id DESC LIMIT 200").query(BookingService::read)
                    .list().stream().map(Stored::appointment).toList();
        }
        return jdbc.sql(SELECT + """
                WHERE (? AND a.employee_id IN (SELECT id FROM employee WHERE account_id = ?))
                   OR (? AND a.customer_id IN (SELECT id FROM customer WHERE account_id = ?))
                ORDER BY a.starts DESC, a.id DESC LIMIT 200
                """).params(access.roles().contains(Role.EMPLOYEE), access.account(),
                access.roles().contains(Role.CUSTOMER), access.account()).query(BookingService::read)
                .list().stream().map(Stored::appointment).toList();
    }

    List<Appointment> list(JdbcClient jdbc, Company company, Access access, LocalDate from, LocalDate to) {
        if (from == null || to == null || from.isAfter(to) || from.getYear() < 1001 || to.getYear() > 9998
                || ChronoUnit.DAYS.between(from, to) > 365) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid appointment date range");
        }
        var zone = ZoneId.of(company.zone());
        return jdbc.sql(SELECT + """
                WHERE a.starts >= :start AND a.starts < :end
                AND (:admin OR (:employee AND a.employee_id IN (SELECT id FROM employee WHERE account_id = :account))
                 OR (:customer AND a.customer_id IN (SELECT id FROM customer WHERE account_id = :account)))
                ORDER BY a.starts, a.id
                """).param("start", utc(from.atStartOfDay(zone).toInstant()))
                .param("end", utc(to.plusDays(1).atStartOfDay(zone).toInstant()))
                .param("admin", access.admin()).param("employee", access.roles().contains(Role.EMPLOYEE))
                .param("customer", access.roles().contains(Role.CUSTOMER)).param("account", access.account())
                .query(BookingService::read).list().stream().map(Stored::appointment).toList();
    }

    AppointmentReport report(Company company, Access access, LocalDate from, LocalDate to, int page, int size, Long employeeId) {
        if (!access.admin() && !access.roles().contains(Role.EMPLOYEE)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        if (from.isAfter(to) || from.getYear() < 1001 || to.getYear() > 9998 || page < 0
                || !List.of(20, 50, 100, 200).contains(size)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid report range or pagination");
        }
        ZoneId zone = ZoneId.of(company.zone());
        var start = utc(from.atStartOfDay(zone).toInstant());
        var end = utc(to.plusDays(1).atStartOfDay(zone).toInstant());
        String filter = """
                WHERE a.starts >= :start AND a.starts < :end
                  AND (:admin OR a.employee_id IN (SELECT id FROM employee WHERE account_id = :account))
                  AND (:employeeId IS NULL OR a.employee_id = :employeeId)
                """;
        return persistence.read(company.database(), () -> {
            var jdbc = persistence.jdbc();
            Map<LocalDate, Long> activity = new TreeMap<>();
            Map<State, Long> states = new EnumMap<>(State.class);
            try (var entries = jdbc.sql("SELECT a.starts, a.status FROM appointment a " + filter)
                    .param("start", start).param("end", end).param("admin", access.admin())
                    .param("account", access.account()).param("employeeId", employeeId).query((rs, row) -> new ActivityEntry(
                            rs.getObject("starts", LocalDateTime.class), State.valueOf(rs.getString("status"))))
                    .stream()) {
                entries.forEach(entry -> {
                    activity.merge(entry.start().toInstant(ZoneOffset.UTC).atZone(zone).toLocalDate(), 1L, Long::sum);
                    states.merge(entry.state(), 1L, Long::sum);
                });
            }
            long total = activity.values().stream().mapToLong(Long::longValue).sum();
            var rows = jdbc.sql("""
                    SELECT a.*, c.name AS customer_name, e.name AS employee_name, s.name AS service_name, sc.name AS service_category
                    FROM appointment a
                    JOIN customer c ON c.id = a.customer_id
                    JOIN employee e ON e.id = a.employee_id
                    JOIN service s ON s.id = a.service_id
                    LEFT JOIN service_category sc ON sc.id = s.category_id
                    """ + filter + " ORDER BY a.starts DESC, a.id DESC LIMIT :size OFFSET :offset")
                    .param("start", start).param("end", end).param("admin", access.admin())
                    .param("account", access.account()).param("employeeId", employeeId).param("size", size).param("offset", (long) page * size)
                    .query((rs, row) -> new ReportRow(read(rs, row).appointment(), rs.getString("customer_name"),
                            rs.getString("employee_name"), rs.getString("service_name"))).list();
            return new AppointmentReport(rows, total, activity, states);
        });
    }

    Appointment manageByCode(TenantDatabase db, Company company, Change change) {
        if (change.token() == null || change.token().isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Provide the booking code");
        }
        long id = db.jdbc().sql("SELECT id FROM appointment WHERE guest_token_hash = ?")
                .param(hash(change.token())).query(Long.class).optional()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Appointment not found"));
        return manage(db, company, id, null, change);
    }

    Appointment manage(TenantDatabase db, Company company, long id, Access access, Change change) {
        var initial = find(db.jdbc(), id);
        authorize(db.jdbc(), initial, access, change.token(), change.email(), change.action());
        boolean employee = access != null && !access.admin() && access.roles().contains(Role.EMPLOYEE);
        if (employee && change.action() != Action.VIEW && change.action() != Action.COMPLETE
                && change.action() != Action.CANCEL) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        if (change.action() == Action.VIEW) {
            return initial.appointment();
        }
        return persistence.write(company.database(), () -> {
            JdbcClient jdbc = persistence.jdbc();
            lockEmployee(initial.appointment().employeeId());
            var stored = find(jdbc, id);
            authorize(jdbc, stored, access, change.token(), change.email(), change.action());
            var appointment = stored.appointment();
            if (appointment.employeeId() != initial.appointment().employeeId()) {
                throw conflict("The appointment changed. Reload before trying again");
            }
            if (!active(appointment.state()) && (change.action() == Action.RESCHEDULE
                    || (!employee && (access == null || !access.admin())))) {
                throw conflict("Only pending or confirmed appointments can change");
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
                    boolean provides = jdbc.sql("""
                            SELECT EXISTS (SELECT 1 FROM employee_service WHERE employee_id = ? AND service_id = ?)
                            """).params(appointment.employeeId(), appointment.serviceId()).query(Boolean.class).single();
                    lockCalendar(jdbc);
                    if (!provides || !available(jdbc, company, appointment.employeeId(), start, end, id)) {
                        throw new Unavailable();
                    }
                }
                case CONFIRM -> {
                    if (!start.isAfter(Instant.now())) throw conflict("Past appointments cannot be confirmed");
                    if (appointment.state() == State.CONFIRMED) return appointment;
                    next = State.CONFIRMED;
                }
                case CANCEL -> {
                    if (!employee && (access == null || !access.admin()) && !start.isAfter(Instant.now())) {
                        throw conflict("Past appointments cannot be cancelled by the customer");
                    }
                    next = State.CANCELLED;
                }
                case COMPLETE, NO_SHOW -> {
                    next = change.action() == Action.COMPLETE ? State.COMPLETED : State.NO_SHOW;
                }
                default -> throw new IllegalStateException("Unexpected appointment action");
            }
            if (change.action() != Action.RESCHEDULE) {
                validateTransition(appointment.state(), next);
            }
            var entity = appointments.findById(id).orElseThrow();
            if (next == State.CANCELLED) {
                entity.cancel();
            } else {
                entity.change(utc(start), utc(end), AppointmentEntity.Status.valueOf(next.name()));
            }
            history(jdbc, id, access, switch (change.action()) {
                case RESCHEDULE -> "RESCHEDULED";
                case CANCEL -> "CANCELLED";
                case CONFIRM -> "CONFIRMED";
                case COMPLETE -> "COMPLETED";
                case NO_SHOW -> "NO_SHOW";
                default -> throw new IllegalStateException("Unexpected appointment action");
            }, start);
            Event event = switch (change.action()) {
                case RESCHEDULE -> start.equals(appointment.start()) ? null : Event.UPDATED;
                case CANCEL -> Event.CANCELLED;
                case CONFIRM -> Event.CONFIRMED;
                case COMPLETE -> Event.COMPLETED;
                default -> null;
            };
            if (event != null) {
                if (event == Event.COMPLETED) appointments.flush();
                emails.afterCommit(jdbc, company, id, appointment.customerId(), appointment.employeeId(), start, end, event);
            }
            notifyStatus(jdbc, company, id, start, end,
                    statusNotice(appointment.state(), next, change.action() == Action.RESCHEDULE && !start.equals(appointment.start())));
            boolean confirmedByClient = change.action() == Action.CONFIRM
                    && (access == null || !access.admin() && access.roles().contains(Role.CUSTOMER));
            if (confirmedByClient || (change.action() == Action.RESCHEDULE && event != null && next == State.CONFIRMED)) {
                appointments.flush();
                reminders.queueConfirmed(jdbc, company, id, confirmedByClient);
            }
            return new Appointment(id, appointment.customerId(), appointment.employeeId(), appointment.serviceId(),
                    start, end, appointment.price(), next, appointment.serviceName(), appointment.serviceCategory());
        });
    }

    Appointment edit(TenantDatabase db, Company company, long id, Access access, Edit request) {
        return update(db, company, id, access, request.state() == State.CANCELLED ? null : request.booking(), request.state());
    }

    Appointment changeState(TenantDatabase db, Company company, long id, Access access, State state) {
        return update(db, company, id, access, null, state);
    }

    private Appointment update(TenantDatabase db, Company company, long id, Access access, Booking booking, State next) {
        var initial = find(db.jdbc(), id);
        authorize(db.jdbc(), initial, access, null, null, Action.COMPLETE);
        long originalEmployee = initial.appointment().employeeId();
        long nextEmployee = booking == null ? originalEmployee : booking.employeeId();
        if (!access.admin() && (originalEmployee != nextEmployee
                || (next != State.COMPLETED && next != State.CANCELLED))) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        return persistence.write(company.database(), () -> {
            JdbcClient jdbc = persistence.jdbc();
            lockEmployee(Math.min(originalEmployee, nextEmployee));
            if (originalEmployee != nextEmployee) lockEmployee(Math.max(originalEmployee, nextEmployee));
            var stored = find(jdbc, id);
            authorize(jdbc, stored, access, null, null, Action.COMPLETE);
            var current = stored.appointment();
            if (current.employeeId() != originalEmployee) {
                throw conflict("The appointment is no longer editable");
            }

            if (next != current.state()) {
                validateTransition(current.state(), next);
            } else if (booking == null) {
                return current;
            }
            if (next == State.CANCELLED) {
                appointments.findById(id).orElseThrow().cancel();
                history(jdbc, id, access, next.name(), current.start());
                emails.afterCommit(jdbc, company, id, current.customerId(), current.employeeId(),
                        current.start(), current.end(), Event.CANCELLED);
                notifyStatus(jdbc, company, id, current.start(), current.end(), statusNotice(current.state(), next, false));
                return new Appointment(id, current.customerId(), current.employeeId(), current.serviceId(),
                        current.start(), current.end(), current.price(), next, current.serviceName(), current.serviceCategory());
            }
            var input = booking == null
                    ? new Booking(current.customerId(), originalEmployee, current.serviceId(), current.start())
                    : booking;
            long customer = input.customerId() == null ? current.customerId() : input.customerId();
            boolean serviceChanged = input.serviceId() != current.serviceId();
            boolean slotChanged = serviceChanged || nextEmployee != originalEmployee || !input.start().equals(current.start());
            boolean customerChanged = customer != current.customerId();
            if ((!access.admin() && (slotChanged || customerChanged))
                    || (input.price() != null && (!access.admin() || access.account() == null))) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN);
            }

            Instant now = Instant.now();
            if ((slotChanged || customerChanged) && (!current.start().isAfter(now) || !active(next))) {
                throw conflict("Only future, active appointments can change their details");
            }
            if (customerChanged) customerId(jdbc, access, customer);

            BigDecimal price = current.price();
            Instant end = current.end();
            boolean reopensFutureSlot = !active(current.state()) && active(next) && input.start().isAfter(now);
            if (slotChanged || reopensFutureSlot) {
                validateStart(input.start());
                var duration = Duration.between(current.start(), current.end());
                if (serviceChanged) {
                    var offering = offering(jdbc, input.serviceId());
                    duration = Duration.ofMinutes(offering.minutes());
                    price = offering.price();
                }
                end = input.start().plus(duration);
                boolean provides = jdbc.sql("""
                        SELECT EXISTS (SELECT 1 FROM employee_service WHERE employee_id = ? AND service_id = ?)
                        """).params(nextEmployee, input.serviceId()).query(Boolean.class).single();
                lockCalendar(jdbc);
                if (!provides || !available(jdbc, company, nextEmployee, input.start(), end, id)) {
                    throw new Unavailable();
                }
            }

            if (input.price() != null) price = input.price();

            appointments.findById(id).orElseThrow().edit(customer, nextEmployee, input.serviceId(),
                    utc(input.start()), utc(end), price, AppointmentEntity.Status.valueOf(next.name()));
            history(jdbc, id, access, next == current.state() ? "EDITED" : next.name(), input.start());
            Event event = switch (next) {
                case COMPLETED -> next != current.state() ? Event.COMPLETED : null;
                case CONFIRMED -> next != current.state() ? Event.CONFIRMED
                        : slotChanged || customerChanged ? Event.UPDATED : null;
                case PENDING -> next != current.state() || slotChanged || customerChanged ? Event.UPDATED : null;
                default -> null;
            };
            if (event != null) {
                if (event == Event.COMPLETED || customerChanged) appointments.flush();
                emails.afterCommit(jdbc, company, id, customer, nextEmployee, input.start(), end, event);
            }
            notifyStatus(jdbc, company, id, input.start(), end, statusNotice(current.state(), next, slotChanged));
            if (next == State.CONFIRMED && (slotChanged || customerChanged)) {
                appointments.flush();
                reminders.queueConfirmed(jdbc, company, id, false);
            }
            return new Appointment(id, customer, nextEmployee, input.serviceId(), input.start(), end, price, next);
        });
    }

    static StatusNotice statusNotice(State previous, State next, boolean rescheduled) {
        if (previous != next) {
            switch (next) {
                case CONFIRMED: return StatusNotice.CONFIRMED;
                case CANCELLED: return StatusNotice.CANCELLED;
                case COMPLETED: return StatusNotice.COMPLETED;
                default: break;
            }
        }
        return rescheduled && active(next) ? StatusNotice.RESCHEDULED : null;
    }

    private void notifyStatus(JdbcClient jdbc, Company company, long id, Instant start, Instant end, StatusNotice notice) {
        if (notice == null || !whatsApp.statusNotificationsConfigured()) return;
        // JDBC recipient lookup must see the JPA edit, including consent revocation when customer changes.
        appointments.flush();
        whatsApp.afterStatusCommit(jdbc, company, id, start, end, notice);
    }

    void validateTransition(State current, State next) {
        boolean allowed = switch (current) {
            case PENDING -> next == State.CONFIRMED || next == State.NO_SHOW || next == State.CANCELLED;
            case CONFIRMED -> next == State.COMPLETED || next == State.CANCELLED;
            case NO_SHOW -> next == State.CONFIRMED || next == State.CANCELLED;
            case COMPLETED, CANCELLED -> false;
        };
        if (!allowed) {
            throw conflict("Appointment cannot move from " + current + " to " + next);
        }
    }

    private static boolean active(State state) {
        return state == State.PENDING || state == State.CONFIRMED;
    }

    private void authorize(JdbcClient jdbc, Stored stored, Access access, String token, String email, Action action) {
        boolean owner = false;
        boolean operator = false;
        var appointment = stored.appointment();
        if (access == null) {
            owner = token != null && stored.tokenHash() != null && MessageDigest.isEqual(stored.tokenHash(), hash(token));
            if (!owner && email != null && !email.isBlank()) {
                owner = jdbc.sql("SELECT CASE WHEN a.guest_name IS NULL THEN c.email ELSE a.guest_email END FROM appointment a JOIN customer c ON c.id=a.customer_id WHERE a.id = ?")
                        .param(appointment.id()).query(String.class).optional()
                        .filter(address -> address.strip().equalsIgnoreCase(email.strip())).isPresent();
            }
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

    static void requireEmployeeRecord(JdbcClient jdbc, Access access) {
        if (!access.roles().contains(Role.EMPLOYEE) || access.account() == null
                || !jdbc.sql("SELECT EXISTS (SELECT 1 FROM employee WHERE account_id = ?)")
                    .param(access.account()).query(Boolean.class).single()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
    }

    static long customerId(JdbcClient jdbc, Access access, Long requested) {
        if (requested != null && (access.admin() || access.roles().contains(Role.EMPLOYEE))) {
            if (!access.admin()) requireEmployeeRecord(jdbc, access);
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

    private static boolean ownsCustomer(JdbcClient jdbc, Access access, long id) {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM customer WHERE id = ? AND account_id = ?)")
                .params(id, access.account()).query(Boolean.class).single();
    }

    static boolean closed(JdbcClient jdbc, LocalDate date) {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM business_closure WHERE closed_on = ?)")
                .param(date).query(Boolean.class).single();
    }

    static final class Unavailable extends RuntimeException {}

    private static void lockCalendar(JdbcClient jdbc) {
        jdbc.sql("SELECT id FROM calendar_guard WHERE id = 1 FOR SHARE").query(Integer.class).single();
    }

    private boolean available(JdbcClient jdbc, Company company, long id, Instant start, Instant end, long except) {
        ZoneId zone = ZoneId.of(company.zone());
        var localStart = start.atZone(zone);
        var localEnd = end.atZone(zone);
        if (!localStart.toLocalDate().equals(localEnd.toLocalDate())
                || !localStart.getOffset().equals(localEnd.getOffset())) {
            return false;
        }
        if (closed(jdbc, localStart.toLocalDate())) return false;
        boolean scheduled = jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM employee_schedule sch JOIN employee e ON e.id = sch.employee_id
                WHERE e.active AND sch.employee_id = ? AND weekday = ?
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
                AND status <> 'CANCELLED' AND starts < ? AND ends > ?)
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
        return jdbc.sql(SELECT + " WHERE a.id = ?").param(id).query(BookingService::read).optional()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Appointment not found"));
    }

    private static Stored read(java.sql.ResultSet rs, int row) throws java.sql.SQLException {
        return new Stored(new Appointment(rs.getLong("id"), rs.getLong("customer_id"), rs.getLong("employee_id"),
                rs.getLong("service_id"), rs.getObject("starts", LocalDateTime.class).toInstant(ZoneOffset.UTC),
                rs.getObject("ends", LocalDateTime.class).toInstant(ZoneOffset.UTC), rs.getBigDecimal("price"),
                State.valueOf(rs.getString("status")), rs.getString("service_name"),
                rs.getString("service_category"), rs.getString("customer_name"), rs.getString("employee_name")),
                rs.getBytes("guest_token_hash"));
    }

    private void history(JdbcClient jdbc, long id, Access access, String action, Instant start) {
        jdbc.sql("INSERT INTO appointment_history (appointment_id, actor_account_id, action, starts) VALUES (?, ?, ?, ?)")
                .param(id).param(access == null ? null : access.account()).param(action).param(utc(start)).update();
    }

    private String guestCode(int length) {
        var code = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            code.append(CODE_ALPHABET.charAt(RANDOM.nextInt(CODE_ALPHABET.length())));
        }
        return code.toString();
    }

    private static boolean isBookingCodeConflict(DataIntegrityViolationException failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof ConstraintViolationException violation) {
                String key = violation.getConstraintName();
                return key != null && (key.equals(CODE_INDEX) || key.endsWith("." + CODE_INDEX));
            }
        }
        return false;
    }

    private static class BookingCodeCollision extends RuntimeException {}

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

    enum Action { VIEW, RESCHEDULE, CONFIRM, CANCEL, COMPLETE, NO_SHOW }
    enum State { PENDING, CONFIRMED, CANCELLED, COMPLETED, NO_SHOW }

    record Booking(@Positive Long customerId, @Positive long employeeId, @Positive long serviceId,
                   @NotNull @Schema(example = "2027-01-15T15:30:00Z") Instant start,
                   @DecimalMin("0.00") @Digits(integer = 10, fraction = 2) BigDecimal price) {
        Booking(Long customerId, long employeeId, long serviceId, Instant start) {
            this(customerId, employeeId, serviceId, start, null);
        }
    }
    record Edit(@NotNull @jakarta.validation.Valid Booking booking, @NotNull State state) {}
    record Guest(@NotBlank @Size(max = 160) String name, @Email(regexp = ContactValidation.EMAIL) @Size(max = 254) String email,
                 @Pattern(regexp = "(?:\\+?[1-9][0-9]{6,14})?") String phone, boolean whatsAppOptIn) {
        Guest {
            email = CustomerIdentity.normalize(email);
            phone = phone == null || phone.isBlank() ? null : phone.strip();
            String number = WhatsAppBookings.internationalNumber(phone);
            if (!number.isEmpty()) phone = "+" + number;
        }
        @AssertTrue(message = "Provide a valid email or WhatsApp number")
        public boolean isContactPresent() { return email != null || !WhatsAppBookings.internationalNumber(phone).isEmpty(); }
    }
    record Change(@NotNull Action action, Instant start, @Size(max = 128) String token,
                  @Email(regexp = ContactValidation.EMAIL) @Size(max = 254) String email) {}
    record Appointment(long id, long customerId, long employeeId, long serviceId, Instant start, Instant end,
                       BigDecimal price, State state, String serviceName, String serviceCategory, String customerName,
                       String employeeName) {
        Appointment(long id, long customerId, long employeeId, long serviceId, Instant start, Instant end,
                    BigDecimal price, State state, String serviceName, String serviceCategory) {
            this(id, customerId, employeeId, serviceId, start, end, price, state, serviceName, serviceCategory, null, null);
        }
        Appointment(long id, long customerId, long employeeId, long serviceId, Instant start, Instant end,
                    BigDecimal price, State state) {
            this(id, customerId, employeeId, serviceId, start, end, price, state, null, null);
        }
    }
    record ReportRow(Appointment appointment, String customer, String employee, String service) {}
    record AppointmentReport(List<ReportRow> rows, long total, Map<LocalDate, Long> activity, Map<State, Long> states) {}
    private record ActivityEntry(LocalDateTime start, State state) {}
    record Reservation(Appointment appointment, String guestToken) {}
    private record Stored(Appointment appointment, byte[] tokenHash) {}
    record Slot(String time, Instant start) {}
    private record Schedule(LocalTime start, LocalTime end, int minutes) {}
    private record Interval(LocalDateTime start, LocalDateTime end) {}
    private record Offering(BigDecimal price, int minutes) {}
}
