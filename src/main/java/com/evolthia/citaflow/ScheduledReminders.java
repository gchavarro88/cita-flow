package com.evolthia.citaflow;

import com.evolthia.citaflow.AppointmentEmails.Event;
import com.evolthia.citaflow.PlatformController.Company;
import com.evolthia.citaflow.TenantRegistry.TenantDatabase;
import jakarta.mail.MessagingException;
import jakarta.validation.constraints.*;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

@Service
class ScheduledReminders {
    private static final Logger LOG = LoggerFactory.getLogger(ScheduledReminders.class);
    private final JdbcClient master;
    private final TenantRegistry registry;
    private final AppointmentEmails emails;

    ScheduledReminders(JdbcClient master, TenantRegistry registry, AppointmentEmails emails) {
        this.master = master;
        this.registry = registry;
        this.emails = emails;
    }

    List<View> list(Company company) {
        return registry.database(company.database()).jdbc().sql("""
                SELECT id, customer_id, recipient_name, destination, subject, body, scheduled_at,
                       status, sent_at, failure_reason, appointment_id, appointment_start
                FROM scheduled_reminder ORDER BY scheduled_at DESC, id DESC
                """).query(ScheduledReminders::read).list();
    }

    long schedule(Company company, Input input) {
        if (!emails.configured()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Email delivery is not configured");
        }
        if (!input.start().isAfter(Instant.now()) || input.subject().contains("\r") || input.subject().contains("\n")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid reminder time or subject");
        }
        Event event = input.appointmentId() == null ? Event.GENERAL_REMINDER : Event.REMINDER;
        AppointmentEmailTemplates.validateVariables(event, input.subject());
        AppointmentEmailTemplates.validateVariables(event, input.body());
        var database = registry.database(company.database());
        return Objects.requireNonNull(database.transaction().execute(status -> {
            var jdbc = database.jdbc();
            Recipient recipient;
            AppointmentDetails appointment = input.appointmentId() == null ? null : appointment(jdbc, input.appointmentId());
            if (appointment != null) {
                if (!appointment.active() || !input.start().isBefore(appointment.start())) {
                    throw new ResponseStatusException(HttpStatus.CONFLICT, "Reminder must precede an active appointment");
                }
                recipient = new Recipient(appointment.customer(), appointment.email());
            } else if (input.customerId() != null) {
                recipient = jdbc.sql("SELECT name, email FROM customer WHERE id = ?").param(input.customerId())
                        .query((rs, row) -> new Recipient(rs.getString("name"), rs.getString("email")))
                        .optional().orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Customer not found"));
            } else {
                recipient = new Recipient(input.name() == null || input.name().isBlank() ? "cliente" : input.name().strip(),
                        input.email());
            }
            if (recipient.email() == null || recipient.email().isBlank() || !recipient.email().matches(ContactValidation.EMAIL)) {
                throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "Provide a valid recipient email address");
            }
            var local = (appointment == null ? input.start() : appointment.start()).atZone(ZoneId.of(company.zone()));
            Map<String, String> variables = new java.util.HashMap<>(Map.of("empresa", company.name(), "cliente", recipient.name(),
                    "dia", local.format(DateTimeFormatter.ofPattern("dd/MM/uuuu")),
                    "horario", local.format(DateTimeFormatter.ofPattern("HH:mm")), "zonaHoraria", company.zone()));
            if (appointment != null) {
                variables.put("cita", Long.toString(input.appointmentId()));
                variables.put("profesional", appointment.employee());
            }
            String subject = AppointmentEmailTemplates.render(input.subject(), variables).replaceAll("[\r\n]", " ");
            String body = AppointmentEmailTemplates.render(input.body(), variables);
            if (subject.length() > 200) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Rendered subject is too long");
            }
            var key = new GeneratedKeyHolder();
            jdbc.sql("""
                    INSERT INTO scheduled_reminder
                    (customer_id, recipient_name, destination, channel, subject, body, scheduled_at, appointment_id, appointment_start)
                    VALUES (:customer, :name, :email, 'EMAIL', :subject, :body, :start, :appointment, :appointmentStart)
                    """).param("customer", appointment == null ? input.customerId() : appointment.customerId()).param("name", recipient.name())
                    .param("email", recipient.email()).param("subject", subject).param("body", body)
                    .param("start", BookingService.utc(input.start())).param("appointment", input.appointmentId())
                    .param("appointmentStart", appointment == null ? null : BookingService.utc(appointment.start())).update(key, "id");
            long id = Objects.requireNonNull(key.getKey()).longValue();
            // Snapshot the attachments along with the edited message.
            if (input.includeAttachments()) {
                jdbc.sql("""
                        INSERT INTO scheduled_reminder_attachment (reminder_id, file_name, image_type, image_data)
                        SELECT ?, file_name, image_type, image_data FROM appointment_email_attachment
                        WHERE event_type = ? ORDER BY id
                        """).params(id, event.name()).update();
            }
            return id;
        }));
    }

    void cancel(Company company, long id) {
        int updated = registry.database(company.database()).jdbc().sql("""
                UPDATE scheduled_reminder SET status = 'CANCELLED' WHERE id = ? AND status = 'PENDING'
                """).param(id).update();
        if (updated != 1) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Only pending reminders can be cancelled");
        }
    }

    @Scheduled(fixedDelayString = "${citaflow.reminders.poll-ms:30000}", initialDelayString = "${citaflow.reminders.poll-ms:30000}")
    void dispatch() {
        if (!emails.configured()) return;
        var companies = master.sql("""
                SELECT id, slug, name, zone_id, currency, database_name FROM company WHERE status = 'ACTIVE'
                """).query((rs, row) -> new Company(rs.getLong("id"), rs.getString("slug"),
                rs.getString("name"), rs.getString("zone_id"), rs.getString("currency"),
                rs.getString("database_name"), true)).list();
        for (Company company : companies) {
            try {
                dispatch(company, registry.database(company.database()));
            } catch (RuntimeException failure) {
                LOG.warn("Reminder polling failed: company={}, error={}", company.slug(), failure.getClass().getSimpleName());
            }
        }
    }

    private void dispatch(Company company, TenantDatabase database) {
        var jdbc = database.jdbc();
        jdbc.sql("""
                UPDATE scheduled_reminder SET status = 'FAILED', failure_reason = 'Envío sin confirmación'
                WHERE status = 'SENDING' AND claimed_at < UTC_TIMESTAMP(6) - INTERVAL 15 MINUTE
                """).update();
        var due = jdbc.sql("""
                SELECT id, customer_id, recipient_name, destination, subject, body, scheduled_at,
                       status, sent_at, failure_reason, appointment_id, appointment_start FROM scheduled_reminder
                WHERE status = 'PENDING' AND scheduled_at <= UTC_TIMESTAMP(6)
                ORDER BY scheduled_at, id LIMIT 100
                """).query(ScheduledReminders::read).list();
        for (View reminder : due) {
            int claimed = jdbc.sql("""
                    UPDATE scheduled_reminder SET status = 'SENDING', claimed_at = UTC_TIMESTAMP(6)
                    WHERE id = ? AND status = 'PENDING'
                    """).param(reminder.id()).update();
            if (claimed != 1) continue;
            try {
                var images = jdbc.sql("""
                        SELECT id, file_name, image_type, image_data FROM scheduled_reminder_attachment
                        WHERE reminder_id = ? ORDER BY id
                        """).param(reminder.id()).query((rs, row) -> new AppointmentEmailTemplates.Image(
                        rs.getLong("id"), rs.getString("file_name"), rs.getString("image_type"), rs.getBytes("image_data"))).list();
                if (reminder.appointmentId() == null) {
                    emails.sendReminder(reminder.email(), reminder.subject(), reminder.body(), images, company);
                } else {
                    AppointmentDetails appointment = appointment(jdbc, reminder.appointmentId());
                    if (!appointment.active() || !appointment.start().isAfter(Instant.now())
                            || !appointment.start().equals(reminder.appointmentStart())
                            || !Objects.equals(appointment.email(), reminder.email())) {
                        jdbc.sql("UPDATE scheduled_reminder SET status = 'CANCELLED', failure_reason = 'La cita cambió o ya no está activa' WHERE id = ? AND status = 'SENDING'")
                                .param(reminder.id()).update();
                        continue;
                    }
                    emails.sendAppointmentReminder(reminder.email(), reminder.subject(), reminder.body(), images,
                            company, reminder.appointmentId(), appointment.start(), appointment.end());
                }
                jdbc.sql("""
                        UPDATE scheduled_reminder SET status = 'SENT', sent_at = UTC_TIMESTAMP(6)
                        WHERE id = ? AND status = 'SENDING'
                        """).param(reminder.id()).update();
            } catch (MessagingException | RuntimeException failure) {
                LOG.warn("Reminder delivery failed: company={}, reminder={}, error={}",
                        company.slug(), reminder.id(), failure.getClass().getSimpleName());
                jdbc.sql("""
                        UPDATE scheduled_reminder SET status = 'FAILED', failure_reason = 'El servicio de correo no confirmó el envío'
                        WHERE id = ? AND status = 'SENDING'
                        """).param(reminder.id()).update();
            }
        }
    }

    private static View read(java.sql.ResultSet rs, int row) throws java.sql.SQLException {
        LocalDateTime sent = rs.getObject("sent_at", LocalDateTime.class);
        return new View(rs.getLong("id"), rs.getObject("customer_id", Long.class),
                rs.getString("recipient_name"), rs.getString("destination"), rs.getString("subject"),
                rs.getString("body"), rs.getObject("scheduled_at", LocalDateTime.class).toInstant(ZoneOffset.UTC),
                rs.getString("status"), sent == null ? null : sent.toInstant(ZoneOffset.UTC), rs.getString("failure_reason"),
                rs.getObject("appointment_id", Long.class),
                rs.getObject("appointment_start", LocalDateTime.class) == null ? null
                        : rs.getObject("appointment_start", LocalDateTime.class).toInstant(ZoneOffset.UTC));
    }

    private AppointmentDetails appointment(JdbcClient jdbc, long id) {
        return jdbc.sql("""
                SELECT a.customer_id, a.starts, a.ends, a.status, c.name AS customer, c.email, e.name AS employee
                FROM appointment a JOIN customer c ON c.id = a.customer_id JOIN employee e ON e.id = a.employee_id
                WHERE a.id = ?
                """).param(id).query((rs, row) -> new AppointmentDetails(rs.getLong("customer_id"),
                        rs.getString("customer"), rs.getString("email"), rs.getString("employee"),
                        rs.getObject("starts", LocalDateTime.class).toInstant(ZoneOffset.UTC),
                        rs.getObject("ends", LocalDateTime.class).toInstant(ZoneOffset.UTC),
                        List.of("PENDING", "CONFIRMED").contains(rs.getString("status"))))
                .optional().orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Appointment not found"));
    }

    private record AppointmentDetails(long customerId, String customer, String email, String employee,
                                      Instant start, Instant end, boolean active) {}

    record Input(@Positive Long appointmentId, @Positive Long customerId, @Size(max = 160) String name,
                 @Email(regexp = ContactValidation.EMAIL) @Size(max = 254) String email,
                 @NotBlank @Size(max = 200) String subject, @NotBlank @Size(max = 8000) String body,
                 @NotNull @Future Instant start, boolean includeAttachments) {}
    record View(long id, Long customerId, String recipient, String email, String subject, String body,
                Instant start, String state, Instant sentAt, String failureReason, Long appointmentId, Instant appointmentStart) {}
    private record Recipient(String name, String email) {}
}
