package com.evolthia.citaflow;

import com.evolthia.citaflow.PlatformController.Company;
import jakarta.annotation.PreDestroy;
import jakarta.mail.internet.InternetAddress;
import jakarta.validation.constraints.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

@Service
class MarketingCampaigns {
    private static final Logger LOG = LoggerFactory.getLogger(MarketingCampaigns.class);
    private static final SecureRandom RANDOM = new SecureRandom();
    static final int MAX_RECIPIENTS = 2000;
    static final String TOKEN_PATTERN = "[A-Za-z0-9_-]{43}";
    private final JdbcClient master;
    private final TenantRegistry registry;
    private final AppointmentEmails emails;
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> new Thread(r, "marketing-email"));
    private final java.util.concurrent.atomic.AtomicBoolean dispatching = new java.util.concurrent.atomic.AtomicBoolean();

    MarketingCampaigns(JdbcClient master, TenantRegistry registry, AppointmentEmails emails) {
        this.master = master;
        this.registry = registry;
        this.emails = emails;
    }

    record Input(@NotBlank @Pattern(regexp="[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}") String id,
                 @NotBlank @Size(max=200) String subject, @NotBlank @Size(max=5000) String body,
                 @NotEmpty @Size(max=MAX_RECIPIENTS) List<@NotNull @Positive Long> customerIds,
                 @AssertTrue boolean authorized) {}
    record Customer(long id, String name, String email, String eligibility) {}
    record Recipient(long id, String name, String email) {}
    record Campaign(String id, String subject, LocalDateTime createdAt, boolean image, long total,
                    long pending, long accepted, long failed, long skipped) {}
    record Quota(int monthlyLimit, long used, long remaining, Instant resetsAt) {}
    record Month(LocalDateTime startUtc, LocalDateTime endUtc, Instant resetsAt) {}
    record View(boolean available, List<Customer> customers, List<Campaign> campaigns, Quota quota) {}
    record Job(String campaign, long customer, String destination, byte[] emailHash, String subject,
               String body, byte[] image) {}

    View view(Company company) {
        JdbcClient jdbc = registry.database(company.database()).jdbc();
        return new View(emails.configured(), customers(jdbc), history(jdbc), quota(company, jdbc, Instant.now()));
    }

    static Month month(Company company, Instant now) {
        var zone = ZoneId.of(company.zone());
        var first = YearMonth.from(now.atZone(zone)).atDay(1);
        var start = first.atStartOfDay(zone).toInstant();
        var end = first.plusMonths(1).atStartOfDay(zone).toInstant();
        return new Month(LocalDateTime.ofInstant(start, ZoneOffset.UTC),
                LocalDateTime.ofInstant(end, ZoneOffset.UTC), end);
    }

    Quota quota(Company company, JdbcClient jdbc, Instant now) {
        int limit = Memberships.currentPlan(master, company.id()).maxCampaignsPerMonth();
        Month month = month(company, now);
        // Count committed campaign records, never recipients or send attempts. Rejected requests
        // roll back, while accepted campaigns reserve a slot even if delivery is later uncertain.
        long used = jdbc.sql("SELECT COUNT(*) FROM marketing_campaign WHERE created_at >= ? AND created_at < ?")
                .params(month.startUtc(), month.endUtc()).query(Long.class).single();
        return new Quota(limit, used, Math.max(0, limit - used), month.resetsAt());
    }

    static void requireQuota(Quota quota) {
        if (quota.remaining() <= 0) {
            var error = new ResponseStatusException(HttpStatus.CONFLICT,
                    "Alcanzaste el límite de " + quota.monthlyLimit()
                    + " campañas al mes de tu membresía. "
                    + switch (quota.monthlyLimit()) {
                        case 7 -> "Cambia a Premium para enviar hasta 15 campañas al mes.";
                        case 15 -> "Cambia a Ultimate para enviar hasta 50 campañas al mes.";
                        default -> "Podrás enviar más el próximo mes. Si necesitas más capacidad, contacta con soporte de CitaFlow.";
                    });
            error.getBody().setProperty("code", "CAMPAIGN_LIMIT");
            throw error;
        }
    }

    static List<Customer> customers(JdbcClient jdbc) {
        var suppressed = new HashSet<String>();
        jdbc.sql("SELECT HEX(email_hash) FROM marketing_opt_out").query(String.class).list()
                .forEach(value -> suppressed.add(value.toLowerCase(Locale.ROOT)));
        var seen = new HashSet<String>();
        return jdbc.sql("SELECT id, name, email FROM customer ORDER BY name, id")
                .query((rs, row) -> new Recipient(rs.getLong("id"), rs.getString("name"), rs.getString("email")))
                .list().stream().map(recipient -> {
                    String email = normalized(recipient.email());
                    String eligibility = email == null ? "NO_EMAIL"
                            : suppressed.contains(HexFormat.of().formatHex(hash(email))) ? "OPTED_OUT"
                            : !seen.add(email) ? "DUPLICATE" : "ELIGIBLE";
                    return new Customer(recipient.id(), recipient.name(), recipient.email(), eligibility);
                }).toList();
    }

    static List<Campaign> history(JdbcClient jdbc) {
        return jdbc.sql("""
                SELECT c.id, c.subject, c.created_at, c.image_data IS NOT NULL AS image,
                    COUNT(r.customer_id) AS total,
                    SUM(r.status IN ('PENDING','SENDING')) AS pending,
                    SUM(r.status = 'ACCEPTED') AS accepted,
                    SUM(r.status = 'FAILED') AS failed,
                    SUM(r.status = 'SKIPPED') AS skipped
                FROM marketing_campaign c JOIN marketing_recipient r ON r.campaign_id = c.id
                GROUP BY c.id, c.subject, c.created_at, image
                ORDER BY c.created_at DESC, c.id DESC LIMIT 50
                """).query((rs,row) -> new Campaign(rs.getString("id"), rs.getString("subject"),
                rs.getObject("created_at", LocalDateTime.class), rs.getBoolean("image"), rs.getLong("total"),
                rs.getLong("pending"), rs.getLong("accepted"), rs.getLong("failed"), rs.getLong("skipped"))).list();
    }

    String enqueue(Company company, long actor, Input input, MultipartFile image) {
        if (!emails.configured()) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "El correo no está configurado.");
        if (!input.authorized() || input.subject().chars().anyMatch(Character::isISOControl))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Confirma la autorización de los destinatarios y usa un asunto válido.");
        var database = registry.database(company.database());
        var jdbc = database.jdbc();
        // A repeated request after a timeout cannot launch another campaign.
        if (exists(jdbc, input.id())) return input.id();
        byte[] optimized = MarketingImage.optimize(image);
        return database.transaction().execute(status -> {
            // This singleton row is tenant-local and locked until commit across all application
            // instances. Recheck idempotency before quota so a retry of the final slot is accepted.
            jdbc.sql("SELECT id FROM marketing_campaign_guard WHERE id = 1 FOR UPDATE").query(Integer.class).single();
            if (exists(jdbc, input.id())) return input.id();
            Instant now = Instant.now();
            requireQuota(quota(company, jdbc, now));
            int created = jdbc.sql("""
                    INSERT IGNORE INTO marketing_campaign (id, subject, body, image_data, created_by, created_at)
                    VALUES (?, ?, ?, ?, ?, ?)
                    """).params(input.id(), input.subject().strip(), input.body().strip(), optimized, actor,
                            LocalDateTime.ofInstant(now, ZoneOffset.UTC)).update();
            if (created == 0) return input.id();
            Set<Long> selected = new HashSet<>(input.customerIds());
            List<Customer> eligible = customers(jdbc).stream()
                    .filter(c -> selected.contains(c.id()) && c.eligibility().equals("ELIGIBLE")).toList();
            // Reject stale or unknown selection instead of silently changing which recipients get mail.
            if (eligible.size() != selected.size()) throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "La lista de destinatarios cambió. Actualiza y selecciona los clientes autorizados.");
            for (Customer c : eligible) {
                String email = normalized(c.email());
                jdbc.sql("""
                        INSERT INTO marketing_recipient (campaign_id, customer_id, destination, email_hash)
                        VALUES (?, ?, ?, ?)
                        """).params(input.id(), c.id(), email, hash(email)).update();
            }
            return input.id();
        });
    }

    private static boolean exists(JdbcClient jdbc, String id) {
        return jdbc.sql("SELECT COUNT(*) FROM marketing_campaign WHERE id = ?").param(id).query(Long.class).single() != 0;
    }

    @Scheduled(fixedDelayString = "${citaflow.marketing.poll-ms:30000}", initialDelayString = "${citaflow.marketing.poll-ms:30000}")
    void poll() {
        if (!emails.configured() || !dispatching.compareAndSet(false, true)) return;
        try {
            executor.submit(() -> {
                try { dispatch(); } finally { dispatching.set(false); }
            });
        } catch (RejectedExecutionException e) { dispatching.set(false); }
    }

    void dispatch() {
        if (!emails.configured()) return;
        var companies = master.sql("""
                SELECT id, slug, name, zone_id, currency, database_name FROM company WHERE status = 'ACTIVE'
                AND NOT EXISTS (SELECT 1 FROM subscription s WHERE s.company_id = company.id
                    AND s.expires_at_utc <= UTC_TIMESTAMP())
                """).query((rs, row) -> new Company(rs.getLong("id"), rs.getString("slug"), rs.getString("name"),
                rs.getString("zone_id"), rs.getString("currency"), rs.getString("database_name"), true)).list();
        for (Company company : companies) {
            try { dispatchCompany(company, registry.database(company.database()).jdbc()); }
            catch (RuntimeException failure) {
                LOG.warn("Marketing queue unavailable: company={}, error={}", company.slug(), failure.getClass().getSimpleName());
            }
        }
    }

    void dispatchCompany(Company company, JdbcClient jdbc) {
        // Do not retry uncertain deliveries after process death; avoid duplicate marketing email.
        jdbc.sql("""
                UPDATE marketing_recipient SET status='FAILED', updated_at=UTC_TIMESTAMP(6)
                WHERE status='SENDING' AND claimed_at < UTC_TIMESTAMP(6) - INTERVAL 15 MINUTE
                """).update();
        var jobs = jdbc.sql("""
                SELECT r.campaign_id, r.customer_id, r.destination, r.email_hash, c.subject, c.body, c.image_data
                FROM marketing_recipient r JOIN marketing_campaign c ON c.id=r.campaign_id
                WHERE r.status='PENDING' ORDER BY c.created_at, r.campaign_id, r.customer_id LIMIT 10
                """).query((rs, row) -> new Job(rs.getString("campaign_id"), rs.getLong("customer_id"),
                    rs.getString("destination"), rs.getBytes("email_hash"), rs.getString("subject"),
                    rs.getString("body"), rs.getBytes("image_data"))).list();
        for (Job job : jobs) {
            String token = token();
            // Claim once, across app instances, and check that the address is still a customer and has not opted out.
            int claimed = jdbc.sql("""
                    UPDATE marketing_recipient r
                    SET r.status='SENDING', r.claimed_at=UTC_TIMESTAMP(6), r.token_hash=?
                    WHERE r.campaign_id=? AND r.email_hash=? AND r.status='PENDING'
                    AND EXISTS (SELECT 1 FROM customer c WHERE c.id=r.customer_id AND LOWER(TRIM(c.email))=r.destination)
                    AND NOT EXISTS (SELECT 1 FROM marketing_opt_out o WHERE o.email_hash=r.email_hash)
                    """).params(hash(token), job.campaign(), job.emailHash()).update();
            if (claimed == 0) {
                jdbc.sql("""
                        UPDATE marketing_recipient SET status='SKIPPED', updated_at=UTC_TIMESTAMP(6)
                        WHERE campaign_id=? AND email_hash=? AND status='PENDING'
                        """).params(job.campaign(), job.emailHash()).update();
                continue;
            }
            String result;
            try {
                emails.sendCampaign(company, job.destination(), job.subject(), job.body(), job.image(),
                        "https://citaflow.evolthia.com/api/v1/public/" + company.slug() + "/marketing-unsubscribe?token=" + token);
                result = "ACCEPTED";
            } catch (Exception failure) {
                result = "FAILED";
                LOG.warn("Marketing delivery unconfirmed: company={}, error={}", company.slug(),
                        failure.getClass().getSimpleName());
            }
            jdbc.sql("""
                    UPDATE marketing_recipient SET status=?, updated_at=UTC_TIMESTAMP(6)
                    WHERE campaign_id=? AND email_hash=? AND status='SENDING'
                    """).params(result, job.campaign(), job.emailHash()).update();
        }
    }

    boolean unsubscribe(Company company, String token) {
        if (token == null || !token.matches(TOKEN_PATTERN)) return false;
        var jdbc = registry.database(company.database()).jdbc();
        var emailHash = jdbc.sql("SELECT email_hash FROM marketing_recipient WHERE token_hash=?")
                .param(hash(token)).query(byte[].class).optional();
        if (emailHash.isEmpty()) return false;
        jdbc.sql("INSERT IGNORE INTO marketing_opt_out (email_hash) VALUES (?)").param(emailHash.get()).update();
        return true;
    }

    static String normalized(String email) {
        if (email == null) return null;
        String value = email.strip().toLowerCase(Locale.ROOT);
        if (value.isBlank() || value.length() > 254 || !value.matches(ContactValidation.EMAIL)) return null;
        try {
            var address = new InternetAddress(value, true);
            address.validate();
            return value.equals(address.getAddress()) ? value : null;
        } catch (Exception e) { return null; }
    }

    static byte[] hash(String value) {
        try { return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)); }
        catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

    static String token() {
        byte[] random = new byte[32];
        RANDOM.nextBytes(random);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(random);
    }

    @PreDestroy void close() {
        executor.shutdownNow();
    }
}
