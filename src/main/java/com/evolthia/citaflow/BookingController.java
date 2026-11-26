package com.evolthia.citaflow;

import com.evolthia.citaflow.BookingService.*;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import java.time.Instant;
import java.util.List;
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
    private final CatalogService catalog;

    BookingController(PlatformController platform, TenantRegistry registry, BookingService booking, CatalogService catalog) {
        this.platform = platform;
        this.registry = registry;
        this.booking = booking;
        this.catalog = catalog;
    }

    @GetMapping("/public/{slug}/services")
    PublicCatalog services(@PathVariable String slug) {
        var company = platform.company(slug, true);
        var services = catalog.services(company.database());
        return new PublicCatalog(company.currency(), company.zone(), services);
    }

    @GetMapping("/public/{slug}/availability")
    List<Long> availability(@PathVariable String slug, @RequestParam long serviceId, @RequestParam Instant start) {
        var company = platform.company(slug, true);
        return booking.available(registry.database(company.database()).jdbc(), company, serviceId, start);
    }

    @PostMapping("/public/{slug}/appointments")
    @ResponseStatus(HttpStatus.CREATED)
    Reservation guestBooking(@PathVariable String slug, @Valid @RequestBody GuestBooking request) {
        if (request.booking().customerId() != null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Guest booking cannot specify a customer ID");
        }
        var company = platform.company(slug, true);
        return booking.book(company, null, request.guest(), request.booking());
    }

    @PostMapping("/public/{slug}/appointments/{id}/manage")
    Appointment guestManage(@PathVariable String slug, @PathVariable long id, @Valid @RequestBody Change request) {
        var company = platform.company(slug, true);
        return booking.manage(registry.database(company.database()), company, id, null, request);
    }

    @GetMapping("/companies/{slug}/appointments")
    List<Appointment> appointments(@PathVariable String slug, @AuthenticationPrincipal Jwt jwt) {
        var company = platform.company(slug, true);
        var access = platform.access(company, jwt);
        return booking.list(registry.database(company.database()).jdbc(), access);
    }

    @PostMapping("/companies/{slug}/appointments")
    @ResponseStatus(HttpStatus.CREATED)
    Appointment book(@PathVariable String slug, @AuthenticationPrincipal Jwt jwt, @Valid @RequestBody Booking request) {
        var company = platform.company(slug, true);
        var access = platform.access(company, jwt);
        return booking.book(company, access, null, request).appointment();
    }

    @PostMapping("/companies/{slug}/appointments/{id}/manage")
    Appointment manage(@PathVariable String slug, @PathVariable long id, @AuthenticationPrincipal Jwt jwt,
                       @Valid @RequestBody Change request) {
        var company = platform.company(slug, true);
        var access = platform.access(company, jwt);
        return booking.manage(registry.database(company.database()), company, id, access, request);
    }

    record PublicCatalog(String currency, String timeZone, List<CatalogService.ServiceView> services) {}

    record GuestBooking(@NotNull @Valid Guest guest, @NotNull @Valid Booking booking) {}
}
