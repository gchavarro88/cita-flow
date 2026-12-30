package com.evolthia.citaflow;

import jakarta.annotation.PreDestroy;
import jakarta.mail.MessagingException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.*;
import java.util.Base64;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** Short-lived recovery code, bound to a separate 256-bit link sent only to the registered mailbox.
 * The code is never a login password and a request alone never changes existing credentials.
 */
@Service
@ConditionalOnProperty(name = "citaflow.auth.mode", havingValue = "local", matchIfMissing = true)
class PasswordRecovery {
    static final Duration LIFETIME = Duration.ofMinutes(15);
    static final Duration COOLDOWN = Duration.ofMinutes(2);
    static final int MAX_ATTEMPTS = 5;
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Logger LOG = LoggerFactory.getLogger(PasswordRecovery.class);
    private final JdbcClient db;
    private final TransactionTemplate transactions;
    private final PasswordEncoder passwords;
    private final BrowserSessions sessions;
    private final AppointmentEmails emails;
    private final Clock clock;
    private final ThreadPoolExecutor delivery = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(32), task -> new Thread(task, "password-recovery-email"));

    @Autowired
    PasswordRecovery(JdbcClient db, TransactionTemplate transactions, PasswordEncoder passwords,
                     BrowserSessions sessions, AppointmentEmails emails) {
        this(db, transactions, passwords, sessions, emails, Clock.systemUTC());
    }

    PasswordRecovery(JdbcClient db, TransactionTemplate transactions, PasswordEncoder passwords,
                     BrowserSessions sessions, AppointmentEmails emails, Clock clock) {
        this.db = db;
        this.transactions = new TransactionTemplate(transactions.getTransactionManager());
        this.transactions.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.passwords = passwords;
        this.sessions = sessions;
        this.emails = emails;
        this.clock = clock;
    }

    boolean configured() { return emails.configured(); }

    // Always acknowledge without waiting for lookup, hashing or email, including unknown accounts.
    void request(String email, String company, LocalLoginController.Role role) {
        try {
            delivery.execute(() -> {
                try {
                    prepare(email, company, role).ifPresent(this::send);
                } catch (RuntimeException failure) {
                    LOG.warn("Password recovery request could not be prepared: {}", failure.getClass().getSimpleName());
                }
            });
        } catch (RejectedExecutionException ignored) {
            // Do not reveal whether an account exists or send unlimited recovery messages.
        }
    }

    Optional<Delivery> prepare(String email, String company, LocalLoginController.Role role) {
        if (!eligibleRole(role)) return Optional.empty();
        return transactions.execute(status -> {
            var first = eligible(email, company, role);
            if (first.isEmpty()) return Optional.empty();
            long id = first.get().id();
            lockAccount(id);
            var account = eligible(email, company, role).filter(a -> a.id() == id);
            if (account.isEmpty()) return Optional.empty();
            LocalDateTime now = now();
            var last = db.sql("SELECT requested_at FROM password_recovery WHERE account_id = ?")
                    .param(id).query(LocalDateTime.class).optional();
            if (last.isPresent() && last.get().plus(COOLDOWN).isAfter(now)) return Optional.empty();
            String token = newToken();
            String code = newCode();
            db.sql("""
                    INSERT INTO password_recovery(account_id, token_hash, code_hash, credential_fingerprint,
                        company_slug, role, requested_at, expires_at, attempts, used_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, 0, NULL)
                    ON DUPLICATE KEY UPDATE token_hash=VALUES(token_hash), code_hash=VALUES(code_hash),
                        credential_fingerprint=VALUES(credential_fingerprint), company_slug=VALUES(company_slug),
                        role=VALUES(role), requested_at=VALUES(requested_at), expires_at=VALUES(expires_at),
                        attempts=0, used_at=NULL
                    """).params(id, hash(token), passwords.encode(code), hash(account.get().hash()),
                    company, role.name(), now, now.plus(LIFETIME)).update();
            return Optional.of(new Delivery(account.get().email(), company, token, code));
        });
    }

    private void send(Delivery message) {
        try {
            emails.sendPlatformNotice(message.email(), "CitaFlow | Recuperación de contraseña", body(message));
        } catch (MessagingException | RuntimeException failure) {
            // Never log the destination, recovery code, link or mail content.
            LOG.warn("Password recovery email could not be delivered: {}", failure.getClass().getSimpleName());
        }
    }

    static String body(Delivery message) {
        return """
                Recibimos una solicitud para recuperar tu acceso a CitaFlow.

                Código temporal: %s
                Para establecer tu nueva contraseña abre este enlace:
                https://citaflow.evolthia.com/?company=%s#reset-password=%s

                El código y el enlace caducan en 15 minutos y solo se pueden usar una vez.
                Por seguridad, el código no permite iniciar sesión directamente.
                Si no solicitaste este cambio, ignora este correo. Tu contraseña actual seguirá funcionando.

                Equipo CitaFlow · EvolthIA Technologies
                """.formatted(message.code(), message.company(), message.token());
    }

    boolean complete(String token, String code, String newPassword) {
        if (token == null || !token.matches("[A-Za-z0-9_-]{43}") || code == null
                || !code.matches("CitaFlow[0-9]{3}") || !validNewPassword(newPassword)) return false;
        byte[] tokenHash = hash(token);
        return Boolean.TRUE.equals(transactions.execute(status -> {
            var id = db.sql("SELECT account_id FROM password_recovery WHERE token_hash = ?")
                    .param(tokenHash).query(Long.class).optional();
            if (id.isEmpty()) return false;
            lockAccount(id.get());
            var recovery = db.sql("""
                    SELECT r.account_id, r.code_hash, r.credential_fingerprint, r.expires_at, r.attempts,
                        r.used_at, a.subject, l.email, l.password_hash, a.enabled, l.super_admin, r.company_slug, r.role
                    FROM password_recovery r JOIN account a ON a.id=r.account_id
                    JOIN local_credential l ON l.account_id=a.id WHERE r.token_hash = ? AND r.account_id = ?
                    """).params(tokenHash, id.get()).query((rs, row) -> new Recovery(rs.getLong(1), rs.getString(2),
                    rs.getBytes(3), rs.getObject(4, LocalDateTime.class), rs.getInt(5),
                    rs.getObject(6, LocalDateTime.class), rs.getString(7), rs.getString(8), rs.getString(9),
                    rs.getBoolean(10), rs.getBoolean(11), rs.getString(12),
                    LocalLoginController.Role.valueOf(rs.getString(13)))).optional();
            if (recovery.isEmpty()) return false;
            var r = recovery.get();
            LocalDateTime now = now();
            if (r.usedAt() != null || !r.expiresAt().isAfter(now) || r.attempts() >= MAX_ATTEMPTS
                    || !r.enabled() || r.superAdmin() || !eligibleRole(r.role())
                    || !MessageDigest.isEqual(r.fingerprint(), hash(r.passwordHash()))
                    || eligible(r.email(), r.company(), r.role()).filter(a -> a.id() == r.id()).isEmpty()) return false;
            if (!passwords.matches(code, r.codeHash())) {
                db.sql("UPDATE password_recovery SET attempts=attempts+1 WHERE account_id=? AND token_hash=?")
                        .params(r.id(), tokenHash).update();
                return false;
            }
            if (passwords.matches(newPassword, r.passwordHash())) return false;
            if (db.sql("UPDATE local_credential SET password_hash=? WHERE account_id=? AND password_hash=? AND super_admin=FALSE")
                    .params(passwords.encode(newPassword), r.id(), r.passwordHash()).update() != 1) return false;
            db.sql("UPDATE password_recovery SET used_at=? WHERE account_id=? AND token_hash=?")
                    .params(now, r.id(), tokenHash).update();
            sessions.revokeAccount(r.subject());
            return true;
        }));
    }

    private Optional<Account> eligible(String email, String company, LocalLoginController.Role role) {
        if (!eligibleRole(role)) return Optional.empty();
        return db.sql("""
                SELECT a.id,l.email,l.password_hash FROM account a JOIN local_credential l ON l.account_id=a.id
                WHERE l.email=? AND a.enabled=TRUE AND l.super_admin=FALSE
                AND EXISTS (SELECT 1 FROM membership m JOIN company c ON c.id=m.company_id
                    WHERE m.account_id=a.id AND c.slug=? AND c.status='ACTIVE' AND m.role=?)
                """).params(LocalAccounts.normalize(email), company, role.name())
                .query((rs, row) -> new Account(rs.getLong(1), rs.getString(2), rs.getString(3))).optional();
    }

    private void lockAccount(long id) {
        db.sql("SELECT id FROM account WHERE id=? FOR UPDATE").param(id).query(Long.class).optional();
    }
    private LocalDateTime now() { return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC); }
    static boolean eligibleRole(LocalLoginController.Role role) {
        return role == LocalLoginController.Role.COMPANY_ADMIN || role == LocalLoginController.Role.EMPLOYEE;
    }
    static boolean validNewPassword(String password) {
        return password != null && password.length() >= 12 && password.length() <= 128 && !password.isBlank()
                && !password.matches("(?i)CitaFlow[0-9]+");
    }
    static String newCode() { return String.format(Locale.ROOT, "CitaFlow%03d", 100 + RANDOM.nextInt(900)); }
    static String newToken() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
    static byte[] hash(String value) {
        try { return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)); }
        catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

    @PreDestroy void close() { delivery.shutdownNow(); }
    record Delivery(String email, String company, String token, String code) {
        @Override public String toString() { return "Delivery[redacted]"; }
    }
    private record Account(long id, String email, String hash) {}
    private record Recovery(long id, String codeHash, byte[] fingerprint, LocalDateTime expiresAt, int attempts,
                            LocalDateTime usedAt, String subject, String email, String passwordHash, boolean enabled,
                            boolean superAdmin, String company, LocalLoginController.Role role) {}
}
