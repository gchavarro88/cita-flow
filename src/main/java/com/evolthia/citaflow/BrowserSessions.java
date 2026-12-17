package com.evolthia.citaflow;

import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Optional;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseCookie;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.web.util.WebUtils;

@Component
class BrowserSessions {
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9_-]{43}");
    private static final Pattern ID = Pattern.compile("[0-9a-f]{64}");
    private final JdbcClient master;
    private final boolean secure;

    BrowserSessions(JdbcClient master, @Value("${citaflow.auth.secure-session-cookie:true}") boolean secure) {
        this.master = master;
        this.secure = secure;
    }

    String create(long accountId, LocalLoginController.Role role, String company, Instant expiresAt) {
        byte[] random = new byte[32];
        RANDOM.nextBytes(random);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(random);
        master.sql("DELETE FROM browser_session WHERE expires_at <= UTC_TIMESTAMP(6) LIMIT 100").update();
        master.sql("""
                INSERT INTO browser_session (token_hash, account_id, role, company_slug, expires_at)
                VALUES (?, ?, ?, ?, ?)
                """).params(hash(token), accountId, role.name(), company,
                        LocalDateTime.ofInstant(expiresAt, ZoneOffset.UTC)).update();
        return token;
    }

    Optional<Saved> find(String token) {
        if (!valid(token)) return Optional.empty();
        return master.sql("""
                SELECT a.subject, s.role, s.company_slug, s.expires_at
                FROM browser_session s JOIN account a ON a.id = s.account_id
                WHERE s.token_hash = ? AND s.expires_at > UTC_TIMESTAMP(6) AND a.enabled = TRUE
                """).param(hash(token)).query((rs, row) -> new Saved(rs.getString("subject"),
                        LocalLoginController.Role.valueOf(rs.getString("role")), rs.getString("company_slug"),
                        rs.getObject("expires_at", LocalDateTime.class).toInstant(ZoneOffset.UTC))).optional();
    }

    boolean isActive(String id) {
        if (!ID.matcher(id).matches()) return false;
        return master.sql("""
                SELECT EXISTS (SELECT 1 FROM browser_session s JOIN account a ON a.id = s.account_id
                    WHERE s.token_hash = ? AND s.expires_at > UTC_TIMESTAMP(6) AND a.enabled = TRUE)
                """).param(HexFormat.of().parseHex(id)).query(Boolean.class).single();
    }

    void revoke(String token) {
        if (valid(token)) {
            master.sql("DELETE FROM browser_session WHERE token_hash = ?").param(hash(token)).update();
        }
    }

    void revokeAccount(String subject) {
        master.sql("""
                DELETE s FROM browser_session s JOIN account a ON a.id = s.account_id WHERE a.subject = ?
                """).param(subject).update();
    }

    String readCookie(HttpServletRequest request, boolean superAdmin) {
        var cookie = WebUtils.getCookie(request, cookieName(superAdmin));
        return cookie == null ? null : cookie.getValue();
    }

    ResponseCookie cookie(boolean superAdmin, String token, Duration lifetime) {
        return ResponseCookie.from(cookieName(superAdmin), token == null ? "" : token)
                .httpOnly(true).secure(secure).sameSite("Strict").path("/api/v1/auth")
                .maxAge(lifetime).build();
    }

    static String id(String token) {
        return HexFormat.of().formatHex(hash(token));
    }

    private static boolean valid(String token) {
        return token != null && TOKEN.matcher(token).matches();
    }

    private static String cookieName(boolean superAdmin) {
        return superAdmin ? "citaflow_super_session" : "citaflow_session";
    }

    private static byte[] hash(String token) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException(failure);
        }
    }

    record Saved(String subject, LocalLoginController.Role role, String company, Instant expiresAt) {}
}
