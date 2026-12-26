package com.evolthia.citaflow;

import jakarta.mail.MessagingException;
import jakarta.mail.internet.InternetAddress;
import java.text.NumberFormat;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import org.eclipse.angus.mail.smtp.SMTPAddressFailedException;
import org.eclipse.angus.mail.smtp.SMTPSendFailedException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

@Component
@Profile("(prod | production) & !local & !staging & !alpha & !test")
@ConditionalOnProperty(name = "citaflow.renewals.enabled", havingValue = "true")
class RenewalNotices {
    private static final Logger LOG = LoggerFactory.getLogger(RenewalNotices.class);
    private static final Locale CO = Locale.forLanguageTag("es-CO");
    private final JdbcClient db;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final Sender sender;

    enum Outcome { SENT, REJECTED, UNKNOWN, UNCONFIGURED }
    interface Sender { Outcome send(String recipient, String subject, String body); }
    record Candidate(String name, Memberships.View view) {}
    record Claim(long company, LocalDateTime expiry, int threshold, int attempt) {}

    @Autowired
    RenewalNotices(JdbcClient db, TransactionTemplate tx, AppointmentEmails mail) {
        this(db, tx, Clock.systemUTC(), (recipient, subject, body) -> {
            if (!mail.configured()) return Outcome.UNCONFIGURED;
            try {
                mail.sendPlatformNotice(recipient, subject, body);
                return Outcome.SENT;
            } catch (GraphMail.GraphMailException | SMTPSendFailedException | SMTPAddressFailedException rejected) {
                return Outcome.REJECTED;
            } catch (MessagingException failure) {
                // A timeout after submitting the message is not proof of rejection.
                return failure.getNextException() instanceof SMTPAddressFailedException
                        ? Outcome.REJECTED : Outcome.UNKNOWN;
            }
        });
    }

    RenewalNotices(JdbcClient db, TransactionTemplate tx, Clock clock, Sender sender) {
        this.db = db;
        this.tx = tx;
        this.clock = clock;
        this.sender = sender;
    }

    @Scheduled(fixedDelayString = "${citaflow.renewals.interval-ms:900000}", initialDelay = 60000)
    void dispatch() {
        var now = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
        var ids = db.sql("""
                SELECT s.company_id FROM subscription s JOIN company c ON c.id = s.company_id
                WHERE c.status = 'ACTIVE' AND s.expires_at_utc > ? AND s.expires_at_utc <= ?
                ORDER BY s.company_id
                """).params(now.minusDays(1), now.plusDays(7)).query(Long.class).list();
        for (long id : ids) {
            try {
                // Persist the claim before crossing the provider boundary. Never replay uncertain sends.
                var claim = tx.execute(status -> claim(id));
                if (claim != null) tx.executeWithoutResult(status -> deliver(claim));
            } catch (RuntimeException failure) {
                LOG.warn("Renewal notice requires review: company={}, channel=EMAIL, error={}",
                        id, failure.getClass().getSimpleName());
            }
        }
    }

    private Candidate current(long id) {
        return db.sql(Memberships.QUERY + " WHERE c.id = ? AND c.status = 'ACTIVE' FOR UPDATE")
                .param(id).query((rs, i) -> new Candidate(rs.getString("name"),
                        Memberships.period(rs).view(rs.getString("zone_id"), clock.instant())))
                .optional().orElse(null);
    }

    private Claim claim(long id) {
        var candidate = current(id);
        if (candidate == null || candidate.view().renewalThreshold() == null) return null;
        var sub = candidate.view();
        var expiry = LocalDateTime.ofInstant(sub.expiresAt(), ZoneOffset.UTC);
        var now = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
        if (!expiry.isAfter(now.minusDays(1))) return null;
        int threshold = sub.renewalThreshold();
        db.sql("""
                INSERT INTO membership_notice (company_id, expires_at_utc, threshold_days, channel, status, reason)
                VALUES (?, ?, ?, 'WHATSAPP', 'UNAVAILABLE', 'NO_ADMIN_OPT_IN_OR_TEMPLATE'),
                       (?, ?, ?, 'EMAIL', 'READY', NULL)
                ON DUPLICATE KEY UPDATE attempts = attempts
                """).params(id, expiry, threshold, id, expiry, threshold).update();
        int changed = db.sql("""
                UPDATE membership_notice SET status='SENDING', attempts=attempts+1, retry_at_utc=NULL, reason=NULL
                WHERE company_id=? AND expires_at_utc=? AND threshold_days=? AND channel='EMAIL'
                  AND attempts < 3 AND (status='READY' OR (status='RETRY' AND retry_at_utc <= ?))
                """).params(id, expiry, threshold, now).update();
        if (changed == 0) return null;
        int attempt = db.sql("""
                SELECT attempts FROM membership_notice
                WHERE company_id=? AND expires_at_utc=? AND threshold_days=? AND channel='EMAIL'
                """).params(id, expiry, threshold).query(Integer.class).single();
        return new Claim(id, expiry, threshold, attempt);
    }

    private void deliver(Claim claim) {
        // The subscription stays locked through delivery, serializing it with grants and deactivation.
        var current = current(claim.company());
        if (current == null || !claim.expiry().toInstant(ZoneOffset.UTC).equals(current.view().expiresAt())
                || !Integer.valueOf(claim.threshold()).equals(current.view().renewalThreshold())
                || !clock.instant().isBefore(claim.expiry().toInstant(ZoneOffset.UTC).plus(Duration.ofDays(1)))) {
            finish(claim, "SKIPPED", "PERIOD_CHANGED");
            return;
        }
        var recipient = db.sql("""
                SELECT l.email FROM company c JOIN membership m ON m.company_id = c.id
                JOIN account a ON a.id=m.account_id JOIN local_credential l ON l.account_id=a.id
                WHERE c.id=? AND m.role='COMPANY_ADMIN' AND a.enabled AND NOT l.super_admin
                ORDER BY (a.subject = c.initial_admin_subject) DESC, a.id LIMIT 1 FOR SHARE
                """).param(claim.company()).query(String.class).optional().orElse("");
        if (!validEmail(recipient)) {
            finish(claim, "UNAVAILABLE", "NO_VALID_ADMIN");
            return;
        }
        var sub = current.view();
        var subject = sub.daysLeft() == 0 ? "Tu membresía de CitaFlow venció" : "Renueva tu membresía de CitaFlow";
        Outcome outcome;
        try {
            outcome = sender.send(recipient, subject, message(current));
        } catch (RuntimeException failure) {
            outcome = Outcome.UNKNOWN;
        }
        switch (outcome) {
            case SENT -> finish(claim, "SENT", null);
            case UNKNOWN -> finish(claim, "REVIEW", "DELIVERY_UNKNOWN");
            case UNCONFIGURED -> finish(claim, "UNAVAILABLE", "MAIL_NOT_CONFIGURED");
            case REJECTED -> finish(claim, claim.attempt() < 3 ? "RETRY" : "FAILED", "PROVIDER_REJECTED");
        }
    }

    static boolean validEmail(String address) {
        if (address.isBlank() || !address.matches(ContactValidation.EMAIL)) return false;
        try {
            var parsed = new InternetAddress(address, true);
            parsed.validate();
            return !parsed.isGroup() && address.equals(parsed.getAddress());
        } catch (MessagingException invalid) {
            return false;
        }
    }

    static String message(Candidate candidate) {
        var sub = candidate.view();
        var plan = Memberships.PLANS.stream().filter(p -> p.code().equals(sub.planCode())).findFirst().orElseThrow();
        var date = DateTimeFormatter.ofPattern("d 'de' MMMM 'de' uuuu, HH:mm", CO)
                .withZone(ZoneId.of(sub.timeZone())).format(sub.expiresAt());
        String when = sub.daysLeft() == 0 ? "venció" : sub.dueToday() ? "vence hoy" :
                sub.daysLeft() == 1 ? "vence en un día" : "vence en " + sub.daysLeft() + " días";
        return """
                Hola, equipo de %s.

                Su %s de CitaFlow %s (%s, %s).
                Plan %s · $%s COP al mes.

                Para gestionar la renovación, contacten a un asesor de CitaFlow por WhatsApp:
                https://wa.me/573001490502
                No se realizan cobros automáticos.
                """.formatted(candidate.name(), "TRIAL".equals(sub.status()) ? "prueba gratuita" : "membresía",
                when, date, sub.timeZone(), plan.name(), NumberFormat.getIntegerInstance(CO).format(plan.monthlyCop()));
    }

    private void finish(Claim claim, String status, String reason) {
        var retry = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC).plusMinutes(15L * claim.attempt());
        db.sql("""
                UPDATE membership_notice SET status=?, reason=?, retry_at_utc=IF(?='RETRY', ?, NULL)
                WHERE company_id=? AND expires_at_utc=? AND threshold_days=? AND channel='EMAIL'
                  AND status='SENDING' AND attempts=?
                """).params(status, reason, status, retry, claim.company(), claim.expiry(), claim.threshold(), claim.attempt()).update();
        if (reason != null) LOG.info("Renewal company={} channel=EMAIL status={} reason={}", claim.company(), status, reason);
    }
}
