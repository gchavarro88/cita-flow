package com.evolthia.citaflow;

import java.util.List;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.security.oauth2.jwt.Jwt;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;
import static com.evolthia.citaflow.PlatformController.Role.*;
import static org.junit.jupiter.api.Assertions.*;

class CompanyThemeTest {
    @Test void onlyTenantAdminsCanWrite() {
        new PlatformController.Access(1L, List.of(COMPANY_ADMIN)).requireCompanyAdmin();
        for (var access : List.of(new PlatformController.Access(null, List.of(COMPANY_ADMIN)),
                new PlatformController.Access(2L, List.of(EMPLOYEE)),
                new PlatformController.Access(3L, List.of(CUSTOMER)))) {
            assertEquals(403, assertThrows(ResponseStatusException.class, access::requireCompanyAdmin)
                    .getStatusCode().value());
        }
    }

    @Test void validatesStyleBeforeWriting() {
        for (String style : "original veterinary nails beauty massage tattoo clinic legal executive classic".split(" "))
            new CompanyProfile.Theme(style).validate();
        for (String style : new String[]{null, "", "dark", "original "})
            assertEquals(400, assertThrows(ResponseStatusException.class,
                    () -> CompanyProfile.saveTheme(null, new CompanyProfile.Theme(style))).getStatusCode().value());
    }

    @Test void rejectsAnotherCompanyEvenForAdmin() {
        var platform = new PlatformController(null, null, null, null, null, "", null, null, "local");
        var company = new PlatformController.Company(2L, "beta", "Beta", "UTC", "USD", "tenant_beta", true);
        var jwt = Jwt.withTokenValue("fake").header("alg", "none")
                .claim("iss", LocalTokenConfiguration.ISSUER).claim("company", "alpha")
                .claim("role", "COMPANY_ADMIN").subject("admin").build();
        assertEquals(403, assertThrows(ResponseStatusException.class,
                () -> platform.access(company, jwt)).getStatusCode().value());
    }

    @Test void migratesExistingProfileAndIsolatesEmptyTenant() {
        try (var first = tenant(); var second = tenant()) {
            var alpha = JdbcClient.create(first);
            var beta = JdbcClient.create(second);
            alpha.sql("INSERT INTO company_profile (id, address) VALUES (1, 'Demo')").update();
            var migration = new ResourceDatabasePopulator(
                    new ClassPathResource("db/tenant/V13__company_theme.sql"));
            migration.execute(first);
            migration.execute(second);
            assertEquals("original", CompanyProfile.theme(alpha).style());
            assertEquals("original", CompanyProfile.theme(beta).style());
            CompanyProfile.saveTheme(alpha, new CompanyProfile.Theme("beauty"));
            CompanyProfile.saveTheme(beta, new CompanyProfile.Theme("clinic"));
            assertEquals("beauty", CompanyProfile.theme(alpha).style());
            assertEquals("clinic", CompanyProfile.theme(beta).style());
            CompanyProfile.saveTheme(alpha, new CompanyProfile.Theme("classic"));
            assertEquals("classic", CompanyProfile.theme(alpha).style());
            assertEquals("clinic", CompanyProfile.theme(beta).style());
            assertEquals("Demo", alpha.sql("SELECT address FROM company_profile").query(String.class).single());
        }
    }

    private SingleConnectionDataSource tenant() {
        var db = new SingleConnectionDataSource("jdbc:h2:mem:;MODE=MySQL", true);
        new ResourceDatabasePopulator(new ClassPathResource("db/tenant/V8__company_profile.sql")).execute(db);
        return db;
    }
}
