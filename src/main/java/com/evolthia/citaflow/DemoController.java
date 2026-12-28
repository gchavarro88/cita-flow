package com.evolthia.citaflow;

import jakarta.servlet.http.HttpServletRequest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.HexFormat;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.util.WebUtils;

@RestController
@RequestMapping("/api/v1")
@ConditionalOnProperty(name="citaflow.auth.mode", havingValue="local", matchIfMissing=true)
class DemoController {
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final String COOKIE = "citaflow_demo";
    private static final Duration LIFE = Duration.ofMinutes(30);
    private final DemoAccess demo;
    private final PlatformController platform;
    private final LocalLoginController login;
    private final BrowserSessions sessions;
    private final JdbcClient db;

    DemoController(DemoAccess demo, PlatformController platform, LocalLoginController login,
                   BrowserSessions sessions, JdbcClient db) {
        this.demo = demo;
        this.platform = platform;
        this.login = login;
        this.sessions = sessions;
        this.db = db;
    }

    record Invitation(String link, Instant expiresAt) {
        @Override public String toString() { return "Invitation[redacted]"; }
    }
    record Exchange(String code) {
        @Override public String toString() { return "Exchange[redacted]"; }
    }

    @GetMapping("/platform/demo")
    boolean available(@AuthenticationPrincipal Jwt jwt) {
        platform.requireSuperAdmin(jwt);
        return demo.enabled;
    }

    private void requireOrigin(HttpServletRequest request) {
        if (!demo.enabled || !demo.origin.equals(request.getHeader("Origin"))
                || (demo.origin.startsWith("https:") && !request.isSecure())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
    }

    private long requireAccount() {
        Long account = demo.account();
        if (account == null) throw denied();
        return account;
    }

    private ResponseStatusException denied() {
        return new ResponseStatusException(HttpStatus.FORBIDDEN);
    }

    private void lock() {
        db.sql("SELECT account_id FROM demo_instance WHERE account_id=? FOR UPDATE").param(requireAccount())
                .query(Long.class).optional().orElseThrow(this::denied);
    }

    @PostMapping("/platform/demo")
    @Transactional(transactionManager="transactionManager", isolation=Isolation.READ_COMMITTED)
    ResponseEntity<Invitation> invite(@AuthenticationPrincipal Jwt jwt, HttpServletRequest request) {
        platform.requireSuperAdmin(jwt);
        requireOrigin(request);
        lock();
        db.sql("DELETE FROM demo_invitation WHERE expires_at<=UTC_TIMESTAMP() LIMIT 100").update();
        byte[] random = new byte[32];
        RANDOM.nextBytes(random);
        String code = Base64.getUrlEncoder().withoutPadding().encodeToString(random);
        Instant end = Instant.now().truncatedTo(ChronoUnit.SECONDS).plus(Duration.ofHours(24));
        db.sql("""
                INSERT INTO demo_invitation(digest,company_id,expires_at)
                SELECT ?,company_id,? FROM demo_instance WHERE account_id=?
                """).params(digest(code), LocalDateTime.ofInstant(end, ZoneOffset.UTC), requireAccount()).update();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(new Invitation(demo.origin + "/demo.html#" + code, end));
    }

    @PostMapping("/platform/demo/revoke")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Transactional(transactionManager="transactionManager", isolation=Isolation.READ_COMMITTED)
    void revoke(@AuthenticationPrincipal Jwt jwt, HttpServletRequest request) {
        platform.requireSuperAdmin(jwt);
        requireOrigin(request);
        db.sql("SELECT account_id FROM demo_instance FOR UPDATE").query(Long.class).list();
        db.sql("DELETE FROM demo_invitation").update();
        sessions.revokeAccount(DemoAccess.SUBJECT);
    }

    private byte[] digest(String code) {
        return HexFormat.of().parseHex(BrowserSessions.id(code));
    }

    @PostMapping(value="/auth/demo/exchange", consumes=MediaType.APPLICATION_JSON_VALUE)
    @Transactional(transactionManager="transactionManager", isolation=Isolation.READ_COMMITTED)
    ResponseEntity<LocalLoginController.Session> exchange(@RequestBody Exchange input, HttpServletRequest request) {
        requireOrigin(request);
        if (input.code() == null || !input.code().matches("[A-Za-z0-9_-]{43}")) throw denied();
        lock();
        long account = requireAccount();
        if (db.sql("""
                DELETE FROM demo_invitation WHERE digest=? AND expires_at>UTC_TIMESTAMP()
                AND company_id=(SELECT company_id FROM demo_instance WHERE account_id=?)
                """).params(digest(input.code()), account).update() != 1) throw denied();
        sessions.revoke(cookie(request));
        return begin(account);
    }

    // No tenant selector, credentials, commercial cookie or caller-supplied identity.
    @PostMapping(value="/auth/demo/start", consumes=MediaType.APPLICATION_JSON_VALUE)
    @Transactional(transactionManager="transactionManager", isolation=Isolation.READ_COMMITTED)
    ResponseEntity<LocalLoginController.Session> start(HttpServletRequest request) {
        demo.requirePublicOrigin(request);
        lock();
        long account = requireAccount();
        String token = cookie(request);
        var existing = sessions.find(token).filter(s -> DemoAccess.SUBJECT.equals(s.subject())
                && DemoAccess.SLUG.equals(s.company()) && s.role()==LocalLoginController.Role.COMPANY_ADMIN);
        if (existing.isPresent()) {
            return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                    .body(issue(account, token, existing.get().expiresAt()));
        }
        return begin(account);
    }

    private ResponseEntity<LocalLoginController.Session> begin(long account) {
        var expires = Instant.now().truncatedTo(ChronoUnit.SECONDS).plus(LIFE);
        String token = sessions.create(account, LocalLoginController.Role.COMPANY_ADMIN, DemoAccess.SLUG, expires);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .header(HttpHeaders.SET_COOKIE, cookie(token, LIFE)).body(issue(account, token, expires));
    }

    private LocalLoginController.Session issue(long account, String token, Instant expires) {
        var identity = new LocalAccounts.Identity(account, DemoAccess.SUBJECT, true,
                "demo@example.invalid", "Demo Master Barber", null, false);
        return login.issue(identity, LocalLoginController.Role.COMPANY_ADMIN, DemoAccess.SLUG, token,
                Instant.now().truncatedTo(ChronoUnit.SECONDS), expires);
    }

    @PostMapping(value="/auth/demo/resume", consumes=MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<LocalLoginController.Session> resume(HttpServletRequest request) {
        requireOrigin(request);
        String token = cookie(request);
        var saved = sessions.find(token).filter(s -> DemoAccess.SUBJECT.equals(s.subject())
                && DemoAccess.SLUG.equals(s.company()) && s.role()==LocalLoginController.Role.COMPANY_ADMIN)
                .orElseThrow(this::denied);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(issue(requireAccount(), token, saved.expiresAt()));
    }

    @PostMapping(value="/auth/demo/logout", consumes=MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<Void> logout(HttpServletRequest request) {
        requireOrigin(request);
        sessions.revoke(cookie(request));
        return ResponseEntity.noContent().header(HttpHeaders.SET_COOKIE, cookie("", Duration.ZERO)).build();
    }

    private String cookie(HttpServletRequest request) {
        var cookie = WebUtils.getCookie(request, COOKIE);
        return cookie == null ? null : cookie.getValue();
    }

    private String cookie(String token, Duration age) {
        return ResponseCookie.from(COOKIE, token).httpOnly(true).sameSite("Strict")
                .secure(demo.origin.startsWith("https:")).path("/demo-api/api/v1/auth/demo").maxAge(age).build().toString();
    }
}
