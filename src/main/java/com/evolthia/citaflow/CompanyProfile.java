package com.evolthia.citaflow;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.sql.Types;
import java.util.Base64;
import org.springframework.jdbc.core.simple.JdbcClient;

final class CompanyProfile {
    private CompanyProfile() {}

    static View get(JdbcClient jdbc) {
        var details = details(jdbc);
        var logo = details.logo();
        return new View(details.email(), details.phone(), details.address(),
                logo == null ? null : "data:" + logo.type() + ";base64," + Base64.getEncoder().encodeToString(logo.data()));
    }

    static Details details(JdbcClient jdbc) {
        return jdbc.sql("SELECT contact_email, contact_phone, address, logo_type, logo_data FROM company_profile WHERE id = 1")
                .query((rs, row) -> {
                    byte[] data = rs.getBytes("logo_data");
                    return new Details(rs.getString("contact_email"), rs.getString("contact_phone"),
                            rs.getString("address"), data == null ? null : new Logo(rs.getString("logo_type"), data));
                }).optional().orElse(new Details(null, null, null, null));
    }

    record Details(String email, String phone, String address, Logo logo) {}

    record Logo(String type, byte[] data) {}

    static void save(JdbcClient jdbc, Input input) {
        var logo = input.logo() == null ? null : AppointmentEmailTemplates.decodeImage(input.logo(), null);
        boolean replaceLogo = logo != null || input.removeLogo();
        jdbc.sql("""
                INSERT INTO company_profile (id, contact_email, contact_phone, address, logo_type, logo_data)
                VALUES (1, ?, ?, ?, ?, ?)
                ON DUPLICATE KEY UPDATE contact_email = ?, contact_phone = ?, address = ?,
                logo_type = IF(?, ?, logo_type), logo_data = IF(?, ?, logo_data)
                """)
                .param(1, input.email()).param(2, input.phone()).param(3, input.address())
                .param(4, logo == null ? null : logo.type(), Types.VARCHAR)
                .param(5, logo == null ? null : logo.data(), Types.LONGVARBINARY)
                .param(6, input.email()).param(7, input.phone()).param(8, input.address())
                .param(9, replaceLogo).param(10, logo == null ? null : logo.type(), Types.VARCHAR)
                .param(11, replaceLogo).param(12, logo == null ? null : logo.data(), Types.LONGVARBINARY).update();
    }

    record View(String email, String phone, String address, String logoUrl) {}
    record Input(@Email(regexp = ContactValidation.EMAIL) @Size(max = 254) String email,
                 @Pattern(regexp = ContactValidation.PHONE) String phone, @Size(max = 255) String address,
                 @Size(max = 699052) String logo, boolean removeLogo) {}
}
