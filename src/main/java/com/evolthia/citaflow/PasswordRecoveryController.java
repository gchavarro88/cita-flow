package com.evolthia.citaflow;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

@RestController
@RequestMapping("/api/v1/auth/password-recovery")
@ConditionalOnProperty(name = "citaflow.auth.mode", havingValue = "local", matchIfMissing = true)
class PasswordRecoveryController {
    private final PasswordRecovery recovery;
    private final Limit requests = new Limit(8, 60);
    private final Limit confirms = new Limit(20, 100);

    PasswordRecoveryController(PasswordRecovery recovery) { this.recovery = recovery; }

    @PostMapping
    ResponseEntity<Void> request(@Valid @RequestBody Request input, HttpServletRequest request) {
        if (!recovery.configured()) return response(HttpStatus.SERVICE_UNAVAILABLE);
        if (!requests.allow(request.getRemoteAddr(), System.nanoTime())) return response(HttpStatus.TOO_MANY_REQUESTS);
        recovery.request(input.email(), input.company(), input.role());
        return response(HttpStatus.ACCEPTED);
    }

    @PostMapping("/confirm")
    ResponseEntity<Void> confirm(@Valid @RequestBody Confirmation input, HttpServletRequest request) {
        if (!confirms.allow(request.getRemoteAddr(), System.nanoTime())) return response(HttpStatus.TOO_MANY_REQUESTS);
        return response(recovery.complete(input.token(), input.code(), input.newPassword())
                ? HttpStatus.NO_CONTENT : HttpStatus.UNPROCESSABLE_ENTITY);
    }

    private static ResponseEntity<Void> response(HttpStatus status) {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).build();
    }

    record Request(@NotBlank @Email(regexp = ContactValidation.EMAIL) @Size(max=254) String email,
                   @NotBlank @Size(max=48) @Pattern(regexp="[a-z0-9]+(?:-[a-z0-9]+)*") String company,
                   @NotNull LocalLoginController.Role role) {}
    record Confirmation(@NotBlank @Pattern(regexp="[A-Za-z0-9_-]{43}") String token,
                        @NotBlank @Pattern(regexp="CitaFlow[0-9]{3}") String code,
                        @NotBlank @Size(min=12,max=128) String newPassword) {
        @Override public String toString() { return "Confirmation[redacted]"; }
    }

    /** Bounded, per-instance backstop. Database cooldown and attempts protect each account/link across instances. */
    static final class Limit {
        private final int perAddress, max;
        private long window = Long.MIN_VALUE;
        private int total;
        private final Map<String,Integer> counts = new HashMap<>();
        Limit(int perAddress, int max) { this.perAddress=perAddress; this.max=max; }
        synchronized boolean allow(String address, long nanos) {
            long minute = TimeUnit.NANOSECONDS.toMinutes(nanos);
            if (minute != window) { window=minute; total=0; counts.clear(); }
            if (total >= max || counts.getOrDefault(address,0) >= perAddress) return false;
            counts.merge(address,1,Integer::sum); total++;
            return true;
        }
    }
}
