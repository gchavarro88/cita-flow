package com.evolthia.citaflow;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.Locale;
import java.util.Optional;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
class LocalAccounts {
    static final String SUPER_SUBJECT = "citaflow:super-admin";
    private final JdbcClient master;
    private final PasswordEncoder passwords;
    private final String dummyHash;

    LocalAccounts(JdbcClient master, PasswordEncoder passwords) {
        this.master = master;
        this.passwords = passwords;
        this.dummyHash = passwords.encode(java.util.UUID.randomUUID().toString());
    }

    long create(String subject, Credentials input, boolean superAdmin) {
        String email = normalize(input.email());
        var existing = findBySubject(subject);
        if (existing.isPresent()) {
            Identity account = existing.get();
            if (!account.enabled() || !account.email().equals(email) || account.superAdmin() != superAdmin
                    || !passwords.matches(input.password(), account.hash())) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "Account credentials differ from registration");
            }
            return account.id();
        }

        master.sql("INSERT INTO account (subject) VALUES (?) ON DUPLICATE KEY UPDATE id = id").param(subject).update();
        long id = master.sql("SELECT id FROM account WHERE subject = ? AND enabled = TRUE").param(subject)
                .query(Long.class).optional().orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT));
        master.sql("INSERT INTO local_credential VALUES (?, ?, ?, ?, ?)")
                .params(id, email, input.name(), passwords.encode(input.password()), superAdmin).update();
        return id;
    }

    Optional<Identity> authenticate(String email, String password) {
        var identity = find("l.email = ?", normalize(email));
        // The login transaction and recovery both lock the account before checking/changing
        // credentials. A concurrent login cannot issue a session with a replaced password.
        if (identity.isPresent()) {
            long id = identity.get().id();
            master.sql("SELECT id FROM account WHERE id=? FOR UPDATE").param(id).query(Long.class).optional();
            identity = find("l.email = ?", normalize(email)).filter(a -> a.id() == id);
        }
        boolean valid = passwords.matches(password, identity.map(Identity::hash).orElse(dummyHash));
        return valid ? identity.filter(Identity::enabled) : Optional.empty();
    }

    Optional<Identity> findBySubject(String subject) {
        return find("a.subject = ?", subject);
    }

    boolean matchesPassword(Identity account, String password) {
        return password != null && passwords.matches(password, account.hash());
    }

    void changePassword(String subject, String currentPassword, String newPassword) {
        var account = findBySubject(subject).filter(Identity::enabled)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.UNAUTHORIZED));
        if (!passwords.matches(currentPassword, account.hash())) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "Incorrect current password");
        }
        if (currentPassword.equals(newPassword)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "New password must differ");
        }
        int updated = master.sql("""
                UPDATE local_credential l JOIN account a ON a.id = l.account_id
                SET l.password_hash = ?
                WHERE l.account_id = ? AND l.password_hash = ? AND a.enabled = TRUE
                """).params(passwords.encode(newPassword), account.id(), account.hash()).update();
        if (updated != 1) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Account changed during password update");
        }
    }

    private Optional<Identity> find(String condition, String value) {
        return master.sql("""
                SELECT a.id, a.subject, a.enabled, l.email, l.display_name, l.password_hash, l.super_admin
                FROM local_credential l JOIN account a ON a.id = l.account_id WHERE
                """ + " " + condition).param(value).query((rs, row) ->
                new Identity(rs.getLong(1), rs.getString(2), rs.getBoolean(3), rs.getString(4),
                        rs.getString(5), rs.getString(6), rs.getBoolean(7))).optional();
    }

    static String normalize(String email) {
        return email.strip().toLowerCase(Locale.ROOT);
    }

    record Credentials(@NotBlank @Email(regexp = ContactValidation.EMAIL) @Size(max = 254) String email, @NotBlank @Size(max = 160) String name,
                       @NotBlank @Size(min = 8, max = 128) String password) {
        @Override
        public String toString() {
            return "Credentials[redacted]";
        }
    }
    record Identity(long id, String subject, boolean enabled, String email, String name, String hash,
                    boolean superAdmin) {}
}
