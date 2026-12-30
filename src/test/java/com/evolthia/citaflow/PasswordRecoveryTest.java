package com.evolthia.citaflow;

import java.time.*;
import java.util.List;
import java.util.concurrent.*;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.crypto.password.Pbkdf2PasswordEncoder;
import org.springframework.transaction.support.TransactionTemplate;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static com.evolthia.citaflow.LocalLoginController.Role.*;

class PasswordRecoveryTest {
    @Test void codeAndLinkHaveExpectedFormat() {
        var tokens = new java.util.HashSet<String>();
        var codes = new java.util.HashSet<String>();
        for (int i=0; i<100; i++) {
            String code = PasswordRecovery.newCode();
            String token = PasswordRecovery.newToken();
            assertTrue(code.matches("CitaFlow[1-9][0-9]{2}"));
            assertTrue(token.matches("[A-Za-z0-9_-]{43}"));
            assertTrue(tokens.add(token));
            codes.add(code);
        }
        assertTrue(codes.size()>50);
        assertTrue(PasswordRecovery.eligibleRole(COMPANY_ADMIN));
        assertTrue(PasswordRecovery.eligibleRole(EMPLOYEE));
        assertFalse(PasswordRecovery.eligibleRole(SUPER_ADMIN));
        assertFalse(PasswordRecovery.validNewPassword("CitaFlow364"));
        assertFalse(PasswordRecovery.validNewPassword("CitaFlow123456"));
        assertTrue(PasswordRecovery.validNewPassword("Strong-password-234!"));
        var msg = new PasswordRecovery.Delivery("admin@example.test", "alpha", "x".repeat(43), "CitaFlow364");
        assertTrue(PasswordRecovery.body(msg).contains("CitaFlow364"));
        assertTrue(PasswordRecovery.body(msg).contains("#reset-password="+"x".repeat(43)));
        assertFalse(msg.toString().contains("CitaFlow364"));
    }

    @Test void rateLimiterBoundsAddressAndGlobal() {
        var limit = new PasswordRecoveryController.Limit(2, 3);
        assertTrue(limit.allow("a", 0));
        assertTrue(limit.allow("a", 1));
        assertFalse(limit.allow("a", 1));
        assertTrue(limit.allow("b", 1));
        assertFalse(limit.allow("c", 1));
        assertTrue(limit.allow("a", TimeUnit.MINUTES.toNanos(1)));
    }

    @Test void controllerDoesNotReturnCredentialsOrAccountStatus() {
        var recovery = mock(PasswordRecovery.class);
        when(recovery.configured()).thenReturn(true);
        var controller = new PasswordRecoveryController(recovery);
        var request = new org.springframework.mock.web.MockHttpServletRequest();
        request.setRemoteAddr("127.0.0.1");
        var response = controller.request(new PasswordRecoveryController.Request("any@example.test", "alpha", COMPANY_ADMIN), request);
        assertEquals(202, response.getStatusCode().value());
        assertNull(response.getBody());
        assertEquals("no-store", response.getHeaders().getCacheControl());
        verify(recovery).request("any@example.test", "alpha", COMPANY_ADMIN);
    }

    @Test
    @EnabledIfEnvironmentVariable(named="CF_PASSWORD_MYSQL_URL", matches="jdbc:mysql:.*")
    void recoveryEndToEndInIsolatedMysql() throws Exception {
        var source = new DriverManagerDataSource(System.getenv("CF_PASSWORD_MYSQL_URL"),"root",
                System.getenv("CF_PASSWORD_MYSQL_PASSWORD"));
        var db=JdbcClient.create(source);
        assertEquals(0, db.sql("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE()").query(Integer.class).single(),
                "Use a fresh database, never an existing tenant");
        Flyway.configure().dataSource(source).locations("classpath:db/master").load().migrate();
        var tx=new TransactionTemplate(new DataSourceTransactionManager(source));
        var passwords=Pbkdf2PasswordEncoder.defaultsForSpringSecurity_v5_8();
        String original="Original-password-1!";
        String hash=passwords.encode(original);
        db.sql("INSERT INTO account(subject) VALUES ('admin'),('staff'),('other'),('super'),('disabled')").update();
        db.sql("UPDATE account SET enabled=FALSE WHERE subject='disabled'").update();
        db.sql("INSERT INTO local_credential SELECT id, CONCAT(subject,'@example.test'), subject, ?, subject='super' FROM account").param(hash).update();
        db.sql("""
                INSERT INTO company(slug,name,zone_id,currency,database_name,initial_admin_subject,status)
                VALUES ('alpha','Alpha','UTC','COP','tenant_alpha','admin','ACTIVE'),
                       ('beta','Beta','UTC','COP','tenant_beta','other','ACTIVE')
                """).update();
        db.sql("INSERT INTO membership VALUES (1,1,'COMPANY_ADMIN'),(1,2,'EMPLOYEE'),(2,3,'COMPANY_ADMIN'),(1,4,'COMPANY_ADMIN'),(1,5,'EMPLOYEE')").update();
        var sessions=new BrowserSessions(db,true);
        var mail=mock(AppointmentEmails.class);
        when(mail.configured()).thenReturn(true);
        Instant begin=Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        Clock clock=Clock.fixed(begin,ZoneOffset.UTC);
        var service=new PasswordRecovery(db,tx,passwords,sessions,mail,clock);
        try {
            assertTrue(service.prepare("notfound@example.test","alpha",COMPANY_ADMIN).isEmpty());
            assertTrue(service.prepare("admin@example.test","beta",COMPANY_ADMIN).isEmpty());
            assertTrue(service.prepare("admin@example.test","alpha",EMPLOYEE).isEmpty());
            assertTrue(service.prepare("super@example.test","alpha",COMPANY_ADMIN).isEmpty());
            assertTrue(service.prepare("super@example.test","alpha",SUPER_ADMIN).isEmpty());
            assertTrue(service.prepare("disabled@example.test","alpha",EMPLOYEE).isEmpty());

            String browserSession=sessions.create(1L,COMPANY_ADMIN,"alpha",begin.plus(Duration.ofHours(1)));
            String otherSession=sessions.create(3L,COMPANY_ADMIN,"beta",begin.plus(Duration.ofHours(1)));
            // Concurrent requests across two service instances must issue only one email code.
            var otherService=new PasswordRecovery(db,tx,passwords,sessions,mail,clock);
            PasswordRecovery.Delivery delivery;
            try (var pool=Executors.newFixedThreadPool(2)) {
                var start=new CountDownLatch(1);
                var job1=pool.submit(() -> {start.await();return service.prepare("ADMIN@example.test","alpha",COMPANY_ADMIN);});
                var job2=pool.submit(() -> {start.await();return otherService.prepare("admin@example.test","alpha",COMPANY_ADMIN);});
                start.countDown();
                var first=job1.get(10,TimeUnit.SECONDS);
                var second=job2.get(10,TimeUnit.SECONDS);
                assertNotEquals(first.isPresent(),second.isPresent());
                delivery=first.orElseGet(second::orElseThrow);
            } finally {otherService.close();}
            assertEquals("admin@example.test", delivery.email());
            assertTrue(passwords.matches(original, db.sql("SELECT password_hash FROM local_credential WHERE account_id=1").query(String.class).single()));
            assertTrue(sessions.isActive(BrowserSessions.id(browserSession)));
            assertFalse(service.complete("A".repeat(43),delivery.code(),"New-password-123!"));
            assertFalse(service.complete(delivery.token(),delivery.code(),"CitaFlow364"));
            assertTrue(service.complete(delivery.token(),delivery.code(),"New-password-123!"));
            assertFalse(service.complete(delivery.token(),delivery.code(),"Other-password-123!"));
            assertTrue(passwords.matches("New-password-123!",db.sql("SELECT password_hash FROM local_credential WHERE account_id=1").query(String.class).single()));
            assertFalse(sessions.isActive(BrowserSessions.id(browserSession)));
            assertTrue(sessions.isActive(BrowserSessions.id(otherSession)));
            assertTrue(passwords.matches(original,db.sql("SELECT password_hash FROM local_credential WHERE account_id=3").query(String.class).single()));

            var staff=service.prepare("staff@example.test","alpha",EMPLOYEE).orElseThrow();
            String wrong=staff.code().equals("CitaFlow100")?"CitaFlow101":"CitaFlow100";
            for (int i=0;i<5;i++) assertFalse(service.complete(staff.token(),wrong,"Staff-password-123!"));
            assertFalse(service.complete(staff.token(),staff.code(),"Staff-password-123!"));
            assertEquals(5,db.sql("SELECT attempts FROM password_recovery WHERE account_id=2").query(Integer.class).single());
            var later=new PasswordRecovery(db,tx,passwords,sessions,mail,Clock.offset(clock,Duration.ofMinutes(16)));
            try {
                var replacement=later.prepare("staff@example.test","alpha",EMPLOYEE).orElseThrow();
                assertFalse(later.complete(staff.token(),staff.code(),"Staff-password-123!"));
                var expired=new PasswordRecovery(db,tx,passwords,sessions,mail,Clock.offset(clock,Duration.ofMinutes(32)));
                try { assertFalse(expired.complete(replacement.token(),replacement.code(),"Staff-password-123!")); }
                finally { expired.close(); }
                assertTrue(later.complete(replacement.token(),replacement.code(),"Staff-password-123!"));
            } finally {later.close();}

            service.request("other@example.test","beta",COMPANY_ADMIN);
            verify(mail,timeout(5000)).sendPlatformNotice(eq("other@example.test"),eq("CitaFlow | Recuperación de contraseña"),contains("Código temporal: CitaFlow"));
        } finally {service.close();}
    }
}
