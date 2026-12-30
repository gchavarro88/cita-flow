package com.evolthia.citaflow;

import java.util.Locale;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.server.ResponseStatusException;

/** Email is a tenant-scoped identity, never a public authorization credential for a profile. */
final class CustomerIdentity {
    private CustomerIdentity() {}

    static String normalize(String email) {
        if (email == null) return null;
        String normalized = email.strip().toLowerCase(Locale.ROOT);
        return normalized.isEmpty() ? null : normalized;
    }

    static long reserve(JdbcClient jdbc, String name, String email, String phone) {
        String identity = normalize(email);
        if (identity == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Email required");
        // Atomic unique-key upsert. Never attach or alter an account-linked profile from an anonymous booking.
        jdbc.sql("""
                INSERT INTO customer (name,email,phone) VALUES (?, ?, ?)
                ON DUPLICATE KEY UPDATE
                    name = IF(account_id IS NULL, VALUES(name), name),
                    phone = IF(account_id IS NULL, COALESCE(NULLIF(VALUES(phone), ''), phone), phone)
                """).params(name.strip(), identity,phone).update();
        return jdbc.sql("SELECT id FROM customer WHERE email_identity = CAST(? AS BINARY)")
                .param(identity).query(Long.class).single();
    }

    static void create(JdbcClient jdbc, Long account, String name, String email, String phone) {
        try {
            // Account-associated creation may update only its own record, never another row with the same email.
            if (account != null) {
                var existing = jdbc.sql("SELECT id FROM customer WHERE account_id=? FOR UPDATE")
                        .param(account).query(Long.class).optional();
                if (existing.isPresent()) {
                    update(jdbc, existing.get(), name, email, phone);
                    return;
                }
            }
            jdbc.sql("INSERT INTO customer (account_id,name,email,phone) VALUES (?, ?, ?, ?)")
                    .params(account,name.strip(),normalize(email),phone).update();
        } catch (DuplicateKeyException failure) { throw conflict(); }
    }

    static void update(JdbcClient jdbc, long id, String name, String email, String phone) {
        try {
            if (jdbc.sql("SELECT id FROM customer WHERE id=? FOR UPDATE").param(id).query(Long.class).optional().isEmpty())
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Customer not found");
            jdbc.sql("UPDATE customer SET name=?,email=?,phone=? WHERE id=?")
                    .params(name.strip(),normalize(email),phone,id).update();
        } catch (DuplicateKeyException failure) { throw conflict(); }
    }

    private static ResponseStatusException conflict() {
        return new ResponseStatusException(HttpStatus.CONFLICT, "Ya existe un cliente con ese correo electrónico en tu empresa. Busca y edita el registro existente.");
    }
}
