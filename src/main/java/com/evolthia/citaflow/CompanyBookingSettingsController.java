package com.evolthia.citaflow;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/v1/companies/{slug}/booking-notifications")
class CompanyBookingSettingsController {
    private final PlatformController platform;
    private final TenantRegistry registry;

    CompanyBookingSettingsController(PlatformController platform, TenantRegistry registry) {
        this.platform = platform;
        this.registry = registry;
    }

    @GetMapping
    View view(@PathVariable String slug, @AuthenticationPrincipal Jwt jwt) {
        var context = context(slug, jwt);
        var contact = contact(context.jdbc());
        return new View(contact.phone(), contact.optedIn());
    }

    @PutMapping
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void save(@PathVariable String slug, @AuthenticationPrincipal Jwt jwt, @Valid @RequestBody Input input) {
        var context = context(slug, jwt);
        var jdbc = context.jdbc();
        if (!Boolean.TRUE.equals(input.enabled())) {
            jdbc.sql("""
                    UPDATE company_profile SET booking_whatsapp_phone=NULL,
                      booking_whatsapp_opted_at=NULL, booking_whatsapp_account=NULL WHERE id=1
                    """).update();
            return;
        }
        var current = contact(jdbc);
        String expected = WhatsAppBookings.internationalNumber(input.phone());
        if (expected.isEmpty() || !expected.equals(current.phone()))
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Guarda primero el WhatsApp comercial y vuelve a autorizar.");
        // Bind authorization to the exact currently saved contact. Reject a concurrent edit rather than silently redirecting.
        int updated = jdbc.sql("""
                UPDATE company_profile SET booking_whatsapp_phone=?,
                  booking_whatsapp_opted_at=CURRENT_TIMESTAMP(6), booking_whatsapp_account=?
                WHERE id=1 AND contact_phone=?
                """).params(expected, context.account(), current.raw()).update();
        if (updated != 1) throw new ResponseStatusException(HttpStatus.CONFLICT, "El número comercial cambió.");
    }

    static Contact contact(JdbcClient jdbc) {
        return jdbc.sql("""
                SELECT contact_phone, booking_whatsapp_phone, booking_whatsapp_opted_at,
                       booking_whatsapp_account, visual_theme FROM company_profile WHERE id=1
                """).query((rs, row) -> {
                    var raw = rs.getString("contact_phone");
                    var phone = WhatsAppBookings.internationalNumber(raw);
                    var consent = rs.getString("booking_whatsapp_phone");
                    Long account = rs.getObject("booking_whatsapp_account", Long.class);
                    boolean optedIn = !phone.isEmpty() && phone.equals(consent) && account != null
                            && rs.getObject("booking_whatsapp_opted_at") != null;
                    return new Contact(raw, phone, optedIn, account, rs.getString("visual_theme"));
                }).optional().orElse(new Contact(null, "", false, null, null));
    }

    private Context context(String slug, Jwt jwt) {
        if (jwt == null || DemoAccess.SUBJECT.equals(jwt.getSubject()))
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        var company = platform.company(slug, true);
        var access = platform.access(company, jwt);
        access.requireCompanyAdmin();
        return new Context(access.account(), registry.database(company.database()).jdbc());
    }

    private record Context(long account, JdbcClient jdbc) {}
    record Contact(String raw, String phone, boolean optedIn, Long account, String theme) {}
    record View(String phone, boolean enabled) {}
    record Input(@NotNull Boolean enabled, String phone) {}
}
