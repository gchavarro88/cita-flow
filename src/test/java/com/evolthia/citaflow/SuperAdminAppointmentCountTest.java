package com.evolthia.citaflow;

import com.evolthia.citaflow.persistence.master.CompanyEntity;
import com.evolthia.citaflow.persistence.master.CompanyRepository;
import java.sql.DriverManager;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class SuperAdminAppointmentCountTest {
    private final CompanyRepository companies = mock(CompanyRepository.class);
    private final TenantRegistry registry = mock(TenantRegistry.class);
    private final PlatformController controller = new PlatformController(null, registry, null,
            companies, null, "platform-admin", null, null, "external");

    private Jwt token(String subject) {
        return Jwt.withTokenValue("token").header("alg", "none").subject(subject).build();
    }

    @Test void onlySuperAdminCanReadCountsAndCompanyResolvesToOwnDatabase() {
        assertEquals(403, assertThrows(ResponseStatusException.class,
                () -> controller.appointmentCount("alpha", token("employee"))).getStatusCode().value());
        verifyNoInteractions(companies, registry);
        var alpha = mock(CompanyEntity.class);
        when(alpha.slug()).thenReturn("alpha");
        when(alpha.database()).thenReturn("citaflow_tenant_alpha");
        when(alpha.status()).thenReturn("ACTIVE");
        var beta = mock(CompanyEntity.class);
        when(beta.slug()).thenReturn("beta");
        when(beta.database()).thenReturn("citaflow_tenant_beta");
        when(beta.status()).thenReturn("INACTIVE");
        when(companies.findBySlug("alpha")).thenReturn(Optional.of(alpha));
        when(companies.findBySlug("beta")).thenReturn(Optional.of(beta));
        when(registry.appointmentCount("citaflow_tenant_alpha")).thenReturn(3L);
        when(registry.appointmentCount("citaflow_tenant_beta")).thenReturn(0L);
        assertEquals(3, controller.appointmentCount("alpha", token("platform-admin")).count());
        assertEquals(0, controller.appointmentCount("beta", token("platform-admin")).count());
        assertEquals(404, assertThrows(ResponseStatusException.class,
                () -> controller.appointmentCount("unknown", token("platform-admin"))).getStatusCode().value());
        verify(registry).appointmentCount("citaflow_tenant_alpha");
        verify(registry).appointmentCount("citaflow_tenant_beta");
        verifyNoMoreInteractions(registry);
    }

    @Test void countsEveryRegisteredAppointmentExactlyOnceAndSeparatesDatabases() throws Exception {
        try (var alpha = DriverManager.getConnection("jdbc:h2:mem:count_alpha;MODE=MySQL");
             var beta = DriverManager.getConnection("jdbc:h2:mem:count_beta;MODE=MySQL");
             var a = alpha.createStatement(); var b = beta.createStatement()) {
            a.execute("CREATE TABLE appointment(id BIGINT PRIMARY KEY, status VARCHAR(20))");
            b.execute("CREATE TABLE appointment(id BIGINT PRIMARY KEY, status VARCHAR(20))");
            a.execute("INSERT INTO appointment VALUES (1,'PENDING'),(2,'CONFIRMED'),(3,'COMPLETED'),(4,'CANCELLED'),(5,'NO_SHOW')");
            assertEquals(5, TenantRegistry.countAppointments(alpha));
            assertEquals(0, TenantRegistry.countAppointments(beta));
            b.execute("INSERT INTO appointment VALUES (1,'CONFIRMED')");
            assertEquals(1, TenantRegistry.countAppointments(beta));
            assertEquals(5, TenantRegistry.countAppointments(alpha));
        }
    }
}
