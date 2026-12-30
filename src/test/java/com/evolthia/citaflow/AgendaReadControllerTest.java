package com.evolthia.citaflow;

import static com.evolthia.citaflow.PlatformController.Role.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.server.ResponseStatusException;

class AgendaReadControllerTest {
    @Test void contactLookupAndHistoryRespectTenantAndEmployeeOwnership() {
        try (var alpha = new SingleConnectionDataSource("jdbc:h2:mem:agenda_alpha;MODE=MySQL",true);
             var beta = new SingleConnectionDataSource("jdbc:h2:mem:agenda_beta;MODE=MySQL",true)) {
            var a = JdbcClient.create(alpha);
            var b = JdbcClient.create(beta);
            for (var jdbc : List.of(a,b)) {
                jdbc.sql("CREATE TABLE employee(id BIGINT PRIMARY KEY, account_id BIGINT)").update();
                jdbc.sql("CREATE TABLE appointment(id BIGINT PRIMARY KEY, employee_id BIGINT)").update();
                jdbc.sql("CREATE TABLE customer(id BIGINT PRIMARY KEY, name VARCHAR(100), email VARCHAR(254), phone VARCHAR(32))").update();
                jdbc.sql("CREATE TABLE appointment_history(id BIGINT PRIMARY KEY, appointment_id BIGINT, actor_account_id BIGINT, action VARCHAR(20), starts TIMESTAMP, changed_at TIMESTAMP)").update();
            }
            a.sql("INSERT INTO employee VALUES(1,11),(2,12)").update();
            b.sql("INSERT INTO employee VALUES(1,21)").update();
            a.sql("INSERT INTO customer VALUES(1,'Ana',' ANA@example.test ','+573000000001'),(2,'Berta',NULL,'+573000000001')").update();
            b.sql("INSERT INTO customer VALUES(99,'Otro negocio','otro@example.test','+573000000001')").update();
            a.sql("INSERT INTO appointment VALUES(1,1),(2,2),(3,1)").update();
            b.sql("INSERT INTO appointment VALUES(1,1)").update();
            a.sql("INSERT INTO appointment_history VALUES(1,1,11,'BOOKED','2027-01-01 15:00:00','2026-12-01 12:00:00'),(2,1,11,'CONFIRMED','2027-01-01 15:00:00','2026-12-02 12:00:00'),(3,2,12,'BOOKED','2027-01-01 16:00:00','2026-12-02 13:00:00')").update();
            b.sql("INSERT INTO appointment_history VALUES(1,1,21,'CANCELLED','2027-01-01 15:00:00','2026-12-03 12:00:00')").update();

            var company=new PlatformController.Company(1,"alpha","Alpha","UTC","COP","tenant_alpha",true);
            var other=new PlatformController.Company(2,"beta","Beta","UTC","COP","tenant_beta",true);
            var employee = new PlatformController.Access(11L,List.of(EMPLOYEE));
            var admin = new PlatformController.Access(100L,List.of(COMPANY_ADMIN));
            var customer = new PlatformController.Access(51L,List.of(CUSTOMER));
            var orphan = new PlatformController.Access(999L,List.of(EMPLOYEE));
            var otherEmployee = new PlatformController.Access(21L,List.of(EMPLOYEE));
            var platform=mock(PlatformController.class); var registry=mock(TenantRegistry.class);
            var e=jwt("alpha-employee"); var ad=jwt("alpha-admin"); var be=jwt("beta-employee");
            when(platform.company("alpha",true)).thenReturn(company);
            when(platform.company("beta",true)).thenReturn(other);
            when(platform.access(company,e)).thenReturn(employee);
            when(platform.access(company,ad)).thenReturn(admin);
            when(platform.access(other,be)).thenReturn(otherEmployee);
            when(platform.access(other,e)).thenThrow(new ResponseStatusException(org.springframework.http.HttpStatus.FORBIDDEN));
            when(registry.database("tenant_alpha")).thenReturn(new TenantRegistry.TenantDatabase(null,a,null));
            when(registry.database("tenant_beta")).thenReturn(new TenantRegistry.TenantDatabase(null,b,null));
            var controller = new AgendaReadController(platform,registry);
            var phone = new AgendaReadController.ContactQuery("+57 (300) 000-0001");
            assertEquals(List.of("Ana","Berta"),controller.search("alpha",e,phone).stream().map(AgendaReadController.CustomerMatch::name).toList());
            assertEquals(List.of("Otro negocio"),controller.search("beta",be,phone).stream().map(AgendaReadController.CustomerMatch::name).toList());
            assertEquals(List.of(1L),controller.search("alpha",e,new AgendaReadController.ContactQuery("Ana@EXAMPLE.TEST")).stream().map(AgendaReadController.CustomerMatch::id).toList());
            assertTrue(controller.search("alpha",e,new AgendaReadController.ContactQuery("otro@example.test")).isEmpty());
            assertThrows(ResponseStatusException.class,()->controller.search("beta",e,phone));
            assertThrows(ResponseStatusException.class,()->AgendaReadController.contactMatches(a,customer,"Ana@example.test"));
            assertThrows(ResponseStatusException.class,()->AgendaReadController.contactMatches(a,orphan,"Ana@example.test"));
            assertThrows(ResponseStatusException.class,()->AgendaReadController.contactMatches(a,employee,"57300"));
            assertTrue(AgendaReadController.contactMatches(a,employee,"%@example.test").isEmpty());
            assertEquals(List.of("CONFIRMED","BOOKED"),controller.history("alpha",1,e).stream().map(AgendaReadController.HistoryEntry::action).toList());
            assertEquals(List.of("CANCELLED"),controller.history("beta",1,be).stream().map(AgendaReadController.HistoryEntry::action).toList());
            assertEquals(1,controller.history("alpha",2,ad).size());
            assertTrue(controller.history("alpha",3,e).isEmpty());
            assertThrows(ResponseStatusException.class,()->controller.history("alpha",2,e));
            assertThrows(ResponseStatusException.class,()->controller.history("beta",1,e));
            assertThrows(ResponseStatusException.class,()->AgendaReadController.historyEntries(a,customer,1));
        }
    }
    private static Jwt jwt(String subject) {return Jwt.withTokenValue(subject).header("alg","none").subject(subject).build();}
}
