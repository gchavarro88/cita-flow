package com.evolthia.citaflow;

import com.evolthia.citaflow.BookingService.*;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/v1")
class BookingController {
    private final PlatformController platform;
    private final TenantRegistry registry;
    private final BookingService booking;
    private final DemoAccess demo;
    private final CatalogService catalog;

    BookingController(PlatformController platform, TenantRegistry registry, BookingService booking, CatalogService catalog, DemoAccess demo) {
        this.demo = demo;
        this.platform = platform;
        this.registry = registry;
        this.booking = booking;
        this.catalog = catalog;
    }

    @GetMapping("/public/{slug}/theme")
    CompanyProfile.Theme theme(@PathVariable String slug) {
        var company = platform.company(slug, true);
        return CompanyProfile.theme(registry.database(company.database()).jdbc());
    }

    @GetMapping("/public/{slug}/services")
    PublicCatalog services(@PathVariable String slug) {
        var company = platform.company(slug, true);
        var services = catalog.services(company.database());
        var jdbc = registry.database(company.database()).jdbc();
        return new PublicCatalog(company.name(), company.currency(), company.zone(), services,
                CompanyProfile.get(jdbc), AppointmentReviews.summary(jdbc), demo.enabled);
    }

    @GetMapping("/public/{slug}/reviews")
    AppointmentReviews.Page reviews(@PathVariable String slug, @RequestParam(defaultValue = "0") int page) {
        if (page < 0) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        var company = platform.company(slug, true);
        return AppointmentReviews.list(registry.database(company.database()).jdbc(), company, page);
    }

    @PostMapping("/public/{slug}/reviews/invitation")
    AppointmentReviews.Invitation reviewInvitation(@PathVariable String slug, @Valid @RequestBody ReviewToken request) {
        var company = platform.company(slug, true);
        return AppointmentReviews.invitation(registry.database(company.database()).jdbc(), company, request.token());
    }

    @PostMapping("/public/{slug}/reviews")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void publishReview(@PathVariable String slug, @Valid @RequestBody ReviewSubmission request) {
        var company = platform.company(slug, true);
        AppointmentReviews.publish(registry.database(company.database()).jdbc(), request.token(),
                request.rating(), request.comment());
    }

    @GetMapping("/public/{slug}/availability")
    List<Long> availability(@PathVariable String slug, @RequestParam long serviceId, @RequestParam Instant start) {
        var company = platform.company(slug, true);
        return booking.available(registry.database(company.database()).jdbc(), company, serviceId, start);
    }

    @GetMapping("/public/{slug}/professionals")
    List<Professional> professionals(@PathVariable String slug, @RequestParam long serviceId) {
        var company = platform.company(slug, true);
        return registry.database(company.database()).jdbc().sql("""
                SELECT e.id, e.name, e.specialization FROM employee e
                JOIN employee_service es ON es.employee_id = e.id
                WHERE e.active AND es.service_id = ? ORDER BY e.name, e.id
                """).param(serviceId).query((rs, row) ->
                new Professional(rs.getLong("id"), rs.getString("name"), rs.getString("specialization"))).list();
    }

    @GetMapping("/public/{slug}/slots")
    List<Slot> slots(@PathVariable String slug, @RequestParam long serviceId,
                     @RequestParam long employeeId,
                     @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
        var company = platform.company(slug, true);
        return booking.slots(registry.database(company.database()).jdbc(), company, serviceId, employeeId, date);
    }

    record Professional(long id, String name, String specialization) {}

    @PostMapping(value="/auth/demo/reserve", consumes="application/json")
    @ResponseStatus(HttpStatus.CREATED)
    Reservation demoReservation(jakarta.servlet.http.HttpServletRequest http, @Valid @RequestBody GuestBooking request) {
        demo.requirePublicOrigin(http);
        return guestBooking(DemoAccess.SLUG, request);
    }

    @PostMapping("/public/{slug}/appointments")
    @ResponseStatus(HttpStatus.CREATED)
    Reservation guestBooking(@PathVariable String slug, @Valid @RequestBody GuestBooking request) {
        if (request.booking().customerId() != null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Guest booking cannot specify a customer ID");
        }
        var company = platform.company(slug, true);
        if (demo.enabled && request.booking().price() != null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        return booking.book(company, null, demo.fictitiousGuest(slug, request.guest()), request.booking());
    }

    @PostMapping("/public/{slug}/appointments/manage")
    Appointment guestManageByCode(@PathVariable String slug, @Valid @RequestBody Change request) {
        var company = platform.company(slug, true);
        return publicAppointment(booking.manageByCode(registry.database(company.database()), company, request));
    }

    @PostMapping("/public/{slug}/appointments/{id}/manage")
    Appointment guestManage(@PathVariable String slug, @PathVariable long id, @Valid @RequestBody Change request) {
        var company = platform.company(slug, true);
        return publicAppointment(booking.manage(registry.database(company.database()), company, id, null, request));
    }

    @PostMapping("/public/{slug}/appointments/{id}/slots")
    List<Slot> guestSlots(@PathVariable String slug, @PathVariable long id, @Valid @RequestBody SlotQuery query) {
        var company = platform.company(slug, true);
        return booking.rescheduleSlots(registry.database(company.database()).jdbc(), company, id, null,
                query.email(), query.token(), query.date(), null, null);
    }

    @PostMapping("/companies/{slug}/appointments/{id}/slots")
    List<Slot> staffSlots(@PathVariable String slug, @PathVariable long id, @AuthenticationPrincipal Jwt jwt,
                          @Valid @RequestBody SlotQuery query) {
        var company = platform.company(slug, true);
        var access = platform.access(company, jwt);
        access.requireAdmin();
        return booking.rescheduleSlots(registry.database(company.database()).jdbc(), company, id, access,
                null, null, query.date(), query.serviceId(), query.employeeId());
    }

    record SlotQuery(@NotNull LocalDate date, @jakarta.validation.constraints.Email String email,
                     Long serviceId, Long employeeId, @jakarta.validation.constraints.Size(max=128) String token) {}

    @GetMapping("/companies/{slug}/appointments")
    List<Appointment> appointments(@PathVariable String slug, @AuthenticationPrincipal Jwt jwt,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        var company = platform.company(slug, true);
        var access = platform.access(company, jwt);
        var jdbc = registry.database(company.database()).jdbc();
        return from == null && to == null ? booking.list(jdbc, access) : booking.list(jdbc, company, access, from, to);
    }

    @GetMapping("/companies/{slug}/booking-professionals")
    List<StaffProfessional> bookingProfessionals(@PathVariable String slug, @AuthenticationPrincipal Jwt jwt) {
        var company = platform.company(slug, true);
        var access = platform.access(company, jwt);
        var jdbc = registry.database(company.database()).jdbc();
        BookingService.requireEmployeeRecord(jdbc, access);
        return jdbc.sql("""
                SELECT id, name, specialization, active, account_id = ? AS owned
                FROM employee ORDER BY name, id
                """).param(access.account()).query((rs, row) -> new StaffProfessional(
                rs.getLong("id"), rs.getString("name"), rs.getString("specialization"),
                rs.getBoolean("active"), rs.getBoolean("owned"))).list();
    }

    record StaffProfessional(long id, String name, String specialization, boolean active, boolean owned) {}

    @GetMapping("/companies/{slug}/appointments/report")
    AppointmentReport report(@PathVariable String slug, @AuthenticationPrincipal Jwt jwt,
                             @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
                             @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
                             @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "20") int size,
                             @RequestParam(required = false) Long employeeId, @RequestParam(required = false) Long serviceId) {
        var company = platform.company(slug, true);
        return booking.report(company, platform.access(company, jwt), from, to, page, size, employeeId, serviceId);
    }

    @PostMapping("/companies/{slug}/appointments")
    @ResponseStatus(HttpStatus.CREATED)
    Appointment book(@PathVariable String slug, @AuthenticationPrincipal Jwt jwt, @Valid @RequestBody Booking request) {
        var company = platform.company(slug, true);
        var access = platform.access(company, jwt);
        return booking.book(company, access, null, request).appointment();
    }

    @PutMapping("/companies/{slug}/appointments/{id}")
    Appointment edit(@PathVariable String slug, @PathVariable long id, @AuthenticationPrincipal Jwt jwt,
                     @Valid @RequestBody Edit request) {
        var company = platform.company(slug, true);
        var access = platform.access(company, jwt);
        return booking.edit(registry.database(company.database()), company, id, access, request);
    }

    @PatchMapping("/companies/{slug}/appointments/{id}/status")
    Appointment changeStatus(@PathVariable String slug, @PathVariable long id, @AuthenticationPrincipal Jwt jwt,
                             @Valid @RequestBody StatusChange request) {
        var company = platform.company(slug, true);
        var access = platform.access(company, jwt);
        return booking.changeState(registry.database(company.database()), company, id, access, request.state());
    }

    @PostMapping("/companies/{slug}/appointments/{id}/manage")
    Appointment manage(@PathVariable String slug, @PathVariable long id, @AuthenticationPrincipal Jwt jwt,
                       @Valid @RequestBody Change request) {
        var company = platform.company(slug, true);
        var access = platform.access(company, jwt);
        return booking.manage(registry.database(company.database()), company, id, access, request);
    }

    private static Appointment publicAppointment(Appointment appointment) {
        // A guest may manage their reservation, never a tenant's customer profile identifier.
        return new Appointment(appointment.id(),0,appointment.employeeId(),appointment.serviceId(),appointment.start(),
                appointment.end(),appointment.price(),appointment.state(),appointment.serviceName(),appointment.serviceCategory(),
                appointment.customerName(),appointment.employeeName());
    }

    @ExceptionHandler(ResponseStatusException.class)
    org.springframework.http.ProblemDetail bookingError(ResponseStatusException failure) { return failure.getBody(); }

    @ExceptionHandler(org.springframework.web.bind.MethodArgumentNotValidException.class)
    org.springframework.http.ProblemDetail invalidBooking() {
        return org.springframework.http.ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST,
                "Revisa los datos de tu reserva. El nombre y un correo o número de WhatsApp válido son necesarios.");
    }

    record PublicCatalog(String companyName, String currency, String timeZone, List<CatalogService.ServiceView> services,
                         CompanyProfile.View profile, AppointmentReviews.Summary reviewSummary, boolean demo) {}

    record ReviewToken(@NotBlank @Pattern(regexp = AppointmentReviews.TOKEN_PATTERN) String token) {}

    record ReviewSubmission(@NotBlank @Pattern(regexp = AppointmentReviews.TOKEN_PATTERN) String token,
                            @NotNull @Min(1) @Max(5) Integer rating, @Size(max = 1000) String comment) {}

    record StatusChange(@NotNull State state) {}

    record GuestBooking(@NotNull @Valid Guest guest, @NotNull @Valid Booking booking) {}
}
