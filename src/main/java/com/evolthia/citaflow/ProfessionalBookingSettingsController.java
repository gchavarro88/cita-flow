package com.evolthia.citaflow;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/v1/companies/{slug}/employees/me/booking-notifications")
class ProfessionalBookingSettingsController {
    private final PlatformController platform;
    private final TenantRegistry registry;

    ProfessionalBookingSettingsController(PlatformController platform, TenantRegistry registry) {
        this.platform = platform;
        this.registry = registry;
    }

    @GetMapping
    View view(@PathVariable String slug, @AuthenticationPrincipal Jwt jwt) {
        var context = context(slug, jwt);
        return context.jdbc().sql("""
                SELECT booking_whatsapp, booking_whatsapp_opted_at
                FROM employee WHERE account_id=? AND active=TRUE
                """).param(context.account()).query((rs, row) -> new View(true,
                    rs.getObject("booking_whatsapp_opted_at") == null ? null : rs.getString("booking_whatsapp"),
                    rs.getObject("booking_whatsapp_opted_at") == null ? rs.getString("booking_whatsapp") : null))
                .optional().orElse(new View(false, null, null));
    }

    @PutMapping
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void save(@PathVariable String slug, @AuthenticationPrincipal Jwt jwt, @Valid @RequestBody Input input) {
        var context = context(slug, jwt);
        String phone = WhatsAppBookings.internationalNumber(input.phone());
        // Saving the number is the professional's explicit one-time channel opt-in. Null revokes it.
        if (input.phone() != null && phone.isEmpty()) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        int updated = input.phone() == null
                ? context.jdbc().sql("""
                    UPDATE employee SET booking_whatsapp=NULL, booking_whatsapp_opted_at=NULL
                    WHERE account_id=? AND active=TRUE
                    """).param(context.account()).update()
                : context.jdbc().sql("""
                    UPDATE employee SET booking_whatsapp=?, booking_whatsapp_opted_at=CURRENT_TIMESTAMP(6)
                    WHERE account_id=? AND active=TRUE
                    """).params(phone, context.account()).update();
        // A no-op update can be reported as zero by some drivers; don't grant access for an unrelated account.
        if (updated == 0 && !view(slug, jwt).eligible()) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
    }

    private Context context(String slug, Jwt jwt) {
        if (jwt == null || DemoAccess.SUBJECT.equals(jwt.getSubject())) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        var company = platform.company(slug, true);
        var access = platform.access(company, jwt);
        if (access.account() == null || (!access.admin() && !access.roles().contains(PlatformController.Role.EMPLOYEE)))
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        return new Context(access.account(), registry.database(company.database()).jdbc());
    }

    private record Context(long account, org.springframework.jdbc.core.simple.JdbcClient jdbc) {}
    record View(boolean eligible, String phone, String suggestedPhone) {}
    record Input(@Pattern(regexp="\\+?[1-9][0-9]{6,14}") String phone) {}
}
