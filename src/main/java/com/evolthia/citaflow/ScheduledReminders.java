package com.evolthia.citaflow;

import com.evolthia.citaflow.AppointmentEmails.Event;
import com.evolthia.citaflow.PlatformController.Access;
import com.evolthia.citaflow.PlatformController.Company;
import jakarta.mail.MessagingException;
import jakarta.validation.constraints.*;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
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
    private static final String COLUMNS = """
            r.id, r.customer_id, r.recipient_name, r.destination, r.subject, r.body, r.scheduled_at,
            r.status, r.sent_at, r.failure_reason, r.appointment_id, r.appointment_start,
            r.automatic_reminder, r.whatsapp_phone, r.whatsapp_status, r.whatsapp_sent_at, r.whatsapp_failure_reason
            """;
    private final JdbcClient master;
    private final TenantRegistry registry;
    private final AppointmentEmails emails;

    private final WhatsAppBookings whatsApp;

    ScheduledReminders(JdbcClient master, TenantRegistry registry, AppointmentEmails emails, WhatsAppBookings whatsApp) {
        this.master = master;
        this.registry = registry;
        this.emails = emails;
        this.whatsApp = whatsApp;
    }

    List<View> list(Company company, Access access) {
        return registry.database(company.database()).jdbc().sql("SELECT " + COLUMNS + """
                FROM scheduled_reminder r
                WHERE :admin OR EXISTS (
                    SELECT 1 FROM appointment a JOIN employee e ON e.id = a.employee_id
                    WHERE a.id = r.appointment_id AND e.account_id = :account
                )
                ORDER BY r.scheduled_at DESC, r.id DESC
                """).param("admin", access.admin()).param("account", access.account())
                .query(ScheduledReminders::read).list();
    }

    List<AppointmentEmailTemplates.View> templates(Company company) {
        return AppointmentEmailTemplates.list(registry.database(company.database()).jdbc()).stream()
                .filter(template -> template.event() == Event.REMINDER || template.event() == Event.GENERAL_REMINDER)
                .toList();
    }

    List<AppointmentEmailTemplates.PreviewImage> images(Company company, Event event) {
        if (event != Event.REMINDER && event != Event.GENERAL_REMINDER) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        return AppointmentEmailTemplates.previewImages(registry.database(company.database()).jdbc(), event);
    }

    Channels channels() {
        return new Channels(emails.configured(), whatsApp.remindersConfigured());
    }

    long schedule(Company company, Access access, Input input) {
        var channels = input.channels() == null ? List.of(Delivery.EMAIL) : input.channels();
        if (channels.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Selecciona al menos un canal de envío.");
        }
        boolean email = channels.contains(Delivery.EMAIL);
        boolean whatsapp = channels.contains(Delivery.WHATSAPP);
        if (email && !emails.configured()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "El correo de recordatorios no está configurado.");
        }
        if (whatsapp && !whatsApp.remindersConfigured()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "WhatsApp para recordatorios no está configurado.");
        }
        if (!access.admin() && input.appointmentId() == null) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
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
                if (!access.admin() && !Objects.equals(appointment.employeeAccount(), access.account())) {
                    throw new ResponseStatusException(HttpStatus.FORBIDDEN);
                }
                if (!appointment.active() || !input.start().isBefore(appointment.start())) {
                    throw new ResponseStatusException(HttpStatus.CONFLICT, "Reminder must precede an active appointment");
                }
                recipient = new Recipient(appointment.customer(), appointment.email(), appointment.phone());
            } else if (input.customerId() != null) {
                recipient = jdbc.sql("SELECT name, email, phone FROM customer WHERE id = ?").param(input.customerId())
                        .query((rs, row) -> new Recipient(rs.getString("name"), rs.getString("email"), rs.getString("phone")))
                        .optional().orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Customer not found"));
            } else {
                recipient = new Recipient(input.name() == null || input.name().isBlank() ? "cliente" : input.name().strip(),
                        input.email(), input.phone());
            }
            if (email && (recipient.email() == null || !recipient.email().matches(ContactValidation.EMAIL))) {
                throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "El destinatario necesita un correo electrónico válido.");
            }
            String phone = whatsapp ? WhatsAppBookings.internationalNumber(recipient.phone()) : "";
            if (whatsapp && phone.isEmpty()) {
                throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "El destinatario necesita un teléfono de WhatsApp con indicativo.");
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
            if (whatsapp && !WhatsAppBookings.validReminderBody(body)) {
                throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "El mensaje de WhatsApp debe tener entre 1 y 950 caracteres después de completar las variables.");
            }
            Long customerId = appointment == null ? input.customerId() : Long.valueOf(appointment.customerId());
            long id = insert(jdbc, customerId, recipient, subject, body, input.start(), input.appointmentId(),
                    appointment == null ? null : appointment.start(), false, email, phone);
            // Snapshot the attachments along with the edited message.
            if (email && input.includeAttachments()) {
                jdbc.sql("""
                        INSERT INTO scheduled_reminder_attachment (reminder_id, file_name, image_type, image_data)
                        SELECT ?, file_name, image_type, image_data FROM appointment_email_attachment
                        WHERE event_type = ? ORDER BY id
                        """).params(id, event.name()).update();
            }
            return id;
        }));
    }

    void queueConfirmed(JdbcClient jdbc, Company company, long appointmentId, boolean clientConfirmed) {
        if (!clientConfirmed) {
            boolean wasScheduled = jdbc.sql("""
                    SELECT EXISTS (SELECT 1 FROM scheduled_reminder WHERE appointment_id = ? AND automatic_reminder)
                    """).param(appointmentId).query(Boolean.class).single();
            if (!wasScheduled) return;
        }
        AppointmentDetails details = appointment(jdbc, appointmentId);
        if (!details.confirmed()) return;
        jdbc.sql("""
                UPDATE scheduled_reminder
                SET status = IF(status = 'PENDING', 'CANCELLED', status),
                    whatsapp_status = IF(whatsapp_status = 'PENDING', 'CANCELLED', whatsapp_status)
                WHERE appointment_id = ? AND automatic_reminder
                """).param(appointmentId).update();
        Instant sendAt = details.start().minus(1, ChronoUnit.HOURS);
        if (!sendAt.isAfter(Instant.now())) return;
        var template = AppointmentEmailTemplates.resolve(jdbc, Event.REMINDER);
        var values = AppointmentEmails.appointmentValues(company, appointmentId, details.customer(),
                details.employee(), details.start(), details.end());
        String subject = AppointmentEmailTemplates.render(template.subject(), values).replaceAll("[\r\n]", " ");
        subject = subject.substring(0, subject.offsetByCodePoints(0, Math.min(200, subject.codePointCount(0, subject.length()))));
        String body = AppointmentEmailTemplates.render(template.body(), values);
        String phone = details.whatsAppOptIn() ? WhatsAppBookings.internationalNumber(details.phone()) : "";
        boolean email = details.email() != null && !details.email().isBlank() && details.email().matches(ContactValidation.EMAIL);
        if (!email && phone.isEmpty()) return;
        insert(jdbc, details.customerId(), new Recipient(details.customer(), details.email(), details.phone()),
                subject, body, sendAt, appointmentId, details.start(), true, email, phone);
    }

    private long insert(JdbcClient jdbc, Long customerId, Recipient recipient, String subject, String body,
                        Instant sendAt, Long appointmentId, Instant appointmentStart, boolean automatic, boolean email, String phone) {
        var key = new GeneratedKeyHolder();
        jdbc.sql("""
                INSERT INTO scheduled_reminder
                (customer_id, recipient_name, destination, channel, subject, body, scheduled_at, status,
                 appointment_id, appointment_start, automatic_reminder, whatsapp_phone, whatsapp_status)
                VALUES (:customer, :name, :email, :channel, :subject, :body, :start, :status, :appointment,
                        :appointmentStart, :automatic, :phone, :whatsappStatus)
                """).param("customer", customerId).param("name", recipient.name())
                .param("email", email && recipient.email() != null ? recipient.email() : "")
                .param("channel", email ? "EMAIL" : "WHATSAPP").param("status", email ? "PENDING" : "SKIPPED")
                .param("subject", subject).param("body", body).param("start", BookingService.utc(sendAt))
                .param("appointment", appointmentId)
                .param("appointmentStart", appointmentStart == null ? null : BookingService.utc(appointmentStart))
                .param("automatic", automatic).param("phone", phone.isEmpty() ? null : phone)
                .param("whatsappStatus", phone.isEmpty() ? null : "PENDING").update(key, "id");
        return Objects.requireNonNull(key.getKey()).longValue();
    }

    void cancel(Company company, Access access, long id) {
        int updated = registry.database(company.database()).jdbc().sql("""
                UPDATE scheduled_reminder r
                SET r.status = IF(r.status = 'PENDING', 'CANCELLED', r.status),
                    r.whatsapp_status = IF(r.whatsapp_status = 'PENDING', 'CANCELLED', r.whatsapp_status)
                WHERE r.id = :id AND NOT r.automatic_reminder
                AND (r.status = 'PENDING' OR r.whatsapp_status = 'PENDING')
                AND (:admin OR EXISTS (
                    SELECT 1 FROM appointment a JOIN employee e ON e.id = a.employee_id
                    WHERE a.id = r.appointment_id AND e.account_id = :account
                ))
                """).param("id", id).param("admin", access.admin()).param("account", access.account()).update();
        if (updated != 1) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Only pending manual reminders can be cancelled");
        }
    }

    @Scheduled(fixedDelayString = "${citaflow.reminders.poll-ms:30000}", initialDelayString = "${citaflow.reminders.poll-ms:30000}")
    void dispatch() {
        if (!emails.configured() && !whatsApp.remindersConfigured()) return;
        var companies = master.sql("""
                SELECT id, slug, name, zone_id, currency, database_name FROM company WHERE status = 'ACTIVE'
                AND NOT EXISTS (SELECT 1 FROM subscription s WHERE s.company_id = company.id
                    AND s.expires_at_utc <= UTC_TIMESTAMP())
                """).query((rs, row) -> new Company(rs.getLong("id"), rs.getString("slug"),
                rs.getString("name"), rs.getString("zone_id"), rs.getString("currency"),
                rs.getString("database_name"), true)).list();
        for (Company company : companies) {
            try {
                JdbcClient jdbc = registry.database(company.database()).jdbc();
                if (emails.configured()) dispatch(company, jdbc, Delivery.EMAIL);
                if (whatsApp.remindersConfigured()) dispatch(company, jdbc, Delivery.WHATSAPP);
            } catch (RuntimeException failure) {
                LOG.warn("Reminder polling failed: company={}, error={}", company.slug(), failure.getClass().getSimpleName());
            }
        }
    }

    private void dispatch(Company company, JdbcClient jdbc, Delivery delivery) {
        String status = delivery.status;
        String claimed = delivery.claimed;
        String sent = delivery.sent;
        String failure = delivery.failure;
        jdbc.sql("""
                UPDATE scheduled_reminder SET %s = 'FAILED', %s = 'Envío sin confirmación'
                WHERE %s = 'SENDING' AND %s < UTC_TIMESTAMP(6) - INTERVAL 15 MINUTE
                """.formatted(status, failure, status, claimed)).update();
        var due = jdbc.sql("SELECT " + COLUMNS + """
                FROM scheduled_reminder r WHERE r.%s = 'PENDING' AND r.scheduled_at <= UTC_TIMESTAMP(6)
                ORDER BY r.scheduled_at, r.id LIMIT 100
                """.formatted(status)).query(ScheduledReminders::read).list();
        for (View reminder : due) {
            int claimedRows = jdbc.sql("""
                    UPDATE scheduled_reminder SET %s = 'SENDING', %s = UTC_TIMESTAMP(6)
                    WHERE id = ? AND %s = 'PENDING'
                    """.formatted(status, claimed, status)).param(reminder.id()).update();
            if (claimedRows != 1) continue;
            try {
                AppointmentDetails details = reminder.appointmentId() == null ? null : appointment(jdbc, reminder.appointmentId());
                if (!current(details, reminder, delivery)) {
                    finish(jdbc, reminder.id(), delivery, "CANCELLED", "La cita o los datos del destinatario cambiaron");
                    continue;
                }
                if (delivery == Delivery.WHATSAPP) {
                    var rejection = details != null && whatsApp.appointmentReminderConfigured()
                            ? whatsApp.sendAppointmentReminder(reminder.phone(), company, reminder.appointmentId(),
                                    details.customer(), details.service(), details.start())
                            : details == null
                                    ? whatsApp.sendGeneralReminder(reminder.phone(), reminder.body())
                                    : whatsApp.sendReminder(reminder.phone(), reminder.body());
                    if (rejection.isPresent()) {
                        finish(jdbc, reminder.id(), delivery, "FAILED", rejection.get());
                        continue;
                    }
                } else {
                    var images = attachments(jdbc, reminder.id());
                    emails.sendReminder(reminder.email(), reminder.subject(), reminder.body(), images, company);
                }
                jdbc.sql("""
                        UPDATE scheduled_reminder SET %s = 'SENT', %s = UTC_TIMESTAMP(6)
                        WHERE id = ? AND %s = 'SENDING'
                        """.formatted(status, sent, status)).param(reminder.id()).update();
            } catch (MessagingException | RuntimeException exception) {
                LOG.warn("Reminder delivery failed: company={}, reminder={}, channel={}, error={}",
                        company.slug(), reminder.id(), delivery, exception.getClass().getSimpleName());
                finish(jdbc, reminder.id(), delivery, "FAILED", "El proveedor no confirmó el envío");
            }
        }
    }

    private boolean current(AppointmentDetails current, View reminder, Delivery delivery) {
        if (current == null) return true;
        return current.active() && (!reminder.automatic() || current.confirmed())
                && current.start().isAfter(Instant.now()) && current.start().equals(reminder.appointmentStart())
                && (delivery == Delivery.EMAIL ? Objects.equals(current.email(), reminder.email())
                    : Objects.equals(WhatsAppBookings.internationalNumber(current.phone()), reminder.phone())
                        && (!reminder.automatic() || current.whatsAppOptIn()));
    }

    private static void finish(JdbcClient jdbc, long id, Delivery delivery, String state, String reason) {
        jdbc.sql("UPDATE scheduled_reminder SET %s = ?, %s = ? WHERE id = ? AND %s = 'SENDING'"
                .formatted(delivery.status, delivery.failure, delivery.status)).params(state, reason, id).update();
    }

    private List<AppointmentEmailTemplates.Image> attachments(JdbcClient jdbc, long id) {
        return jdbc.sql("""
                SELECT id, file_name, image_type, image_data FROM scheduled_reminder_attachment
                WHERE reminder_id = ? ORDER BY id
                """).param(id).query((rs, row) -> new AppointmentEmailTemplates.Image(rs.getLong("id"),
                rs.getString("file_name"), rs.getString("image_type"), rs.getBytes("image_data"))).list();
    }

    enum Delivery {
        EMAIL("", "sent_at", "failure_reason"), WHATSAPP("whatsapp_", "whatsapp_sent_at", "whatsapp_failure_reason");

        private final String status;
        private final String claimed;
        private final String sent;
        private final String failure;

        Delivery(String prefix, String sent, String failure) {
            status = prefix + "status";
            claimed = prefix + "claimed_at";
            this.sent = sent;
            this.failure = failure;
        }
    }

    private static View read(java.sql.ResultSet rs, int row) throws java.sql.SQLException {
        LocalDateTime sent = rs.getObject("sent_at", LocalDateTime.class);
        LocalDateTime whatsAppSent = rs.getObject("whatsapp_sent_at", LocalDateTime.class);
        return new View(rs.getLong("id"), rs.getObject("customer_id", Long.class),
                rs.getString("recipient_name"), rs.getString("destination"), rs.getString("subject"),
                rs.getString("body"), rs.getObject("scheduled_at", LocalDateTime.class).toInstant(ZoneOffset.UTC),
                rs.getString("status"), sent == null ? null : sent.toInstant(ZoneOffset.UTC), rs.getString("failure_reason"),
                rs.getObject("appointment_id", Long.class),
                rs.getObject("appointment_start", LocalDateTime.class) == null ? null
                        : rs.getObject("appointment_start", LocalDateTime.class).toInstant(ZoneOffset.UTC),
                rs.getBoolean("automatic_reminder"), rs.getString("whatsapp_phone"), rs.getString("whatsapp_status"),
                whatsAppSent == null ? null : whatsAppSent.toInstant(ZoneOffset.UTC), rs.getString("whatsapp_failure_reason"));
    }

    private AppointmentDetails appointment(JdbcClient jdbc, long id) {
        return jdbc.sql("""
                SELECT a.customer_id, a.starts, a.ends, a.status, a.whatsapp_opt_in_phone, COALESCE(a.guest_name,c.name) AS customer,
                       CASE WHEN a.guest_name IS NULL THEN c.email ELSE a.guest_email END AS email,
                       CASE WHEN a.guest_contact_snapshot THEN a.whatsapp_opt_in_phone ELSE c.phone END AS phone,
                       e.name AS employee, e.account_id AS employee_account, s.name AS service
                FROM appointment a JOIN customer c ON c.id = a.customer_id JOIN employee e ON e.id = a.employee_id
                JOIN service s ON s.id = a.service_id
                WHERE a.id = ?
                """).param(id).query((rs, row) -> new AppointmentDetails(rs.getLong("customer_id"),
                        rs.getString("customer"), rs.getString("email"), rs.getString("phone"),
                        rs.getString("employee"), rs.getString("service"), rs.getObject("employee_account", Long.class),
                        rs.getObject("starts", LocalDateTime.class).toInstant(ZoneOffset.UTC),
                        rs.getObject("ends", LocalDateTime.class).toInstant(ZoneOffset.UTC),
                        List.of("PENDING", "CONFIRMED").contains(rs.getString("status")),
                        "CONFIRMED".equals(rs.getString("status")),
                        WhatsAppBookings.internationalNumber(rs.getString("phone")).equals(rs.getString("whatsapp_opt_in_phone"))))
                .optional().orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Appointment not found"));
    }

    private record AppointmentDetails(long customerId, String customer, String email, String phone, String employee, String service,
                                      Long employeeAccount, Instant start, Instant end, boolean active, boolean confirmed,
                                      boolean whatsAppOptIn) {}

    record Input(@Positive Long appointmentId, @Positive Long customerId, @Size(max = 160) String name,
                 @Email(regexp = ContactValidation.EMAIL) @Size(max = 254) String email,
                 @Pattern(regexp = ContactValidation.PHONE) String phone,
                 @NotBlank @Size(max = 200) String subject, @NotBlank @Size(max = 8000) String body,
                 @NotNull @Future Instant start, boolean includeAttachments, @Size(max = 2) List<@NotNull Delivery> channels) {}
    record Channels(boolean email, boolean whatsapp) {}
    record View(long id, Long customerId, String recipient, String email, String subject, String body,
                Instant start, String state, Instant sentAt, String failureReason, Long appointmentId, Instant appointmentStart,
                boolean automatic, String phone, String whatsAppState, Instant whatsAppSentAt, String whatsAppFailureReason) {}
    private record Recipient(String name, String email, String phone) {}
}
