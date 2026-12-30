package com.evolthia.citaflow;

import java.time.Instant;
import java.time.LocalDate;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1")
class RetentionController {
    private final PlatformController platform;
    private final TenantPersistence persistence;
    RetentionController(PlatformController platform, TenantPersistence persistence) {
        this.platform = platform;
        this.persistence = persistence;
    }
    @GetMapping("/companies/{slug}/retention/report")
    ReportingInsights.Retention report(@PathVariable String slug, @AuthenticationPrincipal Jwt jwt,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(required = false) Long employeeId, @RequestParam(required = false) Long serviceId) {
        var company = platform.company(slug, true);
        var access = platform.access(company, jwt);
        access.requireAdmin();
        return persistence.read(company.database(), () -> ReportingInsights.retention(persistence.jdbc(), company, access,
                from, to, employeeId, serviceId, Instant.now()));
    }
}
