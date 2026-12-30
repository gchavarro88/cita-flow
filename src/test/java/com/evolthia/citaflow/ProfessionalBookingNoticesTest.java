package com.evolthia.citaflow;

import com.evolthia.citaflow.PlatformController.Access;
import com.evolthia.citaflow.PlatformController.Company;
import com.evolthia.citaflow.PlatformController.Role;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ProfessionalBookingNoticesTest {
    private static final Company ALPHA = new Company(1,"alpha","Alpha","America/Bogota","COP","tenant_alpha",true);
    private static final Company BETA = new Company(2,"beta","Beta","UTC","COP","tenant_beta",true);
    private static final Instant START = Instant.parse("2027-01-02T15:00:00Z");

    @Test void exactUtilityPayloadUsesSixVariablesAndNoManagementLinks() {
        var details = new ProfessionalBookingNotices.Details(11, "Ana", "Cliente", "client@example.test",
                "Manicure", START, START.plusSeconds(3600), "573001234567", "573001111111");
        var payload = new ObjectMapper().valueToTree(WhatsAppBookings.professionalBookingPayload(ALPHA, details));
        assertEquals("573001234567",payload.path("to").asText());
        assertEquals("citaflow_reserva_profesional_v1",payload.at("/template/name").asText());
        assertEquals("es_CO",payload.at("/template/language/code").asText());
        var params = payload.at("/template/components/0/parameters");
        assertEquals(6,params.size());
        assertEquals(List.of("Ana","Cliente","Manicure","02/01/2027","10:00 a 11:00","Alpha"),
                java.util.stream.StreamSupport.stream(params.spliterator(),false)
                        .map(node->node.path("text").asText()).toList());
        assertFalse(payload.toString().contains("https"));
        assertFalse(payload.toString().contains("client@example.test"));
        String text = ProfessionalBookingNotices.bookingText(ALPHA, details);
        assertTrue(text.contains("¡Tienes una nueva cita asignada!"));
        assertTrue(text.contains("10:00 a 11:00 (America/Bogota)"));
        String html = EmailLayout.render("Nueva cita asignada · Alpha",text,0,null,null,List.of(),"Alpha",null);
        assertTrue(html.contains("cid:citaflow-logo"));
        assertTrue(html.contains("Manicure"));
        assertFalse(html.contains("manage"));
    }

    @Test void bookingDispatchTargetsOnlySelectedEmployeeInTenantAndRespectsConsentAndRevocation() throws Exception {
        try (var alpha = new SingleConnectionDataSource("jdbc:h2:mem:pro_alpha;MODE=MySQL",true);
             var beta = new SingleConnectionDataSource("jdbc:h2:mem:pro_beta;MODE=MySQL",true);
             var master = new SingleConnectionDataSource("jdbc:h2:mem:pro_master;MODE=MySQL",true)) {
            var a = tenant(alpha, 11, "Ana");
            var b = tenant(beta, 21, "Otra empresa");
            var m = JdbcClient.create(master);
            master(m);
            var registry = mock(TenantRegistry.class);
            when(registry.database(ALPHA.database())).thenReturn(new TenantRegistry.TenantDatabase(null,a,null));
            when(registry.database(BETA.database())).thenReturn(new TenantRegistry.TenantDatabase(null,b,null));
            var emails = mock(AppointmentEmails.class);
            when(emails.configured()).thenReturn(true);
            var whatsApp = mock(WhatsAppBookings.class);
            when(whatsApp.professionalNotificationsConfigured()).thenReturn(true);
            var notices = new ProfessionalBookingNotices(registry,m,emails,whatsApp,false);
            try {
                notices.dispatch(ALPHA,9,1);
                verify(emails).sendReminder(eq("ana@example.test"),contains("Nueva cita asignada"),
                        contains("Cliente de prueba"),eq(List.of()),eq(ALPHA));
                verify(whatsApp).sendProfessionalBooking(eq(ALPHA),argThat(d -> d.account()==11 && d.whatsApp().equals("573001234567")));
                notices.dispatch(ALPHA,9,2); // Wrong professional id
                verify(emails,times(1)).sendReminder(anyString(),anyString(),anyString(),anyList(),any());
                verify(whatsApp,times(1)).sendProfessionalBooking(any(),any());
                a.sql("UPDATE employee SET booking_whatsapp_opted_at=NULL WHERE id=1").update();
                notices.dispatch(ALPHA,9,1);
                verify(emails,times(2)).sendReminder(eq("ana@example.test"),anyString(),anyString(),anyList(),eq(ALPHA));
                verify(whatsApp,times(1)).sendProfessionalBooking(any(),any());
                // A second tenant can reuse numeric booking ids but never reaches the first tenant's account.
                notices.dispatch(BETA,9,1);
                verify(emails).sendReminder(eq("beta@example.test"),anyString(),anyString(),anyList(),eq(BETA));
                verify(whatsApp).sendProfessionalBooking(eq(BETA),argThat(d -> d.account()==21));
                m.sql("UPDATE account SET enabled=FALSE WHERE id=11").update();
                notices.dispatch(ALPHA,9,1);
                verify(emails,times(3)).sendReminder(anyString(),anyString(),anyString(),anyList(),any());
            } finally { notices.close(); }
        }
    }

    @Test void companyWhatsAppHasExactUtilityPayloadAndRedactsSensitiveProfiles() {
        var details = new ProfessionalBookingNotices.Details(11, "Ana", "Cliente", "client@example.com",
                "Consulta privada", START, START.plusSeconds(3600), "573001234567", "573001111111");
        var json = new ObjectMapper();
        var payload = json.valueToTree(WhatsAppBookings.companyBookingPayload(ALPHA, "573009876543", details, false));
        assertEquals("573009876543", payload.path("to").asText());
        assertEquals("citaflow_reserva_empresa_v1", payload.at("/template/name").asText());
        assertEquals("es_CO", payload.at("/template/language/code").asText());
        assertEquals(List.of("Alpha", "Ana", "Cliente", "Consulta privada", "02/01/2027", "10:00 a 11:00"),
                java.util.stream.StreamSupport.stream(payload.at("/template/components/0/parameters").spliterator(), false)
                        .map(node -> node.path("text").asText()).toList());
        var privateMessage = json.valueToTree(WhatsAppBookings.companyBookingPayload(ALPHA, "573009876543", details, true));
        assertFalse(privateMessage.toString().contains("Cliente"));
        assertFalse(privateMessage.toString().contains("Consulta privada"));
        assertFalse(payload.toString().contains("client@example.com"));
        assertFalse(payload.toString().contains("https"));
        var interim = json.valueToTree(WhatsAppBookings.companyBookingPayload(ALPHA, "573009876543", details, false,
                "citaflow_reserva_profesional_v1"));
        assertEquals("573009876543", interim.path("to").asText());
        assertEquals("citaflow_reserva_profesional_v1", interim.at("/template/name").asText());
        assertEquals(List.of("Ana", "Cliente", "Consulta privada", "02/01/2027", "10:00 a 11:00", "Alpha"),
                java.util.stream.StreamSupport.stream(interim.at("/template/components/0/parameters").spliterator(), false)
                        .map(node -> node.path("text").asText()).toList());
        assertThrows(IllegalArgumentException.class, () -> WhatsAppBookings.companyBookingPayload(ALPHA,
                "573009876543",details,false,"citaflow_recordatorio_general_texto_v2"));
    }

    @Test void companyRecipientAndAdminCopyAreTenantScopedAndNeverDuplicateIndependentProfessional() throws Exception {
        try (var alpha = new SingleConnectionDataSource("jdbc:h2:mem:corp_alpha;MODE=MySQL",true);
             var master = new SingleConnectionDataSource("jdbc:h2:mem:corp_master;MODE=MySQL",true)) {
            var a = tenant(alpha,11,"Ana");
            var m = JdbcClient.create(master);
            master(m);
            a.sql("UPDATE customer SET email='client@example.com'").update();
            a.sql("CREATE TABLE company_profile(id INT PRIMARY KEY,contact_phone VARCHAR(40),booking_whatsapp_phone VARCHAR(15),booking_whatsapp_opted_at TIMESTAMP,booking_whatsapp_account BIGINT,visual_theme VARCHAR(24))").update();
            a.sql("INSERT INTO company_profile VALUES(1,'+573009876543','573009876543',CURRENT_TIMESTAMP,99,'nails')").update();
            var registry=mock(TenantRegistry.class);
            when(registry.database(ALPHA.database())).thenReturn(new TenantRegistry.TenantDatabase(null,a,null));
            var emails=mock(AppointmentEmails.class);
            when(emails.configured()).thenReturn(true);
            var whatsApp=mock(WhatsAppBookings.class);
            when(whatsApp.companyBookingNotificationsConfigured()).thenReturn(true);
            when(whatsApp.professionalNotificationsConfigured()).thenReturn(true);
            var notices=new ProfessionalBookingNotices(registry,m,emails,whatsApp,false);
            try {
                notices.dispatch(ALPHA,9,1);
                verify(emails).sendReminder(eq("ana@example.test"),contains("Nueva cita asignada"),contains("Cliente de prueba"),eq(List.of()),eq(ALPHA));
                verify(emails).sendReminder(eq("admin@example.test"),contains("Nueva reserva"),contains("Profesional: Ana"),eq(List.of()),eq(ALPHA));
                verify(whatsApp).sendCompanyBooking(eq(ALPHA),eq("573009876543"),argThat(d->d.account()==11),eq(false));
                verify(whatsApp,never()).sendProfessionalBooking(any(),any());

                // Independent business: same person is the assigned professional and initial admin.
                m.sql("UPDATE company SET initial_admin_subject='ana' WHERE id=1").update();
                m.sql("INSERT INTO membership VALUES(1,11,'COMPANY_ADMIN')").update();
                clearInvocations(emails,whatsApp);
                notices.dispatch(ALPHA,9,1);
                verify(emails,times(1)).sendReminder(eq("ana@example.test"),anyString(),anyString(),anyList(),eq(ALPHA));
                verify(emails,times(1)).sendReminder(anyString(),anyString(),anyString(),anyList(),any());
                verify(whatsApp,times(1)).sendCompanyBooking(any(),anyString(),any(),anyBoolean());

                // Customer receives their own separate notification; company channel never duplicates it.
                clearInvocations(whatsApp);
                a.sql("UPDATE customer SET phone='+573009876543'").update();
                notices.dispatch(ALPHA,9,1);
                verify(whatsApp,never()).sendCompanyBooking(any(),anyString(),any(),anyBoolean());
                a.sql("UPDATE customer SET phone='+573001111111'").update();

                clearInvocations(whatsApp);
                a.sql("UPDATE company_profile SET contact_phone='+573009999999'").update();
                notices.dispatch(ALPHA,9,1);
                verify(whatsApp,never()).sendCompanyBooking(any(),anyString(),any(),anyBoolean());
                a.sql("UPDATE company_profile SET contact_phone='+573009876543',visual_theme='clinic'").update();
                notices.dispatch(ALPHA,9,1);
                verify(whatsApp).sendCompanyBooking(eq(ALPHA),eq("573009876543"),any(),eq(true));

                // Revoked/disabled admin cannot keep authorizing the phone.
                clearInvocations(whatsApp);
                m.sql("UPDATE account SET enabled=FALSE WHERE id=99").update();
                notices.dispatch(ALPHA,9,1);
                verify(whatsApp,never()).sendCompanyBooking(any(),anyString(),any(),anyBoolean());

                // Initial admin still receives email even if the professional account has no email.
                m.sql("UPDATE account SET enabled=TRUE WHERE id=99").update();
                m.sql("UPDATE company SET initial_admin_subject='admin' WHERE id=1").update();
                m.sql("DELETE FROM local_credential WHERE account_id=11").update();
                clearInvocations(emails);
                notices.dispatch(ALPHA,9,1);
                verify(emails).sendReminder(eq("admin@example.test"),anyString(),anyString(),anyList(),eq(ALPHA));
                verify(emails,times(1)).sendReminder(anyString(),anyString(),anyString(),anyList(),any());
                clearInvocations(emails,whatsApp);
                a.sql("UPDATE appointment SET status='CANCELLED'").update();
                notices.dispatch(ALPHA,9,1);
                verify(emails,never()).sendReminder(anyString(),anyString(),anyString(),anyList(),any());
                verify(whatsApp,never()).sendCompanyBooking(any(),anyString(),any(),anyBoolean());
            } finally { notices.close(); }
        }
    }

    @Test void companyPhoneAuthorizationRequiresRealTenantAdministratorAndCurrentNumber() {
        try(var ds=new SingleConnectionDataSource("jdbc:h2:mem:company_consent;MODE=MySQL",true)) {
            var a=JdbcClient.create(ds);
            a.sql("CREATE TABLE company_profile(id INT PRIMARY KEY,contact_phone VARCHAR(40),booking_whatsapp_phone VARCHAR(15),booking_whatsapp_opted_at TIMESTAMP,booking_whatsapp_account BIGINT,visual_theme VARCHAR(24))").update();
            a.sql("INSERT INTO company_profile(id,contact_phone,visual_theme) VALUES(1,'+573009876543','nails')").update();
            var platform=mock(PlatformController.class);
            var registry=mock(TenantRegistry.class);
            when(platform.company("alpha",true)).thenReturn(ALPHA);
            when(registry.database(ALPHA.database())).thenReturn(new TenantRegistry.TenantDatabase(null,a,null));
            var admin=jwt("admin");var superAdmin=jwt("super");var worker=jwt("worker");
            when(platform.access(ALPHA,admin)).thenReturn(new Access(99L,List.of(Role.COMPANY_ADMIN)));
            when(platform.access(ALPHA,superAdmin)).thenReturn(new Access(null,List.of(Role.COMPANY_ADMIN)));
            when(platform.access(ALPHA,worker)).thenReturn(new Access(11L,List.of(Role.EMPLOYEE)));
            var controller=new CompanyBookingSettingsController(platform,registry);
            assertFalse(controller.view("alpha",admin).enabled());
            assertThrows(ResponseStatusException.class,()->controller.save("alpha",superAdmin,new CompanyBookingSettingsController.Input(true,"573009876543")));
            assertThrows(ResponseStatusException.class,()->controller.save("alpha",worker,new CompanyBookingSettingsController.Input(true,"573009876543")));
            assertThrows(ResponseStatusException.class,()->controller.save("alpha",admin,new CompanyBookingSettingsController.Input(true,"573001234567")));
            controller.save("alpha",admin,new CompanyBookingSettingsController.Input(true,"573009876543"));
            assertTrue(controller.view("alpha",admin).enabled());
            assertEquals(99L,CompanyBookingSettingsController.contact(a).account());
            controller.save("alpha",admin,new CompanyBookingSettingsController.Input(false,null));
            assertFalse(controller.view("alpha",admin).enabled());
        }
    }

    @Test void afterCommitOnlyAndDemoDoesNotRegister() {
        var emails=mock(AppointmentEmails.class);
        when(emails.configured()).thenReturn(true);
        var registry=mock(TenantRegistry.class);
        var whatsApp=mock(WhatsAppBookings.class);
        var notices=new ProfessionalBookingNotices(registry,null,emails,whatsApp,false);
        var demo=new ProfessionalBookingNotices(registry,null,emails,whatsApp,true);
        try {
            TransactionSynchronizationManager.initSynchronization();
            notices.afterCommit(ALPHA,3,1);
            assertEquals(1,TransactionSynchronizationManager.getSynchronizations().size());
            verifyNoInteractions(registry);
            demo.afterCommit(ALPHA,3,1);
            assertEquals(1,TransactionSynchronizationManager.getSynchronizations().size());
            TransactionSynchronizationManager.clearSynchronization(); // Rollback: afterCommit never fires.
            verifyNoInteractions(registry);
        } finally {
            if (TransactionSynchronizationManager.isSynchronizationActive()) TransactionSynchronizationManager.clearSynchronization();
            notices.close();demo.close();
        }
    }

    @Test void employeeEnrollmentSuggestsOnlyAndCannotOverwriteExistingContactOrConsent() throws Exception {
        try (var ds = new SingleConnectionDataSource("jdbc:h2:mem:employee_enrollment;MODE=MySQL",true)) {
            var jdbc = JdbcClient.create(ds);
            jdbc.sql("CREATE TABLE employee(id BIGINT AUTO_INCREMENT PRIMARY KEY,account_id BIGINT UNIQUE,name VARCHAR(160),specialization VARCHAR(160),active BOOLEAN DEFAULT TRUE,booking_whatsapp VARCHAR(15),booking_whatsapp_opted_at TIMESTAMP)").update();
            var method = com.evolthia.citaflow.persistence.tenant.EmployeeRepository.class.getMethod(
                    "upsert",long.class,String.class,String.class,String.class);
            String upsert = method.getAnnotation(org.springframework.data.jpa.repository.Query.class).value();
            jdbc.sql(upsert).param("account",11L).param("name","Ana").param("specialization","Corte").param("phone","525512345678").update();
            assertEquals("525512345678",jdbc.sql("SELECT booking_whatsapp FROM employee WHERE account_id=11").query(String.class).single());
            assertEquals(0,jdbc.sql("SELECT COUNT(*) FROM employee WHERE booking_whatsapp_opted_at IS NOT NULL").query(Integer.class).single());
            jdbc.sql(upsert).param("account",11L).param("name","Ana").param("specialization","Corte").param("phone","573001111111").update();
            assertEquals("525512345678",jdbc.sql("SELECT booking_whatsapp FROM employee WHERE account_id=11").query(String.class).single());
            var registry=mock(TenantRegistry.class);var platform=mock(PlatformController.class);
            when(registry.database(ALPHA.database())).thenReturn(new TenantRegistry.TenantDatabase(null,jdbc,null));
            when(platform.company("alpha",true)).thenReturn(ALPHA);
            var professional=jwt("employee");
            when(platform.access(ALPHA,professional)).thenReturn(new Access(11L,List.of(Role.EMPLOYEE)));
            var controller=new ProfessionalBookingSettingsController(platform,registry);
            var pending=controller.view("alpha",professional);
            assertNull(pending.phone());
            assertEquals("525512345678",pending.suggestedPhone());
            controller.save("alpha",professional,new ProfessionalBookingSettingsController.Input("+525512345678"));
            assertEquals("525512345678",controller.view("alpha",professional).phone());
            assertNull(controller.view("alpha",professional).suggestedPhone());
            jdbc.sql(upsert).param("account",11L).param("name","Ana").param("specialization","Corte").param("phone","573001111111").update();
            assertEquals("525512345678",controller.view("alpha",professional).phone());
            controller.save("alpha",professional,new ProfessionalBookingSettingsController.Input(null));
            jdbc.sql(upsert).param("account",11L).param("name","Ana").param("specialization","Corte").param("phone","573001111111").update();
            assertNull(controller.view("alpha",professional).phone());
            assertNull(controller.view("alpha",professional).suggestedPhone());
        }
    }

    @Test void onlyOwnProfessionalCanSetAndRevokeWhatsApp() {
        try (var alpha = new SingleConnectionDataSource("jdbc:h2:mem:pro_consent;MODE=MySQL",true)) {
            var a = tenant(alpha,11,"Ana");
            var registry=mock(TenantRegistry.class);
            var platform=mock(PlatformController.class);
            when(registry.database(ALPHA.database())).thenReturn(new TenantRegistry.TenantDatabase(null,a,null));
            when(platform.company("alpha",true)).thenReturn(ALPHA);
            var professional = jwt("employee");var admin = jwt("unassigned-admin");var customer = jwt("customer");
            when(platform.access(ALPHA,professional)).thenReturn(new Access(11L,List.of(Role.EMPLOYEE)));
            when(platform.access(ALPHA,admin)).thenReturn(new Access(98L,List.of(Role.COMPANY_ADMIN)));
            when(platform.access(ALPHA,customer)).thenReturn(new Access(22L,List.of(Role.CUSTOMER)));
            var controller=new ProfessionalBookingSettingsController(platform,registry);
            controller.save("alpha",professional,new ProfessionalBookingSettingsController.Input("+573002222222"));
            assertEquals("573002222222",controller.view("alpha",professional).phone());
            assertFalse(controller.view("alpha",admin).eligible());
            assertThrows(ResponseStatusException.class,()->controller.save("alpha",admin,new ProfessionalBookingSettingsController.Input("+573003333333")));
            assertThrows(ResponseStatusException.class,()->controller.view("alpha",customer));
            controller.save("alpha",professional,new ProfessionalBookingSettingsController.Input(null));
            assertNull(controller.view("alpha",professional).phone());
        }
    }

    private static Jwt jwt(String subject) {
        return Jwt.withTokenValue(subject).header("alg","none").subject(subject).build();
    }

    private static JdbcClient tenant(SingleConnectionDataSource ds, long account, String name) {
        var jdbc=JdbcClient.create(ds);
        jdbc.sql("CREATE TABLE employee(id BIGINT PRIMARY KEY,account_id BIGINT,name VARCHAR(160),active BOOLEAN,booking_whatsapp VARCHAR(15),booking_whatsapp_opted_at TIMESTAMP)").update();
        jdbc.sql("CREATE TABLE customer(id BIGINT PRIMARY KEY,name VARCHAR(160),email VARCHAR(254),phone VARCHAR(40))").update();
        jdbc.sql("CREATE TABLE service(id BIGINT PRIMARY KEY,name VARCHAR(160))").update();
        jdbc.sql("CREATE TABLE appointment(id BIGINT PRIMARY KEY,customer_id BIGINT,employee_id BIGINT,service_id BIGINT,status VARCHAR(30),guest_name VARCHAR(160),guest_email VARCHAR(254),whatsapp_opt_in_phone VARCHAR(15),starts TIMESTAMP,ends TIMESTAMP)").update();
        jdbc.sql("INSERT INTO employee VALUES(1,?,?,TRUE,'573001234567',CURRENT_TIMESTAMP)").params(account,name).update();
        jdbc.sql("INSERT INTO employee VALUES(2,99,'Other',TRUE,'573009999999',CURRENT_TIMESTAMP)").update();
        jdbc.sql("INSERT INTO customer VALUES(1,'Cliente de prueba','client@example.test','+573001111111')").update();
        jdbc.sql("INSERT INTO service VALUES(1,'Manicure')").update();
        jdbc.sql("INSERT INTO appointment VALUES(9,1,1,1,'PENDING',NULL,NULL,'573001111111',TIMESTAMP '2027-01-02 15:00:00',TIMESTAMP '2027-01-02 16:00:00')").update();
        return jdbc;
    }

    private static void master(JdbcClient jdbc) {
        jdbc.sql("CREATE TABLE account(id BIGINT PRIMARY KEY,enabled BOOLEAN,subject VARCHAR(100))").update();
        jdbc.sql("CREATE TABLE local_credential(account_id BIGINT PRIMARY KEY,email VARCHAR(254))").update();
        jdbc.sql("CREATE TABLE company(id BIGINT PRIMARY KEY,status VARCHAR(20),initial_admin_subject VARCHAR(100))").update();
        jdbc.sql("CREATE TABLE membership(company_id BIGINT,account_id BIGINT,role VARCHAR(20))").update();
        jdbc.sql("INSERT INTO account VALUES(11,TRUE,'ana'),(21,TRUE,'beta'),(99,TRUE,'admin')").update();
        jdbc.sql("INSERT INTO local_credential VALUES(11,'ana@example.test'),(21,'beta@example.test'),(99,'admin@example.test')").update();
        jdbc.sql("INSERT INTO company VALUES(1,'ACTIVE','admin'),(2,'ACTIVE','beta')").update();
        jdbc.sql("INSERT INTO membership VALUES(1,11,'EMPLOYEE'),(1,99,'COMPANY_ADMIN'),(2,21,'EMPLOYEE')").update();
    }
}
