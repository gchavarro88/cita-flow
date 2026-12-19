package com.evolthia.citaflow;

import jakarta.validation.Valid;
import com.evolthia.citaflow.PlatformController.Access;
import com.evolthia.citaflow.PlatformController.Company;
import com.evolthia.citaflow.PlatformController.Role;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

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
        Company company = platform.company(slug, true);
        return reminders.list(company, staff(company, jwt));
    }

    @GetMapping("/channels")
    ScheduledReminders.Channels channels(@PathVariable String slug, @AuthenticationPrincipal Jwt jwt) {
        staff(platform.company(slug, true), jwt);
        return reminders.channels();
    }

    @ExceptionHandler(ResponseStatusException.class)
    ProblemDetail reminderError(ResponseStatusException failure) {
        return failure.getBody();
    }

    @GetMapping("/templates")
    List<AppointmentEmailTemplates.View> templates(@PathVariable String slug, @AuthenticationPrincipal Jwt jwt) {
        Company company = platform.company(slug, true);
        staff(company, jwt);
        return reminders.templates(company);
    }

    @GetMapping("/templates/{event}/images")
    List<AppointmentEmailTemplates.PreviewImage> images(@PathVariable String slug,
            @PathVariable AppointmentEmails.Event event, @AuthenticationPrincipal Jwt jwt) {
        Company company = platform.company(slug, true);
        staff(company, jwt);
        return reminders.images(company, event);
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    Map<String, Long> schedule(@PathVariable String slug, @AuthenticationPrincipal Jwt jwt,
                               @Valid @RequestBody ScheduledReminders.Input input) {
        Company company = platform.company(slug, true);
        return Map.of("id", reminders.schedule(company, staff(company, jwt), input));
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void cancel(@PathVariable String slug, @PathVariable long id, @AuthenticationPrincipal Jwt jwt) {
        Company company = platform.company(slug, true);
        reminders.cancel(company, staff(company, jwt), id);
    }

    private Access staff(Company company, Jwt jwt) {
        Access access = platform.access(company, jwt);
        if (!access.admin() && !access.roles().contains(Role.EMPLOYEE)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        return access;
    }
}
