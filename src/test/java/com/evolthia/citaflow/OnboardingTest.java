package com.evolthia.citaflow;

import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;
import static com.evolthia.citaflow.OnboardingController.Action.*;
import static com.evolthia.citaflow.OnboardingController.advance;
import static org.junit.jupiter.api.Assertions.*;

class OnboardingTest {
    @Test void onlyActualTenantAdmins() {
        var admin = java.util.List.of(PlatformController.Role.COMPANY_ADMIN);
        new PlatformController.Access(1L, admin).requireCompanyAdmin();
        assertThrows(ResponseStatusException.class, new PlatformController.Access(null, admin)::requireCompanyAdmin);
        assertThrows(ResponseStatusException.class, new PlatformController.Access(1L,
                java.util.List.of(PlatformController.Role.EMPLOYEE))::requireCompanyAdmin);
    }

    @Test void transitions() {
        assertEquals(1, advance(1, BACK, false));
        assertEquals(3, advance(3, PAUSE, false));
        assertEquals(5, advance(4, NEXT, false));
        assertThrows(ResponseStatusException.class, () -> advance(4, FINISH, true));
        assertThrows(ResponseStatusException.class, () -> advance(5, FINISH, false));
        assertEquals(5, advance(5, FINISH, true));
    }
}
