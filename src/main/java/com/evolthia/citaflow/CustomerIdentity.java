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
        lock(jdbc);
        if (identity == null) {
            String number = WhatsAppBookings.internationalNumber(phone);
            if (number.isEmpty()) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Provide a valid email or WhatsApp number");
            // Names help separate family/shared numbers; don't claim account-linked profiles.
            // Never merge multiple pre-existing matches or infer a contact from an unrelated row.
            var candidates = jdbc.sql("""
                    SELECT id FROM customer WHERE phone_identity=? AND account_id IS NULL
                        AND CAST(LOWER(TRIM(name)) AS BINARY)=CAST(LOWER(TRIM(?)) AS BINARY)
                    ORDER BY id FOR UPDATE
                    """).params(number,name).query(Long.class).list();
            if (candidates.size() == 1) return candidates.getFirst();
            if (candidates.size() > 1) throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                    "Para distinguir las reservas, ingresa también tu correo electrónico.");
            var key = new org.springframework.jdbc.support.GeneratedKeyHolder();
            jdbc.sql("INSERT INTO customer(name,email,phone) VALUES (?,NULL,?)")
                    .params(name.strip(),"+"+number).update(key,"id");
            return key.getKey().longValue();
        }
        // A previously phone-only, unlinked customer may add a first email only when
        // the name and number identify exactly one record and the email is unclaimed.
        // Other email identities are never merged, even if their number is the same.
        String number = WhatsAppBookings.internationalNumber(phone);
        if (!number.isEmpty() && jdbc.sql("SELECT id FROM customer WHERE email_identity=CAST(? AS BINARY)")
                .param(identity).query(Long.class).optional().isEmpty()) {
            var matches = jdbc.sql("""
                    SELECT id, account_id, email FROM customer WHERE phone_identity=?
                        AND CAST(LOWER(TRIM(name)) AS BINARY)=CAST(LOWER(TRIM(?)) AS BINARY)
                    FOR UPDATE
                    """).params(number,name).query((rs,row)->new ContactCandidate(rs.getLong("id"),
                    rs.getObject("account_id",Long.class),rs.getString("email"))).list();
            if (matches.size()==1 && matches.getFirst().account()==null && normalize(matches.getFirst().email())==null) {
                long id=matches.getFirst().id();
                jdbc.sql("UPDATE customer SET name=?,email=?,phone=? WHERE id=?")
                        .params(name.strip(),identity,"+"+number,id).update();
                return id;
            }
        }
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
        lock(jdbc);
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
        lock(jdbc);
        try {
            var previous = jdbc.sql("SELECT id,phone FROM customer WHERE id=? FOR UPDATE").param(id)
                    .query((rs,row)->new CustomerContact(rs.getString("phone"))).optional()
                    .orElseThrow(()->new ResponseStatusException(HttpStatus.NOT_FOUND,"Customer not found"));
            jdbc.sql("UPDATE customer SET name=?,email=?,phone=? WHERE id=?")
                    .params(name.strip(),normalize(email),phone,id).update();
            // A trusted profile edit that changes/removes a number revokes future
            // appointment-specific WhatsApp permission; it never reroutes notifications.
            if (!WhatsAppBookings.internationalNumber(previous.phone()).equals(WhatsAppBookings.internationalNumber(phone))) {
                jdbc.sql("UPDATE appointment SET whatsapp_opt_in_phone=NULL WHERE customer_id=? AND status IN ('PENDING','CONFIRMED')")
                        .param(id).update();
            }
        } catch (DuplicateKeyException failure) { throw conflict(); }
    }

    private record CustomerContact(String phone) {}
    private record ContactCandidate(long id, Long account, String email) {}

    private static void lock(JdbcClient jdbc) {
        jdbc.sql("SELECT id FROM customer_identity_guard WHERE id=1 FOR UPDATE").query(Integer.class).single();
    }

    private static ResponseStatusException conflict() {
        return new ResponseStatusException(HttpStatus.CONFLICT, "Ya existe un cliente con ese correo electrónico en tu empresa. Busca y edita el registro existente.");
    }
}
