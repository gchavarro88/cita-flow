package com.evolthia.citaflow;

import java.time.*;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AgendaBlocksTest {
    @Test void ownBlocksOnlyAndTimeOffPreventsBookingWithoutCreatingAppointments() {
        try (var source = new SingleConnectionDataSource("jdbc:h2:mem:;MODE=MySQL", true)) {
            var jdbc = JdbcClient.create(source);
            jdbc.sql("CREATE TABLE employee(id BIGINT PRIMARY KEY, account_id BIGINT, name VARCHAR(100), active BOOLEAN)").update();
            jdbc.sql("INSERT INTO employee VALUES (1, 11, 'Alpha', TRUE), (2, 22, 'Beta', TRUE)").update();
            jdbc.sql("CREATE TABLE employee_time_off(id BIGINT AUTO_INCREMENT PRIMARY KEY, employee_id BIGINT, starts DATETIME, ends DATETIME, reason VARCHAR(160))").update();
            jdbc.sql("CREATE TABLE appointment(id BIGINT PRIMARY KEY, employee_id BIGINT, starts DATETIME, ends DATETIME, status VARCHAR(20))").update();
            jdbc.sql("CREATE TABLE employee_schedule(employee_id BIGINT, weekday INT, starts TIME, ends TIME)").update();
            jdbc.sql("CREATE TABLE service(id BIGINT PRIMARY KEY, duration_minutes INT)").update();
            jdbc.sql("CREATE TABLE employee_service(employee_id BIGINT, service_id BIGINT)").update();
            jdbc.sql("CREATE TABLE business_closure(closed_on DATE PRIMARY KEY)").update();
            jdbc.sql("INSERT INTO service VALUES(1,30)").update();
            jdbc.sql("INSERT INTO employee_service VALUES(1,1),(2,1)").update();
            var zone = ZoneId.of("America/Bogota");
            var day = LocalDate.now(zone).plusDays(2);
            jdbc.sql("INSERT INTO employee_schedule VALUES(1,?, '08:00:00', '17:00:00'),(2,?, '08:00:00', '17:00:00')")
                    .params(day.getDayOfWeek().getValue(),day.getDayOfWeek().getValue()).update();
            var start = day.atTime(10,0).atZone(zone).toInstant();
            var end = start.plusSeconds(40*60);
            var platform = mock(PlatformController.class);
            var registry = mock(TenantRegistry.class);
            var company = new PlatformController.Company(1,"alpha","Alpha",zone.getId(),"COP","citaflow_tenant_alpha",true);
            var admin = new PlatformController.Access(99L,List.of(PlatformController.Role.COMPANY_ADMIN));
            var employee = new PlatformController.Access(11L,List.of(PlatformController.Role.EMPLOYEE));
            var customer = new PlatformController.Access(88L,List.of(PlatformController.Role.CUSTOMER));
            var a = Jwt.withTokenValue("admin").header("alg","none").subject("admin").build();
            var e = Jwt.withTokenValue("employee").header("alg","none").subject("employee").build();
            var c = Jwt.withTokenValue("customer").header("alg","none").subject("customer").build();
            when(platform.company("alpha",true)).thenReturn(company);
            when(platform.access(company,a)).thenReturn(admin);
            when(platform.access(company,e)).thenReturn(employee);
            when(platform.access(company,c)).thenReturn(customer);
            when(registry.database(company.database())).thenReturn(new TenantRegistry.TenantDatabase(null,jdbc,
                    new TransactionTemplate(new DataSourceTransactionManager(source))));
            var controller = new OperationsController(platform,registry,null,null,null);
            var booking = new BookingService(null,null,null,null,null,null,null,null);
            assertTrue(booking.slots(jdbc,company,1,1,day).stream().anyMatch(slot -> slot.start().equals(start)));
            var block = new OperationsController.TimeOff(start,end,"Break");
            assertEquals(403, assertThrows(ResponseStatusException.class, () -> controller.timeOff("alpha",2,e,block)).getStatusCode().value());
            assertEquals(403, assertThrows(ResponseStatusException.class, () -> controller.agendaBlocks("alpha",c,day,day)).getStatusCode().value());
            controller.timeOff("alpha",1,e,block);
            controller.timeOff("alpha",2,a,new OperationsController.TimeOff(start.plusSeconds(3600),end.plusSeconds(3600),"Permiso"));
            assertEquals(1,controller.agendaBlocks("alpha",e,day,day).size());
            assertEquals(2,controller.agendaBlocks("alpha",a,day,day).size());
            var record = controller.agendaBlocks("alpha",e,day,day).getFirst();
            assertEquals("Break",record.reason());
            assertEquals(start,record.start());
            assertEquals(end,record.end());
            assertFalse(booking.slots(jdbc,company,1,1,day).stream().anyMatch(slot -> slot.start().equals(start) || slot.start().equals(start.plusSeconds(1800))));
            assertTrue(booking.slots(jdbc,company,1,2,day).stream().anyMatch(slot -> slot.start().equals(start)));
            assertEquals(409, assertThrows(ResponseStatusException.class, () -> controller.timeOff("alpha",1,e,block)).getStatusCode().value());
            var otherId = controller.agendaBlocks("alpha",a,day,day).getLast().id();
            assertEquals(404,assertThrows(ResponseStatusException.class,() -> controller.removeTimeOff("alpha",1,otherId,e)).getStatusCode().value());
            assertEquals(403,assertThrows(ResponseStatusException.class,() -> controller.removeTimeOff("alpha",2,otherId,e)).getStatusCode().value());
            controller.removeTimeOff("alpha",1,record.id(),e);
            assertTrue(booking.slots(jdbc,company,1,1,day).stream().anyMatch(slot -> slot.start().equals(start)));
            assertEquals(0L,jdbc.sql("SELECT COUNT(*) FROM appointment").query(Long.class).single());
            jdbc.sql("INSERT INTO appointment VALUES (1,1,?,?,'CONFIRMED')").params(BookingService.utc(start),BookingService.utc(end)).update();
            assertEquals(409,assertThrows(ResponseStatusException.class,() -> controller.timeOff("alpha",1,e,block)).getStatusCode().value());
        }
    }
}
