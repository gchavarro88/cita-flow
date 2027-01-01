package com.evolthia.citaflow;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.net.URI;
import java.sql.Types;
import java.util.Base64;
import java.util.Locale;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.server.ResponseStatusException;

final class CompanyProfile {
    private CompanyProfile() {}

    record Theme(String style) {
        private static final java.util.Set<String> ALLOWED = java.util.Set.of(
                "original", "veterinary", "nails", "beauty", "massage", "tattoo", "clinic", "legal", "executive", "classic");

        void validate() {
            if (style == null || !ALLOWED.contains(style)) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Estilo de empresa inválido.");
            }
        }
    }

    static Theme theme(JdbcClient jdbc) {
        return new Theme(jdbc.sql("SELECT visual_theme FROM company_profile WHERE id = 1")
                .query(String.class).optional().orElse("original"));
    }

    static void saveTheme(JdbcClient jdbc, Theme theme) {
        theme.validate();
        jdbc.sql("""
                INSERT INTO company_profile (id, visual_theme) VALUES (1, :style)
                ON DUPLICATE KEY UPDATE visual_theme = :style
                """).param("style", theme.style()).update();
    }

    static View get(JdbcClient jdbc) {
        var details = details(jdbc);
        var logo = details.logo();
        return new View(details.email(), details.phone(), details.address(),
                logo == null ? null : "data:" + logo.type() + ";base64," + Base64.getEncoder().encodeToString(logo.data()),
                details.instagramUrl(), details.facebookUrl(), details.tiktokUrl());
    }

    static Details details(JdbcClient jdbc) {
        return jdbc.sql("""
                SELECT contact_email, contact_phone, address, logo_type, logo_data, instagram_url, facebook_url, tiktok_url
                FROM company_profile WHERE id = 1
                """)
                .query((rs, row) -> {
                    byte[] data = rs.getBytes("logo_data");
                    return new Details(rs.getString("contact_email"), rs.getString("contact_phone"),
                            rs.getString("address"), data == null ? null : new Logo(rs.getString("logo_type"), data),
                            rs.getString("instagram_url"), rs.getString("facebook_url"), rs.getString("tiktok_url"));
                }).optional().orElse(new Details(null, null, null, null, null, null, null));
    }

    record Details(String email, String phone, String address, Logo logo,
                   String instagramUrl, String facebookUrl, String tiktokUrl) {}

    record Logo(String type, byte[] data) {}

    static void save(JdbcClient jdbc, Input input) {
        String instagram = socialLink(input.instagramUrl(), "instagram.com", "Instagram");
        String facebook = socialLink(input.facebookUrl(), "facebook.com", "Facebook");
        String tiktok = socialLink(input.tiktokUrl(), "tiktok.com", "TikTok");
        var logo = input.logo() == null ? null : AppointmentEmailTemplates.decodeImage(input.logo(), null);
        boolean replaceLogo = logo != null || input.removeLogo();
        jdbc.sql("""
                INSERT INTO company_profile (id, contact_email, contact_phone, address, logo_type, logo_data,
                    instagram_url, facebook_url, tiktok_url)
                VALUES (1, :email, :phone, :address, :logoType, :logoData,
                    NULLIF(:instagram, ''), NULLIF(:facebook, ''), NULLIF(:tiktok, ''))
                ON DUPLICATE KEY UPDATE
                    booking_whatsapp_phone = IF(contact_phone <=> :phone, booking_whatsapp_phone, NULL),
                    booking_whatsapp_opted_at = IF(contact_phone <=> :phone, booking_whatsapp_opted_at, NULL),
                    booking_whatsapp_account = IF(contact_phone <=> :phone, booking_whatsapp_account, NULL),
                    contact_email = :email, contact_phone = :phone, address = :address,
                    logo_type = IF(:replaceLogo, :logoType, logo_type), logo_data = IF(:replaceLogo, :logoData, logo_data),
                    instagram_url = IF(:instagram IS NULL, instagram_url, NULLIF(:instagram, '')),
                    facebook_url = IF(:facebook IS NULL, facebook_url, NULLIF(:facebook, '')),
                    tiktok_url = IF(:tiktok IS NULL, tiktok_url, NULLIF(:tiktok, ''))
                """)
                .param("email", input.email()).param("phone", input.phone()).param("address", input.address())
                .param("logoType", logo == null ? null : logo.type(), Types.VARCHAR)
                .param("logoData", logo == null ? null : logo.data(), Types.LONGVARBINARY)
                .param("replaceLogo", replaceLogo)
                .param("instagram", instagram, Types.VARCHAR).param("facebook", facebook, Types.VARCHAR)
                .param("tiktok", tiktok, Types.VARCHAR).update();
    }

    private static String socialLink(String value, String domain, String name) {
        if (value == null || value.isBlank()) return value == null ? null : "";
        String link = value.strip();
        try {
            var uri = URI.create(link);
            String host = uri.getHost();
            if (host != null && "https".equalsIgnoreCase(uri.getScheme()) && uri.getRawUserInfo() == null
                    && (uri.getPort() == -1 || uri.getPort() == 443) && uri.getPath() != null
                    && !uri.getPath().replace("/", "").isBlank()) {
                host = host.toLowerCase(Locale.ROOT);
                if (host.equals(domain) || host.endsWith("." + domain)) return link;
            }
        } catch (IllegalArgumentException ignored) {
            // Return the same validation error for invalid syntax and an invalid destination.
        }
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Ingresa un enlace HTTPS válido de " + name + ".");
    }

    record View(String email, String phone, String address, String logoUrl,
                String instagramUrl, String facebookUrl, String tiktokUrl) {}
    record Input(@Email(regexp = ContactValidation.EMAIL) @Size(max = 254) String email,
                 @Pattern(regexp = ContactValidation.PHONE) String phone, @Size(max = 255) String address,
                 @Size(max = 699052) String logo, boolean removeLogo,
                 @Size(max = 2048) String instagramUrl, @Size(max = 2048) String facebookUrl,
                 @Size(max = 2048) String tiktokUrl) {}
}
