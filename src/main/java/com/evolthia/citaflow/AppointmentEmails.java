package com.evolthia.citaflow;

import com.evolthia.citaflow.AppointmentEmailTemplates.Template;
import com.evolthia.citaflow.EmailLayout.Kind;
import com.evolthia.citaflow.PlatformController.Company;
import jakarta.annotation.PreDestroy;
import jakarta.activation.DataHandler;
import jakarta.mail.Message;
import jakarta.mail.internet.MimeBodyPart;
import jakarta.mail.internet.MimeMultipart;
import jakarta.mail.util.ByteArrayDataSource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import jakarta.mail.MessagingException;
import jakarta.mail.Session;
import jakarta.mail.Transport;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.eclipse.angus.mail.smtp.SMTPAddressFailedException;
import org.eclipse.angus.mail.smtp.SMTPSendFailedException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Component
class AppointmentEmails {
    private static final Logger LOG = LoggerFactory.getLogger(AppointmentEmails.class);
    private static final String SENDER = "info@evolthia.com";
    private static final Pattern SES_DENIED_RESOURCE = Pattern.compile(
            "on resource ['\"]?(arn:aws(?:-[a-z]+)*:ses:[a-z0-9-]+:[0-9]{12}:"
                    + "(?:identity|configuration-set)/[a-zA-Z0-9_.+@-]+)");
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern(
            "EEEE d 'de' MMMM 'de' uuuu", Locale.forLanguageTag("es-CO"));
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm");
    private final Session smtp;
    private final GraphMail graph;
    private final TenantRegistry registry;
    private final String username;
    private final String password;
    private final ThreadPoolExecutor delivery = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(128), task -> new Thread(task, "appointment-email"));

    AppointmentEmails(GraphMail graph, TenantRegistry registry, @Value("${SPRING_MAIL_HOST:}") String host,
                      @Value("${SPRING_MAIL_PORT:587}") int port,
                      @Value("${SPRING_MAIL_USERNAME:info@evolthia.com}") String username,
                      @Value("${SPRING_MAIL_PASSWORD:}") String password) {
        this.graph = graph;
        this.registry = registry;
        this.username = username;
        this.password = password;
        if (graph.enabled() || (host.isBlank() && password.isBlank())) {
            smtp = null;
            return;
        }
        if (username.isBlank() || password.isBlank()) {
            throw new IllegalArgumentException("SMTP credentials are required when SPRING_MAIL_HOST is set");
        }
        Properties properties = new Properties();
        properties.setProperty("mail.smtp.host", host.isBlank() ? "smtp.office365.com" : host);
        properties.setProperty("mail.smtp.port", Integer.toString(port));
        properties.setProperty("mail.smtp.auth", "true");
        properties.setProperty("mail.smtp.starttls.enable", "true");
        properties.setProperty("mail.smtp.starttls.required", "true");
        properties.setProperty("mail.smtp.ssl.checkserveridentity", "true");
        properties.setProperty("mail.smtp.connectiontimeout", "5000");
        properties.setProperty("mail.smtp.timeout", "5000");
        properties.setProperty("mail.smtp.writetimeout", "5000");
        smtp = Session.getInstance(properties);
    }

    void afterCommit(JdbcClient jdbc, Company company, long id, long customer, long employee,
                     Instant start, Instant end, Event event) {
        if (smtp == null && !graph.enabled()) return;

        jdbc.sql("""
                SELECT COALESCE(a.guest_name,c.name) AS customer,
                       CASE WHEN a.guest_name IS NULL THEN c.email ELSE a.guest_email END AS email, e.name AS employee
                FROM appointment a JOIN customer c ON c.id=a.customer_id CROSS JOIN employee e
                WHERE a.id = ? AND c.id = ? AND e.id = ?
                """).params(id, customer, employee).query((rs, row) -> new Recipient(
                        rs.getString("customer"), rs.getString("email"), rs.getString("employee")))
                .optional().filter(recipient -> recipient.email() != null && !recipient.email().isBlank())
                .ifPresent(recipient -> {
                    var template = AppointmentEmailTemplates.resolve(jdbc, event);
                    Email email = message(company, id, recipient, start, end, template, event, false);
                    String reviewUrl = event == Event.COMPLETED
                            ? AppointmentReviews.invite(jdbc, company, id, recipient.email()) : null;
                    Email message = reviewUrl == null ? email : new Email(email.recipient(), email.subject(),
                            email.text() + "\n\nCuéntanos cómo estuvo tu cita.", email.images(),
                            reviewUrl, "Calificar mi cita").withCompany(company);
                    TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                        @Override
                        public void afterCommit() {
                            enqueue(message, company.slug(), event.name());
                        }
                    });
                });
    }

    void accountCreated(Company company, String address, String name, PlatformController.Role role,
                        String initialPassword) {
        if (smtp == null && !graph.enabled()) return;
        String access = role == PlatformController.Role.COMPANY_ADMIN ? "administrador de empresa" : "empleado";
        var email = new Email(address, "Tu cuenta de CitaFlow · " + company.name(), """
                Hola, %s:

                Ya tienes acceso a CitaFlow como %s de %s.

                Entra a https://citaflow.evolthia.com/ y selecciona Acceso al equipo.
                Tus datos de acceso:
                Perfil: %s
                Código de empresa: %s
                Correo electrónico: %s
                Contraseña: %s

                Te invitamos a actualizar tu contraseña desde tu cuenta después de iniciar sesión.

                Que tengas un excelente resto del día.

                Equipo de %s
                """.formatted(name, access, company.name(), access, company.slug(), address,
                initialPassword == null ? "Usa tu contraseña actual" : initialPassword, company.name()),
                List.of(), "https://citaflow.evolthia.com/?company=" + company.slug());
        if (TransactionSynchronizationManager.isSynchronizationActive()
                && TransactionSynchronizationManager.isActualTransactionActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    enqueue(email.withCompany(company), company.slug(), "ACCOUNT_CREATED");
                }
            });
        } else {
            enqueue(email.withCompany(company), company.slug(), "ACCOUNT_CREATED");
        }
    }

    private void enqueue(Email email, String company, String event) {
        try {
            delivery.execute(() -> {
                try {
                    deliver(email);
                } catch (MessagingException | RuntimeException failure) {
                    LOG.warn("Email delivery failed: company={}, event={}, error={}",
                            company, event, deliveryError(failure));
                }
            });
        } catch (RejectedExecutionException failure) {
            LOG.warn("Email queue unavailable: company={}, event={}", company, event);
        }
    }

    private static String deliveryError(Exception failure) {
        if (failure instanceof GraphMail.GraphMailException) {
            return failure.getMessage();
        }
        if (failure instanceof SMTPSendFailedException smtpFailure) {
            return smtpError("SMTP send rejected", smtpFailure.getReturnCode(), smtpFailure.getMessage());
        }
        if (failure instanceof MessagingException mail
                && mail.getNextException() instanceof SMTPAddressFailedException smtpFailure) {
            return smtpError("SMTP recipient rejected", smtpFailure.getReturnCode(), smtpFailure.getMessage());
        }
        return failure.getClass().getSimpleName();
    }

    private static String smtpError(String summary, int code, String reply) {
        String status = summary + " (code " + code + ")";
        if (reply == null || reply.isBlank()) {
            return status;
        }
        String safeReply = reply.replaceAll("[\\p{Cntrl}]", " ")
                .replaceAll("[^\\s<>@,;]+@[^\\s<>@,;]+", "[address]")
                .replaceAll("arn:[^\\s'\"]+", "[resource]")
                .trim();
        var resource = SES_DENIED_RESOURCE.matcher(reply);
        if (resource.find()) {
            status += " [SES denied resource: " + resource.group(1) + "]";
        }
        return status + " " + safeReply.substring(0, Math.min(safeReply.length(), 300));
    }

    void sendTest(Company company, String address, Template template, Event event) {
        if (smtp == null && !graph.enabled()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Email delivery is not configured");
        }
        Instant start = Instant.now().plusSeconds(86400);
        Email sample = message(company, 123, new Recipient("Cliente de ejemplo", address, "Profesional de ejemplo"),
                start, start.plusSeconds(1800), template, event, true);
        try {
            if (event == Event.GENERAL_REMINDER || event == Event.REMINDER) {
                sendReminder(address, "[Prueba] " + sample.subject(), sample.text(), sample.images(), company);
            } else {
                deliver(sample.withSubject("[Prueba] " + sample.subject()));
            }
        } catch (MessagingException | RuntimeException failure) {
            LOG.warn("Test email delivery failed: company={}, error={}", company.slug(), deliveryError(failure));
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "The email provider did not accept the test message");
        }
    }

    void sendSetupReminder(Company company, CompanyActivation.Preview preview) {
        if (smtp == null && !graph.enabled()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Email delivery is not configured");
        }
        var qr = new AppointmentEmailTemplates.Image(null, company.slug() + "-reservas.png", "image/png",
                CompanyActivation.qrBytes(preview.link()));
        var email = new Email(preview.recipient(), preview.subject(), preview.text(), List.of(qr), preview.link());
        try {
            deliver(email.withCompany(company));
        } catch (MessagingException | RuntimeException failure) {
            LOG.warn("Setup reminder delivery failed: company={}, error={}", company.slug(), deliveryError(failure));
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "The email provider did not accept the setup reminder");
        }
    }

    void sendActivationFlyer(Company company, CompanyActivation.Preview preview, byte[] png) {
        if (!configured()) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Email delivery is not configured");
        try {
            var message = new MimeMessage(graph.enabled() ? Session.getInstance(new Properties()) : smtp);
            message.setFrom(new InternetAddress(SENDER));
            message.setRecipient(Message.RecipientType.TO, new InternetAddress(preview.recipient(), true));
            message.setSubject(preview.subject().replaceAll("[\r\n]", " "), StandardCharsets.UTF_8.name());
            var body = new MimeBodyPart();
            body.setText(preview.text(), StandardCharsets.UTF_8.name());
            var attachment = new MimeBodyPart();
            attachment.setDataHandler(new DataHandler(new ByteArrayDataSource(png,"image/png")));
            attachment.setFileName(company.slug() + "-flyer-reservas.png");
            attachment.setDisposition(jakarta.mail.Part.ATTACHMENT);
            var mixed = new MimeMultipart("mixed");
            mixed.addBodyPart(body); mixed.addBodyPart(attachment);
            message.setContent(mixed);
            sendMimeMessage(message);
        } catch (MessagingException | RuntimeException failure) {
            LOG.warn("Activation flyer email failed: company={}, error={}", company.slug(), deliveryError(failure));
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "The email provider did not accept the activation flyer");
        }
    }

    boolean configured() {
        return smtp != null || graph.enabled();
    }

    void sendReminder(String recipient, String subject, String body, List<AppointmentEmailTemplates.Image> images,
                      Company company) throws MessagingException {
        if (!configured()) throw new MessagingException("Email delivery is not configured");
        deliver(new Email(recipient, subject, body, images).withCompany(company));
    }

    void sendCampaign(Company company, String recipient, String subject, String body, byte[] image,
                      String unsubscribeUrl) throws MessagingException {
        if (!configured()) throw new MessagingException("Email delivery is not configured");
        var images = image == null ? List.<AppointmentEmailTemplates.Image>of()
                : List.of(new AppointmentEmailTemplates.Image(null, "campana.jpg", "image/jpeg", image));
        deliver(new Email(recipient, subject, body,
                images, unsubscribeUrl, EmailLayout.MARKETING_UNSUBSCRIBE).withCompany(company));
    }

    void sendPlatformNotice(String recipient, String subject, String body) throws MessagingException {
        var message = new MimeMessage(graph.enabled() ? Session.getInstance(new Properties()) : smtp);
        message.setFrom(new InternetAddress(SENDER));
        message.setRecipient(Message.RecipientType.TO, new InternetAddress(recipient, true));
        message.setSubject(subject, StandardCharsets.UTF_8.name());
        message.setText(body, StandardCharsets.UTF_8.name());
        sendMimeMessage(message);
    }

    void sendSalesInquiry(String replyTo, String body) throws MessagingException {
        if (!configured()) throw new MessagingException("Email delivery is not configured");
        var message = new MimeMessage(graph.enabled() ? Session.getInstance(new Properties()) : smtp);
        var address = new InternetAddress(SENDER);
        message.setFrom(address);
        message.setRecipient(Message.RecipientType.TO, address);
        message.setReplyTo(new InternetAddress[]{new InternetAddress(replyTo, true)});
        message.setSubject("Consulta comercial CitaFlow", StandardCharsets.UTF_8.name());
        message.setText(body, StandardCharsets.UTF_8.name());
        sendMimeMessage(message);
    }

    private static void addMailIcon(MimeMultipart related, String name) throws MessagingException {
        var image = new MimeBodyPart();
        try (var stream = new ClassPathResource("mail/" + name + ".png").getInputStream()) {
            image.setDataHandler(new DataHandler(new ByteArrayDataSource(stream, "image/png")));
        } catch (java.io.IOException failure) {
            throw new MessagingException("Could not load email icon " + name, failure);
        }
        image.setContentID("<" + name + ">");
        image.setDisposition(jakarta.mail.Part.INLINE);
        related.addBodyPart(image);
    }

    private void deliver(Email email) throws MessagingException {
        var message = new MimeMessage(graph.enabled() ? Session.getInstance(new Properties()) : smtp);
        message.setFrom(new InternetAddress(SENDER));
        message.setRecipient(Message.RecipientType.TO, new InternetAddress(email.recipient(), true));
        message.setSubject(email.subject().replaceAll("[\r\n]", " "), StandardCharsets.UTF_8.name());
        boolean marketing = EmailLayout.MARKETING_UNSUBSCRIBE.equals(email.actionLabel());
        if (marketing) {
            message.setHeader("List-Unsubscribe", "<" + email.setupUrl() + ">");
        }
        var related = new MimeMultipart("related");
        CompanyProfile.Details companyProfile = null;
        if (email.company() != null) {
            try {
                companyProfile = CompanyProfile.details(registry.database(email.company().database()).jdbc());
            } catch (RuntimeException failure) {
                LOG.warn("Company email profile unavailable: company={}, error={}",
                        email.company().slug(), failure.getClass().getSimpleName());
            }
        }
        var companyLogo = companyProfile == null ? null : companyProfile.logo();
        String companyName = email.company() == null ? null : email.company().name();
        var html = new MimeBodyPart();
        html.setContent(EmailLayout.render(email.subject(), email.text(), email.images().size(),
                        email.setupUrl(), email.actionLabel(), email.actions(), companyName, companyProfile),
                "text/html; charset=UTF-8");
        related.addBodyPart(html);
        addMailIcon(related, "citaflow-logo");
        if (companyLogo != null) {
            var logo = new MimeBodyPart();
            logo.setDataHandler(new DataHandler(new ByteArrayDataSource(companyLogo.data(), companyLogo.type())));
            logo.setContentID("<company-logo>");
            logo.setDisposition(jakarta.mail.Part.INLINE);
            related.addBodyPart(logo);
        }
        for (var kind : List.of(Kind.GOOGLE, Kind.MICROSOFT)) {
            if (email.actions().stream().anyMatch(action -> action.kind() == kind)) {
                addMailIcon(related, kind.icon);
            }
        }
        for (int index = 0; index < email.images().size(); index++) {
            var attachment = email.images().get(index);
            var image = new MimeBodyPart();
            image.setDataHandler(new DataHandler(new ByteArrayDataSource(attachment.data(), attachment.type())));
            image.setContentID("<template-image-" + index + ">");
            image.setFileName(attachment.name());
            image.setDisposition(jakarta.mail.Part.INLINE);
            related.addBodyPart(image);
        }
        var plain = new MimeBodyPart();
        plain.setText((email.setupUrl() == null || marketing ? email.text() : email.text() + "\n" + email.actionLabel() + ": " + email.setupUrl())
                + email.actions().stream().map(action -> "\n" + action.label() + ": " + action.url()).reduce("", String::concat)
                + (email.calendar() == null ? "" : "\nPara iPhone y otros calendarios, abre el archivo cita.ics adjunto.")
                + EmailLayout.plainContact(companyName, companyProfile)
                + "\n\nPowered by Evolthia · https://evolthia.com/"
                + (marketing ? "\n" + EmailLayout.MARKETING_UNSUBSCRIBE + ": " + email.setupUrl() : ""), StandardCharsets.UTF_8.name());
        var illustrated = new MimeBodyPart();
        illustrated.setContent(related);
        var alternatives = new MimeMultipart("alternative");
        alternatives.addBodyPart(plain);
        alternatives.addBodyPart(illustrated);
        if (email.calendar() == null) {
            message.setContent(alternatives);
        } else {
            var body = new MimeBodyPart();
            body.setContent(alternatives);
            var calendar = new MimeBodyPart();
            calendar.setDataHandler(new DataHandler(new ByteArrayDataSource(
                    email.calendar().getBytes(StandardCharsets.UTF_8), "text/calendar; charset=UTF-8; method=PUBLISH")));
            calendar.setFileName("cita.ics");
            calendar.setDisposition(jakarta.mail.Part.ATTACHMENT);
            var mixed = new MimeMultipart("mixed");
            mixed.addBodyPart(body);
            mixed.addBodyPart(calendar);
            message.setContent(mixed);
        }
        sendMimeMessage(message);
    }

    private void sendMimeMessage(MimeMessage message) throws MessagingException {
        if (graph.enabled()) {
            graph.send(SENDER, message);
        } else {
            Transport.send(message, username, password);
        }
    }

    static Map<String, String> appointmentValues(Company company, long id, String customer, String employee,
                                                 Instant start, Instant end) {
        var zone = ZoneId.of(company.zone());
        var localStart = start.atZone(zone);
        var localEnd = end.atZone(zone);
        String schedule = TIME.format(localStart) + " a " + TIME.format(localEnd);
        if (!localStart.toLocalDate().equals(localEnd.toLocalDate())) {
            schedule += " del " + DAY.format(localEnd);
        }
        return Map.of("empresa", company.name(), "cliente", customer,
                "profesional", employee, "cita", Long.toString(id), "dia", DAY.format(localStart),
                "horario", schedule, "zonaHoraria", company.zone());
    }

    private static Email message(Company company, long id, Recipient recipient,
                                 Instant start, Instant end, Template template, Event event, boolean sample) {
        var values = appointmentValues(company, id, recipient.name(), recipient.employee(), start, end);
        String subject = AppointmentEmailTemplates.render(template.subject(), values).replaceAll("[\r\n]", " ");
        var email = new Email(recipient.email(), subject, AppointmentEmailTemplates.render(template.body(), values), template.images())
                .withCompany(company);
        if (event == Event.BOOKED || event == Event.UPDATED || event == Event.CONFIRMED || event == Event.REMINDER) {
            var actions = new java.util.ArrayList<EmailLayout.Action>();
            if (event == Event.BOOKED) {
                if (sample) {
                    String portal = "https://citaflow.evolthia.com/?company=" + company.slug() + "#manage";
                    actions.add(new EmailLayout.Action(Kind.CONFIRM, portal + "&action=CONFIRM"));
                    actions.add(new EmailLayout.Action(Kind.RESCHEDULE, portal + "&action=RESCHEDULE"));
                    actions.add(new EmailLayout.Action(Kind.CANCEL, portal + "&action=CANCEL"));
                } else {
                    actions.add(BookingCalendar.manage(company, id, recipient.email(), Kind.CONFIRM));
                    actions.add(BookingCalendar.manage(company, id, recipient.email(), Kind.RESCHEDULE));
                    actions.add(BookingCalendar.manage(company, id, recipient.email(), Kind.CANCEL));
                }
            }
            actions.addAll(BookingCalendar.links(company, id, sample ? null : recipient.email(), start, end));
            return new Email(email.recipient(), email.subject(), email.text(), email.images(), null, null,
                    company, actions, BookingCalendar.ics(company, id, start, end));
        }
        return email;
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

    enum Event {
        BOOKED("Reserva agendada", "Registramos tu reserva. Está pendiente de confirmación.", true),
        UPDATED("Reserva actualizada", "Estos son los datos actualizados de tu reserva.", true),
        CONFIRMED("Reserva confirmada", "Tu reserva quedó confirmada. Te esperamos.", true),
        GENERAL_REMINDER("Te esperamos en {{empresa}}", "", false),
        REMINDER("Recordatorio de tu cita", "Te recordamos tu próxima cita. Te esperamos.", true),
        CANCELLED("Reserva cancelada", "Tu reserva fue cancelada.", false),
        COMPLETED("Gracias por elegirnos", "Gracias por habernos preferido. Fue un gusto atenderte.", false);

        private final String subject;
        private final String introduction;
        private final boolean beforeVisit;

        Event(String subject, String introduction, boolean beforeVisit) {
            this.subject = subject;
            this.introduction = introduction;
            this.beforeVisit = beforeVisit;
        }

        Template defaultTemplate() {
            if (this == GENERAL_REMINDER) {
                return new Template(subject, """
                        Hola, {{cliente}}:

                        Desde {{empresa}} queremos recordarte que estamos a tu disposición. Reserva tu próxima cita en CitaFlow cuando más te convenga.

                        ¡Te esperamos!

                        Equipo de {{empresa}}
                        """);
            }
            String body = """
                    Hola, {{cliente}}:

                    %s

                    Empresa: {{empresa}}
                    Profesional: {{profesional}}
                    Cita: #{{cita}}
                    Día: {{dia}}
                    Horario: {{horario}} ({{zonaHoraria}})

                    %sQue tengas un excelente resto del día.

                    Equipo de {{empresa}}
                    """.formatted(introduction, beforeVisit ? "Recuerda llegar 10 minutos antes de tu cita.\n\n" : "");
            return new Template(subject + " · {{empresa}}", body);
        }
    }

    private record Email(String recipient, String subject, String text, List<AppointmentEmailTemplates.Image> images,
                         String setupUrl, String actionLabel, Company company, List<EmailLayout.Action> actions, String calendar) {
        Email(String recipient, String subject, String text, List<AppointmentEmailTemplates.Image> images, String setupUrl, String actionLabel) {
            this(recipient, subject, text, images, setupUrl, actionLabel, null, List.of(), null);
        }
        Email withCompany(Company value) {
            return new Email(recipient, subject, text, images, setupUrl, actionLabel, value, actions, calendar);
        }
        Email withSubject(String value) {
            return new Email(recipient, value, text, images, setupUrl, actionLabel, company, actions, calendar);
        }
        Email(String recipient, String subject, String text, List<AppointmentEmailTemplates.Image> images, String setupUrl) {
            this(recipient, subject, text, images, setupUrl, "Abrir CitaFlow");
        }
        Email(String recipient, String subject, String text, List<AppointmentEmailTemplates.Image> images) {
            this(recipient, subject, text, images, null);
        }
    }
    private record Recipient(String name, String email, String employee) {}
}
