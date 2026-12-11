package com.evolthia.citaflow;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.time.Instant;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/v1/auth")
@ConditionalOnProperty(name = "citaflow.auth.mode", havingValue = "local", matchIfMissing = true)
class LocalLoginController {
    private static final long TOKEN_SECONDS = 900;
    private final LocalAccounts accounts;
    private final JdbcClient master;
    private final JwtEncoder encoder;

    LocalLoginController(LocalAccounts accounts, JdbcClient master, JwtEncoder encoder) {
        this.accounts = accounts;
        this.master = master;
        this.encoder = encoder;
    }

    @PostMapping("/login")
    ResponseEntity<Session> login(@Valid @RequestBody Login input) {
        var account = accounts.authenticate(input.email(), input.password()).orElseThrow(this::invalidCredentials);
        if (input.role() == Role.SUPER_ADMIN) {
            if (!account.superAdmin()) throw invalidCredentials();
        } else if (input.company() == null || !master.sql("""
                SELECT EXISTS (SELECT 1 FROM membership m JOIN company c ON c.id = m.company_id
                WHERE m.account_id = ? AND m.role = ? AND c.slug = ? AND c.status = 'ACTIVE')
                """).params(account.id(), input.role().name(), input.company()).query(Boolean.class).single()) {
            throw invalidCredentials();
        }
        Instant now = Instant.now();
        var claims = JwtClaimsSet.builder().issuer(LocalTokenConfiguration.ISSUER).subject(account.subject())
                .issuedAt(now).expiresAt(now.plusSeconds(TOKEN_SECONDS)).claim("role", input.role().name());
        String company = input.role() == Role.SUPER_ADMIN ? null : input.company();
        if (company != null) claims.claim("company", company);
        String token = encoder.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(),
                claims.build())).getTokenValue();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(new Session(token, "Bearer", TOKEN_SECONDS, account.name(), account.email(), input.role(), company));
    }

    @PutMapping("/password")
    ResponseEntity<Void> changePassword(@AuthenticationPrincipal Jwt token,
                                        @Valid @RequestBody PasswordChange input) {
        accounts.changePassword(token.getSubject(), input.currentPassword(), input.newPassword());
        return ResponseEntity.noContent().build();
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
                   String company) {}
}
