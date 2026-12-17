package com.evolthia.citaflow;

import com.evolthia.citaflow.PlatformController.Company;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.server.ResponseStatusException;

final class AppointmentReviews {
    static final String TOKEN_PATTERN = "[A-Za-z0-9_-]{43}";
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final String COMPLETED_REVIEWS = """
            FROM appointment_review r
            JOIN appointment a ON a.id = r.appointment_id AND a.status = 'COMPLETED'
            """;

    private AppointmentReviews() {}

    static String invite(JdbcClient jdbc, Company company, long id, String email) {
        byte[] random = new byte[32];
        RANDOM.nextBytes(random);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(random);
        byte[] customer = hash(email.strip().toLowerCase(Locale.ROOT));
        int inserted = jdbc.sql("""
                INSERT INTO appointment_review (appointment_id, service_id, service_name, professional_name,
                    appointment_start, token_hash, invited_customer, expires_at)
                SELECT a.id, a.service_id, s.name, e.name, a.starts, :token, :customer, UTC_TIMESTAMP(6) + INTERVAL 30 DAY
                FROM appointment a
                JOIN service s ON s.id = a.service_id
                JOIN employee e ON e.id = a.employee_id
                LEFT JOIN appointment_review existing ON existing.appointment_id = a.id
                LEFT JOIN appointment_review reviewed ON reviewed.service_id = a.service_id
                    AND reviewed.reviewed_customer = :customer
                WHERE a.id = :id AND a.status = 'COMPLETED'
                    AND existing.appointment_id IS NULL AND reviewed.appointment_id IS NULL
                """).param("id", id).param("token", hash(token)).param("customer", customer).update();
        return inserted == 1
                ? "https://citaflow.evolthia.com/?company=" + company.slug() + "#review=" + token : null;
    }

    static Summary summary(JdbcClient jdbc) {
        return jdbc.sql("SELECT AVG(r.rating) AS average, COUNT(*) AS total " + COMPLETED_REVIEWS
                        + " WHERE r.published_at IS NOT NULL")
                .query((rs, row) -> new Summary(rs.getBigDecimal("average"), rs.getLong("total"))).single();
    }

    static Page list(JdbcClient jdbc, Company company, int page) {
        int size = 10;
        var rows = jdbc.sql("""
                SELECT r.appointment_id, r.rating, r.comment, r.service_name, r.professional_name, r.appointment_start
                """ + COMPLETED_REVIEWS
                + " WHERE r.published_at IS NOT NULL ORDER BY r.published_at DESC, r.appointment_id DESC LIMIT ? OFFSET ?")
                .params(size + 1, (long) page * size).query((rs, row) -> new Review(
                        rs.getLong("appointment_id"), rs.getInt("rating"), rs.getString("comment"),
                        rs.getString("service_name"), rs.getString("professional_name"),
                        localDay(rs.getObject("appointment_start", LocalDateTime.class), company))).list();
        boolean hasMore = rows.size() > size;
        return new Page(company.name(), hasMore ? List.copyOf(rows.subList(0, size)) : rows, hasMore);
    }

    static Invitation invitation(JdbcClient jdbc, Company company, String token) {
        return jdbc.sql("""
                SELECT r.service_name, r.professional_name, r.appointment_start, r.published_at IS NOT NULL AS submitted,
                    EXISTS (SELECT 1 FROM appointment_review other WHERE other.service_id = r.service_id
                        AND other.reviewed_customer = r.invited_customer) AS already_reviewed
                """ + COMPLETED_REVIEWS + " WHERE r.token_hash = ? AND r.expires_at > UTC_TIMESTAMP(6)")
                .param(hash(token)).query((rs, row) -> new Invitation(company.name(),
                        rs.getString("service_name"), rs.getString("professional_name"),
                        localDay(rs.getObject("appointment_start", LocalDateTime.class), company),
                        rs.getBoolean("submitted") || rs.getBoolean("already_reviewed")))
                .optional().orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    }

    static void publish(JdbcClient jdbc, String token, int rating, String comment) {
        try {
            int changed = jdbc.sql("""
                    UPDATE appointment_review r
                    JOIN appointment a ON a.id = r.appointment_id AND a.status = 'COMPLETED'
                    SET r.rating = ?, r.comment = ?, r.published_at = UTC_TIMESTAMP(6),
                        r.reviewed_customer = r.invited_customer
                    WHERE r.token_hash = ? AND r.published_at IS NULL AND r.expires_at > UTC_TIMESTAMP(6)
                    """).params(rating, comment == null ? "" : comment.strip(), hash(token)).update();
            if (changed == 0) throw new ResponseStatusException(HttpStatus.CONFLICT);
        } catch (DuplicateKeyException failure) {
            throw new ResponseStatusException(HttpStatus.CONFLICT);
        }
    }

    private static LocalDate localDay(LocalDateTime utc, Company company) {
        return utc.toInstant(ZoneOffset.UTC).atZone(ZoneId.of(company.zone())).toLocalDate();
    }

    private static byte[] hash(String value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException(failure);
        }
    }

    record Summary(BigDecimal average, long total) {}
    record Review(long id, int rating, String comment, String service, String professional, LocalDate day) {}
    record Page(String companyName, List<Review> reviews, boolean hasMore) {}
    record Invitation(String companyName, String service, String professional, LocalDate day, boolean submitted) {}
}
