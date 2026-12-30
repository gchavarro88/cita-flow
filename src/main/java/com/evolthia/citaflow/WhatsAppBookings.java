package com.evolthia.citaflow;

import com.evolthia.citaflow.EmailLayout.Action;
import com.evolthia.citaflow.EmailLayout.Kind;
import com.evolthia.citaflow.PlatformController.Company;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import org.springframework.jdbc.core.simple.JdbcClient;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Component
class WhatsAppBookings {
    static final String REMINDER_IMAGE_PATH = "/api/v1/public/branding/whatsapp-reminder.png";
    private static final String DEFAULT_REMINDER_IMAGE = "https://citaflow.evolthia.com" + REMINDER_IMAGE_PATH;
    private static final String LEGACY_BOOKING_TEMPLATE = "citaflow_reserva_agendada_v1";
    private static final String LINK_BOOKING_TEMPLATE = "citaflow_reserva_enlaces_v3";
    private static final List<Kind> LEGACY_BUTTONS = List.of(
            Kind.CONFIRM, Kind.RESCHEDULE, Kind.CANCEL, Kind.GOOGLE, Kind.MICROSOFT, Kind.CALENDAR);

    private static final Logger LOG = LoggerFactory.getLogger(WhatsAppBookings.class);
    private static final List<Kind> MANAGEMENT_LINKS = List.of(Kind.CONFIRM, Kind.CANCEL, Kind.RESCHEDULE);
    private static final List<String> BODY_FIELDS = List.of(
            "cliente", "empresa", "profesional", "cita", "dia", "horario", "zonaHoraria");

    private final TenantRegistry tenants;
    private final PlatformController platform;
    private final ObjectMapper json;
    private final boolean enabled;
    private final String accessToken;
    private final String senderId;
    private final String template;
    private final boolean legacyBooking;
    private final String language;
    private final boolean reminderEnabled;
    private final String reminderTemplate;
    private final String reminderLanguage;
    private final String appointmentReminderTemplate;
    private final String reminderImageUrl;
    private final String generalReminderTextTemplate;
    private final boolean statusEnabled;
    @Value("${CITAFLOW_WHATSAPP_PROFESSIONAL_ENABLED:false}")
    private boolean professionalEnabled;
    @Value("${CITAFLOW_WHATSAPP_COMPANY_BOOKING_ENABLED:false}")
    private boolean companyBookingEnabled;
    @Value("${CITAFLOW_WHATSAPP_COMPANY_BOOKING_TEMPLATE:citaflow_reserva_empresa_v1}")
    private String companyBookingTemplate = "citaflow_reserva_empresa_v1";
    private static final String COMPANY_BOOKING_TEMPLATE = "citaflow_reserva_empresa_v1";
    private static final String PROFESSIONAL_BOOKING_TEMPLATE = "citaflow_reserva_profesional_v1";
    private final String statusTemplate;
    private final String statusLanguage;
    private final byte[] signingKey;
    private final URI messagesUri;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final ThreadPoolExecutor delivery = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(128), task -> new Thread(task, "whatsapp-booking"));

    WhatsAppBookings(TenantRegistry tenants, PlatformController platform, ObjectMapper json,
                     @Value("${CITAFLOW_WHATSAPP_BOOKING_ENABLED:false}") boolean enabled,
                     @Value("${CITAFLOW_WHATSAPP_API_VERSION:v25.0}") String version,
                     @Value("${CITAFLOW_WHATSAPP_PHONE_NUMBER_ID:}") String senderId,
                     @Value("${CITAFLOW_WHATSAPP_ACCESS_TOKEN:}") String accessToken,
                     @Value("${CITAFLOW_WHATSAPP_BOOKING_TEMPLATE:citaflow_reserva_agendada_v2}") String template,
                     @Value("${CITAFLOW_WHATSAPP_BOOKING_LANGUAGE:es_CO}") String language,
                     @Value("${CITAFLOW_WHATSAPP_APP_SECRET:}") String appSecret,
                     @Value("${CITAFLOW_WHATSAPP_REMINDER_ENABLED:false}") boolean reminderEnabled,
                     @Value("${CITAFLOW_WHATSAPP_REMINDER_TEMPLATE:citaflow_recordatorio_cita_v1}") String reminderTemplate,
                     @Value("${CITAFLOW_WHATSAPP_REMINDER_LANGUAGE:${CITAFLOW_WHATSAPP_BOOKING_LANGUAGE:es_CO}}") String reminderLanguage,
                     @Value("${CITAFLOW_WHATSAPP_REMINDER_IMAGE_URL:}") String reminderImageUrl,
                     @Value("${CITAFLOW_WHATSAPP_APPOINTMENT_REMINDER_TEMPLATE:}") String appointmentReminderTemplate,
                     @Value("${CITAFLOW_WHATSAPP_GENERAL_REMINDER_TEXT_TEMPLATE:}") String generalReminderTextTemplate,
                     @Value("${CITAFLOW_WHATSAPP_STATUS_ENABLED:false}") boolean statusEnabled,
                     @Value("${CITAFLOW_WHATSAPP_STATUS_TEMPLATE:citaflow_estado_cita_v1}") String statusTemplate,
                     @Value("${CITAFLOW_WHATSAPP_STATUS_LANGUAGE:es_CO}") String statusLanguage) {
        this.tenants = tenants;
        this.platform = platform;
        this.json = json;
        this.senderId = senderId;
        this.accessToken = accessToken;
        this.template = template;
        this.legacyBooking = LEGACY_BOOKING_TEMPLATE.equals(template);
        this.language = language;
        this.reminderTemplate = reminderTemplate;
        this.reminderLanguage = reminderLanguage;
        this.statusTemplate = statusTemplate;
        this.statusLanguage = statusLanguage;
        this.appointmentReminderTemplate = appointmentReminderTemplate.strip();
        this.generalReminderTextTemplate = generalReminderTextTemplate.strip();
        // The v1 reminder has different approved components in the two WABAs.
        // Both approved reservation templates in the original WABA use the image reminder.
        // The v2 reservation belongs to the newer WABA, whose reminder has no header.
        boolean oldAccountFormat = legacyBooking || LINK_BOOKING_TEMPLATE.equals(template);
        String configuredImage = reminderImageUrl.strip();
        this.reminderImageUrl = "citaflow_recordatorio_cita_v1".equals(reminderTemplate)
                ? (oldAccountFormat ? (configuredImage.isEmpty() ? DEFAULT_REMINDER_IMAGE : configuredImage) : "")
                : configuredImage;
        this.signingKey = appSecret.getBytes(StandardCharsets.UTF_8);
        this.enabled = enabled && version.matches("v[0-9]+\\.[0-9]+") && senderId.matches("[0-9]+")
                && !accessToken.isBlank() && !template.isBlank() && !language.isBlank()
                && (!oldAccountFormat || !appSecret.isBlank());
        this.messagesUri = this.enabled
                ? URI.create("https://graph.facebook.com/" + version + "/" + senderId + "/messages") : null;
        this.reminderEnabled = this.enabled && reminderEnabled && !reminderTemplate.isBlank() && !reminderLanguage.isBlank();
        this.statusEnabled = this.enabled && statusEnabled && !statusTemplate.isBlank() && !statusLanguage.isBlank();
        if (enabled && !this.enabled) {
            LOG.warn("WhatsApp booking notifications are disabled because the configuration is incomplete");
        }
    }

    boolean remindersConfigured() {
        return reminderEnabled;
    }

    static String reminderText(String body) {
        return body.replaceAll("(?U)\\s+", " ").strip();
    }

    static boolean validReminderBody(String body) {
        String text = reminderText(body);
        return !text.isEmpty() && text.codePointCount(0, text.length()) <= 950;
    }

    Optional<String> sendReminder(String phone, String body) {
        String recipient = internationalNumber(phone);
        if (!reminderEnabled) return Optional.of("WhatsApp para recordatorios no está configurado");
        if (recipient.isEmpty()) return Optional.of("El número de WhatsApp no es válido");
        if (!validReminderBody(body)) return Optional.of("El mensaje de WhatsApp debe tener entre 1 y 950 caracteres");
        return post(reminderPayload(recipient, body));
    }

    // Retention/general notices can use a separately approved marketing template with no image.
    // The old template remains the fallback until that new template is verified and configured.
    Optional<String> sendGeneralReminder(String phone, String body) {
        if (generalReminderTextTemplate.isEmpty()) return sendReminder(phone, body);
        String recipient = internationalNumber(phone);
        if (!reminderEnabled) return Optional.of("WhatsApp para recordatorios no está configurado");
        if (recipient.isEmpty()) return Optional.of("El número de WhatsApp no es válido");
        if (!validReminderBody(body)) return Optional.of("El mensaje de WhatsApp debe tener entre 1 y 950 caracteres");
        return post(generalReminderPayload(recipient, body));
    }

    Map<String, Object> generalReminderPayload(String recipient, String body) {
        if (generalReminderTextTemplate.isEmpty()) return reminderPayload(recipient, body);
        return Map.of("messaging_product", "whatsapp", "to", recipient, "type", "template",
                "template", Map.of("name", generalReminderTextTemplate, "language", Map.of("code", reminderLanguage),
                        "components", List.of(Map.of("type", "body", "parameters", List.of(textParameter(reminderText(body)))))));
    }

    boolean appointmentReminderConfigured() {
        return reminderEnabled && "citaflow_recordatorio_reserva_v2".equals(appointmentReminderTemplate);
    }

    Optional<String> sendAppointmentReminder(String phone, Company company, long id,
                                              String customer, String service, Instant start) {
        String recipient = internationalNumber(phone);
        if (!appointmentReminderConfigured()) return Optional.of("La plantilla de recordatorio de cita no está configurada");
        if (recipient.isEmpty()) return Optional.of("El número de WhatsApp no es válido");
        return post(appointmentReminderPayload(recipient, company, id, customer, service, start));
    }

    Map<String, Object> appointmentReminderPayload(String recipient, Company company, long id,
                                                    String customer, String service, Instant start) {
        var local = start.atZone(java.time.ZoneId.of(company.zone()));
        var date = java.time.format.DateTimeFormatter.ofPattern("d 'de' MMMM 'de' uuuu", java.util.Locale.forLanguageTag("es-CO"));
        var time = java.time.format.DateTimeFormatter.ofPattern("HH:mm");
        var parameters = List.of(customer, company.name(), date.format(local), time.format(local),
                service, Long.toString(id)).stream().map(WhatsAppBookings::textParameter).toList();
        return Map.of("messaging_product", "whatsapp", "to", recipient, "type", "template",
                "template", Map.of("name", appointmentReminderTemplate, "language", Map.of("code", reminderLanguage),
                        "components", List.of(Map.of("type", "body", "parameters", parameters))));
    }

    Map<String, Object> reminderPayload(String recipient, String body) {
        var components = new ArrayList<Map<String, Object>>();
        if (!reminderImageUrl.isEmpty()) {
            var image = Map.of("type", "image", "image", Map.of("link", reminderImageUrl));
            components.add(Map.of("type", "header", "parameters", List.of(image)));
        }
        var text = Map.of("type", "text", "text", reminderText(body));
        components.add(Map.of("type", "body", "parameters", List.of(text)));
        return Map.of("messaging_product", "whatsapp", "to", recipient, "type", "template",
                "template", Map.of("name", reminderTemplate, "language", Map.of("code", reminderLanguage),
                        "components", components));
    }

    void afterCommit(Company company, long id, String phone, String bookingCode) {
        String recipient = internationalNumber(phone);
        if (!enabled || recipient.isEmpty()) return;

        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                enqueue(() -> appointment(company, id)
                        .filter(appointment -> recipient.equals(internationalNumber(appointment.phone())))
                        .ifPresent(appointment -> post(bookingPayload(company, id, recipient, appointment, bookingCode))));
            }
        });
    }

    enum StatusNotice {
        CONFIRMED("Confirmada"), CANCELLED("Cancelada"), RESCHEDULED("Reprogramada"), COMPLETED("Completada");
        final String label;
        StatusNotice(String label) { this.label = label; }
    }

    boolean statusNotificationsConfigured() { return statusEnabled; }

    boolean companyBookingNotificationsConfigured() {
        return enabled && companyBookingEnabled && allowedCompanyBookingTemplate(companyBookingTemplate);
    }

    private static boolean allowedCompanyBookingTemplate(String template) {
        return COMPANY_BOOKING_TEMPLATE.equals(template) || PROFESSIONAL_BOOKING_TEMPLATE.equals(template);
    }

    // Company alerts are exclusive of personal-professional WhatsApp notifications.
    boolean professionalNotificationsConfigured() { return enabled && professionalEnabled && !companyBookingEnabled; }

    void sendCompanyBooking(Company company, String phone, ProfessionalBookingNotices.Details notice, boolean privateDetails) {
        if (!companyBookingNotificationsConfigured() || internationalNumber(phone).isEmpty()) return;
        post(companyBookingPayload(company, phone, notice, privateDetails, companyBookingTemplate));
    }

    static Map<String, Object> companyBookingPayload(Company company, String phone, ProfessionalBookingNotices.Details notice,
                                                     boolean privateDetails) {
        return companyBookingPayload(company, phone, notice, privateDetails, COMPANY_BOOKING_TEMPLATE);
    }

    static Map<String, Object> companyBookingPayload(Company company, String phone, ProfessionalBookingNotices.Details notice,
                                                     boolean privateDetails, String template) {
        if (!allowedCompanyBookingTemplate(template)) throw new IllegalArgumentException("Invalid booking notice template");
        var customer = textParameter(privateDetails ? "Consultar agenda" : notice.customer());
        var service = textParameter(privateDetails ? "Consultar agenda" : notice.service());
        var date = textParameter(ProfessionalBookingNotices.date(company, notice));
        var time = textParameter(ProfessionalBookingNotices.time(company, notice));
        var professional = textParameter(notice.professional());
        var business = textParameter(company.name());
        var params = PROFESSIONAL_BOOKING_TEMPLATE.equals(template)
                ? List.of(professional, customer, service, date, time, business)
                : List.of(business, professional, customer, service, date, time);
        return Map.of("messaging_product", "whatsapp", "to", phone, "type", "template",
                "template", Map.of("name", template, "language", Map.of("code", "es_CO"),
                        "components", List.of(Map.of("type", "body", "parameters", params))));
    }

    void sendProfessionalBooking(Company company, ProfessionalBookingNotices.Details notice) {
        if (!professionalNotificationsConfigured() || notice.whatsApp().isEmpty()) return;
        post(professionalBookingPayload(company, notice));
    }

    static Map<String, Object> professionalBookingPayload(Company company, ProfessionalBookingNotices.Details notice) {
        var params = List.of(textParameter(notice.professional()), textParameter(notice.customer()),
                textParameter(notice.service()), textParameter(ProfessionalBookingNotices.date(company, notice)),
                textParameter(ProfessionalBookingNotices.time(company, notice)), textParameter(company.name()));
        return Map.of("messaging_product", "whatsapp", "to", notice.whatsApp(), "type", "template",
                "template", Map.of("name", "citaflow_reserva_profesional_v1", "language", Map.of("code", "es_CO"),
                        "components", List.of(Map.of("type", "body", "parameters", params))));
    }

    // Take a snapshot inside the same transaction; never send on rollback or without booking-specific opt-in.
    void afterStatusCommit(JdbcClient jdbc, Company company, long id, Instant start, Instant end, StatusNotice notice) {
        if (!statusEnabled || notice == null) return;
        statusRecipient(jdbc, id).ifPresent(recipient -> {
            var payload = statusPayload(company, id, recipient.phone(), recipient.customer(), recipient.employee(), start, end, notice);
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void afterCommit() {
                    enqueue(() -> statusRecipient(tenants.database(company.database()).jdbc(), id)
                            .filter(current -> current.customerId() == recipient.customerId() && current.phone().equals(recipient.phone()))
                            .ifPresent(current -> post(payload)));
                }
            });
        });
    }

    private static Optional<StatusRecipient> statusRecipient(JdbcClient jdbc, long id) {
        return jdbc.sql("""
                SELECT a.customer_id, COALESCE(a.guest_name,c.name) AS customer,
                       CASE WHEN a.guest_contact_snapshot THEN a.whatsapp_opt_in_phone ELSE c.phone END AS phone,
                       e.name AS employee, a.whatsapp_opt_in_phone
                FROM appointment a JOIN customer c ON c.id = a.customer_id
                JOIN employee e ON e.id = a.employee_id WHERE a.id = ?
                """).param(id).query((rs, row) -> {
                    String phone = internationalNumber(rs.getString("phone"));
                    String consent = internationalNumber(rs.getString("whatsapp_opt_in_phone"));
                    return new StatusRecipient(rs.getLong("customer_id"), rs.getString("customer"),
                            rs.getString("employee"), !phone.isEmpty() && phone.equals(consent) ? phone : "");
                }).optional().filter(recipient -> !recipient.phone().isEmpty());
    }

    Map<String, Object> statusPayload(Company company, long id, String recipient, String customer, String employee,
                                      Instant start, Instant end, StatusNotice notice) {
        var values = AppointmentEmails.appointmentValues(company, id, customer, employee, start, end);
        String date = DateTimeFormatter.ofPattern("dd/MM/uuuu").format(start.atZone(ZoneId.of(company.zone())));
        var params = List.of(textParameter(customer), textParameter(Long.toString(id)), textParameter(company.name()),
                textParameter(notice.label), textParameter(employee), textParameter(date), textParameter(values.get("horario")));
        return Map.of("messaging_product", "whatsapp", "to", recipient, "type", "template",
                "template", Map.of("name", statusTemplate, "language", Map.of("code", statusLanguage),
                        "components", List.of(Map.of("type", "body", "parameters", params))));
    }

    private record StatusRecipient(long customerId, String customer, String employee, String phone) {}

    void receive(JsonNode event) {
        if (!enabled || signingKey.length == 0) return;
        for (var entry : event.path("entry")) {
            for (var change : entry.path("changes")) {
                if (!"messages".equals(change.path("field").asText())) continue;
                var value = change.path("value");
                if (!senderId.equals(value.path("metadata").path("phone_number_id").asText())) continue;
                for (var message : value.path("messages")) {
                    if (!"button".equals(message.path("type").asText())) continue;
                    String payload = message.path("button").path("payload").asText();
                    String sender = internationalNumber(message.path("from").asText());
                    if (!sender.isEmpty()) {
                        enqueue(() -> replyToButton(payload, sender));
                    }
                }
            }
        }
    }

    Map<String, Object> bookingPayload(Company company, long id, String recipient, Appointment appointment) {
        return bookingPayload(company,id,recipient,appointment,null);
    }

    Map<String, Object> bookingPayload(Company company, long id, String recipient, Appointment appointment, String bookingCode) {
        var values = AppointmentEmails.appointmentValues(company, id, appointment.customer(), appointment.employee(),
                appointment.start(), appointment.end());
        var parameters = new ArrayList<Map<String, String>>();
        BODY_FIELDS.forEach(field -> parameters.add(textParameter(values.get(field))));
        if (!legacyBooking) {
            for (Kind kind : MANAGEMENT_LINKS) {
                parameters.add(textParameter(BookingCalendar.manage(company, id, appointment.email(), bookingCode, kind).url()));
            }
        }
        parameters.add(textParameter(company.name()));
        var components = new ArrayList<Map<String, Object>>();
        components.add(Map.of("type", "body", "parameters", parameters));
        if (legacyBooking) {
            for (int index = 0; index < LEGACY_BUTTONS.size(); index++) {
                String action = company.slug() + ":" + id + ":" + LEGACY_BUTTONS.get(index).name();
                components.add(Map.of("type", "button", "sub_type", "quick_reply", "index", Integer.toString(index),
                        "parameters", List.of(Map.of("type", "payload", "payload", action + ":" + signature(action, recipient)))));
            }
        }
        return Map.of("messaging_product", "whatsapp", "to", recipient, "type", "template",
                "template", Map.of("name", template, "language", Map.of("code", language), "components", components));
    }

    private static Map<String, String> textParameter(String value) {
        return Map.of("type", "text", "text", value.replaceAll("\\s+", " ").strip());
    }

    // Previously delivered templates can still send signed quick replies.
    private void replyToButton(String payload, String sender) {
        var parts = payload.split(":", -1);
        if (parts.length != 4 || !parts[0].matches("[a-z0-9]+(?:-[a-z0-9]+)*")
                || !parts[1].matches("[0-9]{1,18}")) return;
        String action = String.join(":", parts[0], parts[1], parts[2]);
        if (!MessageDigest.isEqual(signature(action, sender).getBytes(StandardCharsets.UTF_8),
                parts[3].getBytes(StandardCharsets.UTF_8))) return;

        var kind = Kind.valueOf(parts[2]);
        Company company = platform.company(parts[0], true);
        long id = Long.parseLong(parts[1]);
        appointment(company, id)
                .filter(appointment -> sender.equals(internationalNumber(appointment.phone())))
                .flatMap(appointment -> switch (kind) {
                    case CONFIRM, RESCHEDULE, CANCEL, CALENDAR ->
                            Optional.of(BookingCalendar.manage(company, id, appointment.email(), kind));
                    case GOOGLE, MICROSOFT ->
                            BookingCalendar.links(company, id, appointment.email(), appointment.start(), appointment.end())
                                    .stream().filter(link -> link.kind() == kind).findFirst();
                })
                .ifPresent(link -> sendLink(sender, link));
    }

    private void sendLink(String recipient, Action link) {
        String guidance=link.url().contains("#manage") && !link.url().contains("&email=") && !link.url().contains("&token=")
                ? "\nIngresa el código de acceso que guardaste al reservar." : "";
        post(Map.of("messaging_product", "whatsapp", "to", recipient, "type", "text",
                "text", Map.of("preview_url", false, "body", link.label() + "\n" + link.url() + guidance)));
    }

    private Optional<Appointment> appointment(Company company, long id) {
        return tenants.database(company.database()).jdbc().sql("""
                SELECT COALESCE(a.guest_name,c.name) AS customer,
                       CASE WHEN a.guest_name IS NULL THEN c.email ELSE a.guest_email END AS email,
                       CASE WHEN a.guest_contact_snapshot OR TRIM(LEADING '+' FROM c.phone)=a.whatsapp_opt_in_phone THEN a.whatsapp_opt_in_phone ELSE NULL END AS phone,
                       e.name AS employee, a.starts, a.ends
                FROM appointment a
                JOIN customer c ON c.id = a.customer_id
                JOIN employee e ON e.id = a.employee_id
                WHERE a.id = ?
                """).param(id).query((rs, row) -> new Appointment(
                        rs.getString("customer"), rs.getString("email"), rs.getString("phone"),
                        rs.getString("employee"), rs.getObject("starts", LocalDateTime.class).toInstant(ZoneOffset.UTC),
                        rs.getObject("ends", LocalDateTime.class).toInstant(ZoneOffset.UTC))).optional();
    }

    private String signature(String action, String phone) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(signingKey, "HmacSHA256"));
            byte[] bytes = mac.doFinal(("citaflow:booking-button:" + action + ":" + phone)
                    .getBytes(StandardCharsets.UTF_8));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        } catch (GeneralSecurityException failure) {
            throw new IllegalStateException("Could not sign WhatsApp button", failure);
        }
    }

    private Optional<String> post(Map<String, Object> payload) {
        try {
            var request = HttpRequest.newBuilder(messagesUri).timeout(Duration.ofSeconds(10))
                    .header("Authorization", "Bearer " + accessToken)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(payload))).build();
            var response = http.send(request, HttpResponse.BodyHandlers.ofByteArray());
            if (response.statusCode() >= 200 && response.statusCode() < 300) return Optional.empty();

            String failure = rejection(response.statusCode(), response.body());
            LOG.warn("WhatsApp request rejected: {}", failure);
            return Optional.of(failure);
        } catch (IOException failure) {
            LOG.warn("Could not send WhatsApp notification: {}", failure.getClass().getSimpleName());
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
        }
        return Optional.of("No se pudo confirmar la respuesta de Meta");
    }

    String rejection(int status, byte[] body) {
        String reason = "Meta rechazó el envío (HTTP " + status;
        try {
            var payload = json.readTree(body);
            if (payload != null) {
                var error = payload.path("error");
                var code = error.path("code");
                var subcode = error.path("error_subcode");
                if (code.isIntegralNumber() && code.canConvertToInt()) reason += ", código " + code.intValue();
                if (subcode.isIntegralNumber() && subcode.canConvertToInt()) reason += ", subcódigo " + subcode.intValue();
            }
        } catch (IOException ignored) {
            // Some upstream HTTP errors do not use the Graph API JSON format.
        }
        return reason + ")";
    }

    static String internationalNumber(String phone) {
        if (phone == null) return "";
        String number = phone.startsWith("+") ? phone.substring(1) : phone;
        return number.matches("[1-9][0-9]{6,14}") ? number : "";
    }

    private void enqueue(Runnable task) {
        try {
            delivery.execute(() -> {
                try {
                    task.run();
                } catch (RuntimeException failure) {
                    LOG.warn("Could not process WhatsApp booking notification: {}", failure.getClass().getSimpleName());
                }
            });
        } catch (RejectedExecutionException failure) {
            LOG.warn("WhatsApp booking notification queue is unavailable");
        }
    }

    @PreDestroy
    void close() {
        delivery.shutdown();
        try {
            if (!delivery.awaitTermination(10, TimeUnit.SECONDS)) delivery.shutdownNow();
        } catch (InterruptedException failure) {
            delivery.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    record Appointment(String customer, String email, String phone, String employee, Instant start, Instant end) {}
}
