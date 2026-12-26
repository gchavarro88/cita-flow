package com.evolthia.citaflow;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/v1/auth")
@ConditionalOnProperty(name = "citaflow.auth.mode", havingValue = "local", matchIfMissing = true)
class LocalLoginController {
    private static final Duration SESSION_LIFETIME = Duration.ofDays(1);
    private final LocalAccounts accounts;
    private final JdbcClient master;
    private final JwtEncoder encoder;
    private final BrowserSessions sessions;

    LocalLoginController(LocalAccounts accounts, JdbcClient master, JwtEncoder encoder, BrowserSessions sessions) {
        this.accounts = accounts;
        this.master = master;
        this.encoder = encoder;
        this.sessions = sessions;
    }

    @PostMapping("/login")
    // Replaying an already removed cookie must not gap-lock unrelated session inserts.
    @Transactional(transactionManager = "transactionManager", isolation = Isolation.READ_COMMITTED)
    ResponseEntity<Session> login(@Valid @RequestBody Login input, HttpServletRequest request) {
        var account = accounts.authenticate(input.email(), input.password()).orElseThrow(this::invalidCredentials);
        String company = input.role() == Role.SUPER_ADMIN ? null : input.company();
        requireRole(account, input.role(), company);
        boolean superAdmin = input.role() == Role.SUPER_ADMIN;
        sessions.revoke(sessions.readCookie(request, superAdmin));
        Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        Instant expiresAt = now.plus(SESSION_LIFETIME);
        String token = sessions.create(account.id(), input.role(), company, expiresAt);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .header(HttpHeaders.SET_COOKIE, sessions.cookie(superAdmin, token, SESSION_LIFETIME).toString())
                .body(issue(account, input.role(), company, token, now, expiresAt));
    }

    @PostMapping(value = "/session", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<Session> resume(@RequestParam(defaultValue = "false") boolean superAdmin, HttpServletRequest request) {
        String token = sessions.readCookie(request, superAdmin);
        var saved = sessions.find(token)
                .filter(session -> (session.role() == Role.SUPER_ADMIN) == superAdmin)
                .orElseThrow(this::invalidCredentials);
        var account = accounts.findBySubject(saved.subject()).filter(LocalAccounts.Identity::enabled)
                .orElseThrow(this::invalidCredentials);
        requireRole(account, saved.role(), saved.company());
        Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        if (!saved.expiresAt().isAfter(now)) throw invalidCredentials();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(issue(account, saved.role(), saved.company(), token, now, saved.expiresAt()));
    }

    @PostMapping(value = "/logout", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<Void> logout(@RequestParam(defaultValue = "false") boolean superAdmin, HttpServletRequest request) {
        sessions.revoke(sessions.readCookie(request, superAdmin));
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore())
                .header(HttpHeaders.SET_COOKIE, sessions.cookie(superAdmin, null, Duration.ZERO).toString()).build();
    }

    private void requireRole(LocalAccounts.Identity account, Role role, String company) {
        boolean permitted = role == Role.SUPER_ADMIN ? account.superAdmin() : company != null && master.sql("""
                SELECT EXISTS (SELECT 1 FROM membership m JOIN company c ON c.id = m.company_id
                WHERE m.account_id = ? AND m.role = ? AND c.slug = ? AND c.status = 'ACTIVE')
                """).params(account.id(), role.name(), company).query(Boolean.class).single();
        if (!permitted) throw invalidCredentials();
    }

    private Session issue(LocalAccounts.Identity account, Role role, String company, String browserToken,
                          Instant now, Instant expiresAt) {
        var claims = JwtClaimsSet.builder().issuer(LocalTokenConfiguration.ISSUER).subject(account.subject())
                .issuedAt(now).expiresAt(expiresAt).claim("role", role.name())
                .claim("sid", BrowserSessions.id(browserToken));
        if (company != null) claims.claim("company", company);
        String token = encoder.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(),
                claims.build())).getTokenValue();
        var membershipEnd = company == null ? null : Memberships.expiry(master, company);
        return new Session(token, "Bearer", Duration.between(now, expiresAt).toSeconds(),
                account.name(), account.email(), role, company, membershipEnd,
                membershipEnd != null && !membershipEnd.isAfter(now));
    }

    @PutMapping("/password")
    @Transactional("transactionManager")
    ResponseEntity<Void> changePassword(@AuthenticationPrincipal Jwt token,
                                        @Valid @RequestBody PasswordChange input) {
        accounts.changePassword(token.getSubject(), input.currentPassword(), input.newPassword());
        sessions.revokeAccount(token.getSubject());
        return ResponseEntity.noContent().header(HttpHeaders.SET_COOKIE,
                sessions.cookie("SUPER_ADMIN".equals(token.getClaimAsString("role")), null, Duration.ZERO).toString()).build();
    }

    private ResponseStatusException invalidCredentials() {
        return new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Invalid credentials");
    }

    enum Role { SUPER_ADMIN, COMPANY_ADMIN, EMPLOYEE }
    record PasswordChange(@NotBlank @Size(max = 128) String currentPassword,
                          @NotBlank @Size(min = 8, max = 128) String newPassword) {
        @Override
        public String toString() {
            return "PasswordChange[redacted]";
        }
    }
    record Login(@NotBlank @Email(regexp = ContactValidation.EMAIL) @Size(max = 254) String email, @NotBlank @Size(max = 128) String password,
                 @NotNull Role role, @Size(max = 48) @Pattern(regexp = "[a-z0-9]+(?:-[a-z0-9]+)*") String company) {}
    record Session(String accessToken, String tokenType, long expiresIn, String name, String email, Role role,
                   String company, Instant membershipExpiresAt, boolean membershipExpired) {}
}
