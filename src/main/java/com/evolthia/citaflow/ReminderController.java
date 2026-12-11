package com.evolthia.citaflow;

import jakarta.validation.Valid;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/companies/{slug}/reminders")
class ReminderController {
    private final PlatformController platform;
    private final ScheduledReminders reminders;

    ReminderController(PlatformController platform, ScheduledReminders reminders) {
        this.platform = platform;
        this.reminders = reminders;
    }

    @GetMapping
    List<ScheduledReminders.View> list(@PathVariable String slug, @AuthenticationPrincipal Jwt jwt) {
        return reminders.list(company(slug, jwt));
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    Map<String, Long> schedule(@PathVariable String slug, @AuthenticationPrincipal Jwt jwt,
                               @Valid @RequestBody ScheduledReminders.Input input) {
        return Map.of("id", reminders.schedule(company(slug, jwt), input));
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void cancel(@PathVariable String slug, @PathVariable long id, @AuthenticationPrincipal Jwt jwt) {
        reminders.cancel(company(slug, jwt), id);
    }

    private PlatformController.Company company(String slug, Jwt jwt) {
        var company = platform.company(slug, true);
        platform.access(company, jwt).requireAdmin();
        return company;
    }
}
