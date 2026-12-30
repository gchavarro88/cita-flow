package com.evolthia.citaflow;

import com.evolthia.citaflow.PlatformController.Company;
import jakarta.annotation.PreDestroy;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Component
class ProfessionalBookingNotices {
    private static final Logger LOG = LoggerFactory.getLogger(ProfessionalBookingNotices.class);
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("dd/MM/uuuu");
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm");
    private final TenantRegistry registry;
    private final JdbcClient master;
    private final AppointmentEmails emails;
    private final WhatsAppBookings whatsApp;
    private final boolean demo;
    private final ThreadPoolExecutor delivery = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(128), task -> new Thread(task, "professional-booking-notice"));

    ProfessionalBookingNotices(TenantRegistry registry, JdbcClient master, AppointmentEmails emails,
                               WhatsAppBookings whatsApp, @Value("${citaflow.demo.enabled:false}") boolean demo) {
        this.registry = registry;
        this.master = master;
        this.emails = emails;
        this.whatsApp = whatsApp;
        this.demo = demo;
    }

    // Register only from creation, after the selected professional and reservation have been persisted.
    // A failed/retried transaction never dispatches either notification.
    void afterCommit(Company company, long appointmentId, long employeeId) {
        if (demo || (!emails.configured() && !whatsApp.professionalNotificationsConfigured() && !whatsApp.companyBookingNotificationsConfigured())) return;
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void afterCommit() {
                try {
                    delivery.execute(() -> dispatch(company, appointmentId, employeeId));
                } catch (RejectedExecutionException failure) {
                    LOG.warn("Professional booking notification queue unavailable");
                }
            }
        });
    }

    void dispatch(Company company, long appointmentId, long employeeId) {
        if (demo) return;
        try {
            var jdbc = registry.database(company.database()).jdbc();
            var details = details(jdbc, appointmentId, employeeId);
            if (details.isEmpty()) return;
            var notice = details.get();
            var account = activeAccount(company.id(), notice.account());
            // Independently resolve the company's own initial administrator. Never route to platform accounts.
            var sent = new java.util.HashSet<String>();
            if (notice.customerEmail() != null) sent.add(notice.customerEmail().strip().toLowerCase(java.util.Locale.ROOT));
            if (emails.configured()) {
                account.ifPresent(professional -> sendEmail(company, professional.email(),
                        "Nueva cita asignada · " + company.name(), bookingText(company, notice), sent));
                if (!synthetic(notice.customerEmail())) {
                    initialAdminEmail(company.id()).ifPresent(address -> sendEmail(company, address,
                            "Nueva reserva · " + company.name(), adminBookingText(company, notice), sent));
                }
            }
            if (whatsApp.companyBookingNotificationsConfigured() && !synthetic(notice.customerEmail())) {
                // Re-read the booking and exact authorized business number, never fall back to any other contact.
                details(jdbc, appointmentId, employeeId)
                        .filter(current -> current.account() == notice.account())
                        .filter(current -> activeAccount(company.id(), current.account()).isPresent())
                        .ifPresent(current -> {
                            var contact = CompanyBookingSettingsController.contact(jdbc);
                            if (!contact.optedIn() || !activeAdministrator(company.id(), contact.account())) return;
                            if (contact.phone().equals(current.customerWhatsApp()) || contact.phone().equals(customerPhone(jdbc, appointmentId))) return;
                            // Default to redaction for unknown/medical/veterinary/legal/massage/tattoo or other potentially sensitive profiles.
                            boolean privateDetails = !java.util.Set.of("barber", "hair", "nails").contains(contact.theme() == null ? "" : contact.theme());
                            whatsApp.sendCompanyBooking(company, contact.phone(), current, privateDetails);
                        });
            }
            if (!whatsApp.companyBookingNotificationsConfigured() && whatsApp.professionalNotificationsConfigured()) {
                // Recheck the exact professional and consented number before sending; no fallback to company/admin phones.
                details(jdbc, appointmentId, employeeId)
                        .filter(current -> current.account() == notice.account())
                        .filter(current -> !current.whatsApp().isBlank())
                        .filter(current -> !current.whatsApp().equals(current.customerWhatsApp()))
                        .filter(current -> activeAccount(company.id(), current.account()).isPresent())
                        .ifPresent(current -> whatsApp.sendProfessionalBooking(company, current));
            }
        } catch (RuntimeException failure) {
            LOG.warn("Professional booking notification preparation failed: company={}, error={}",
                    company.slug(), failure.getClass().getSimpleName());
        }
    }

    private void sendEmail(Company company, String address, String subject, String body, java.util.Set<String> sent) {
        if (address == null || address.isBlank()) return;
        if (!sent.add(address.strip().toLowerCase(java.util.Locale.ROOT))) return;
        try {
            emails.sendReminder(address.strip(), subject, body, List.of(), company);
        } catch (Exception failure) {
            LOG.warn("Booking email failed: company={}, error={}", company.slug(), failure.getClass().getSimpleName());
        }
    }

    private Optional<String> initialAdminEmail(long companyId) {
        return master.sql("""
                SELECT l.email FROM company c JOIN account a ON a.subject=c.initial_admin_subject
                JOIN membership m ON m.company_id=c.id AND m.account_id=a.id AND m.role='COMPANY_ADMIN'
                JOIN local_credential l ON l.account_id=a.id
                WHERE c.id=? AND c.status='ACTIVE' AND a.enabled=TRUE AND l.email IS NOT NULL AND l.email<>''
                """).param(companyId).query(String.class).optional();
    }

    private boolean activeAdministrator(long companyId, Long accountId) {
        return accountId != null && master.sql("""
                SELECT EXISTS(SELECT 1 FROM membership m JOIN company c ON c.id=m.company_id
                    JOIN account a ON a.id=m.account_id
                    WHERE m.company_id=? AND m.account_id=? AND m.role='COMPANY_ADMIN'
                    AND c.status='ACTIVE' AND a.enabled=TRUE)
                """).params(companyId, accountId).query(Boolean.class).single();
    }

    private static String customerPhone(JdbcClient jdbc, long appointmentId) {
        return jdbc.sql("""
                SELECT c.phone FROM appointment a JOIN customer c ON c.id=a.customer_id WHERE a.id=?
                """).param(appointmentId).query((rs, row) ->
                WhatsAppBookings.internationalNumber(rs.getString("phone"))).optional().orElse("");
    }

    private static boolean synthetic(String email) {
        return email != null && email.strip().toLowerCase(java.util.Locale.ROOT).endsWith(".test");
    }

    static String adminBookingText(Company company, Details notice) {
        return """
                ¡Se ha registrado una nueva reserva!

                Profesional: %s
                Cliente: %s
                Servicio: %s
                Fecha: %s
                Horario: %s (%s)
                Empresa: %s

                Consulta los detalles en tu agenda de CitaFlow.
                """.formatted(notice.professional(), notice.customer(), notice.service(), date(company, notice),
                time(company, notice), company.zone(), company.name());
    }

    private Optional<Account> activeAccount(long companyId, long accountId) {
        // Accounts and addresses live in master, never guess from a customer or company profile.
        // This lookup resolves only the actual assigned professional.
        return master.sql("""
                SELECT l.email FROM account a LEFT JOIN local_credential l ON l.account_id=a.id
                WHERE a.id=? AND a.enabled=TRUE
                AND EXISTS(SELECT 1 FROM membership m JOIN company c ON c.id=m.company_id
                           WHERE m.account_id=a.id AND m.company_id=? AND c.status='ACTIVE'
                           AND m.role IN ('EMPLOYEE','COMPANY_ADMIN'))
                """).params(accountId, companyId).query((rs, row) -> new Account(rs.getString("email"))).optional();
    }

    private record Account(String email) {}

    static Optional<Details> details(JdbcClient jdbc, long appointmentId, long employeeId) {
        return jdbc.sql("""
                SELECT e.account_id, e.name AS professional, COALESCE(a.guest_name,c.name) AS customer,
                       CASE WHEN a.guest_name IS NULL THEN c.email ELSE a.guest_email END AS customer_email,
                       a.whatsapp_opt_in_phone, s.name AS service, a.starts, a.ends,
                       e.booking_whatsapp, e.booking_whatsapp_opted_at
                FROM appointment a JOIN employee e ON e.id=a.employee_id
                JOIN customer c ON c.id=a.customer_id JOIN service s ON s.id=a.service_id
                WHERE a.id=? AND a.employee_id=? AND e.active=TRUE AND a.status IN ('PENDING','CONFIRMED')
                """).params(appointmentId, employeeId).query((rs, row) -> new Details(
                        rs.getLong("account_id"), rs.getString("professional"), rs.getString("customer"),
                        rs.getString("customer_email"), rs.getString("service"),
                        rs.getObject("starts", LocalDateTime.class).toInstant(ZoneOffset.UTC),
                        rs.getObject("ends", LocalDateTime.class).toInstant(ZoneOffset.UTC),
                        rs.getObject("booking_whatsapp_opted_at") == null ? "" :
                                WhatsAppBookings.internationalNumber(rs.getString("booking_whatsapp")),
                        WhatsAppBookings.internationalNumber(rs.getString("whatsapp_opt_in_phone")))).optional();
    }

    static String bookingText(Company company, Details notice) {
        return """
                Hola, %s:

                ¡Tienes una nueva cita asignada!

                Cliente: %s
                Servicio: %s
                Fecha: %s
                Horario: %s (%s)
                Empresa: %s

                Consulta los detalles en tu agenda de CitaFlow.
                """.formatted(notice.professional(), notice.customer(), notice.service(), date(company, notice),
                time(company, notice), company.zone(), company.name());
    }

    static String date(Company company, Details notice) {
        return DATE.format(notice.start().atZone(ZoneId.of(company.zone())));
    }

    static String time(Company company, Details notice) {
        var zone = ZoneId.of(company.zone());
        var start = notice.start().atZone(zone);
        var end = notice.end().atZone(zone);
        return TIME.format(start) + " a " + TIME.format(end)
                + (start.toLocalDate().equals(end.toLocalDate()) ? "" : " del " + DATE.format(end));
    }

    @PreDestroy
    void close() {
        delivery.shutdown();
        try {
            if (!delivery.awaitTermination(10, TimeUnit.SECONDS)) delivery.shutdownNow();
        } catch (InterruptedException interrupted) {
            delivery.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    record Details(long account, String professional, String customer, String customerEmail, String service,
                   Instant start, Instant end, String whatsApp, String customerWhatsApp) {}
}
