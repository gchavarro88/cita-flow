package com.evolthia.citaflow;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.server.ResponseStatusException;
import static com.evolthia.citaflow.PlatformController.Role.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class StaffBookingTest {
    @Test void allTenantClientsAndProfessionalsCanBeSelectedWithoutExposingOtherTenantsOrPrivateFields() {
        try(var alpha=new SingleConnectionDataSource("jdbc:h2:mem:alpha_staff;MODE=MySQL",true);
            var beta=new SingleConnectionDataSource("jdbc:h2:mem:beta_staff;MODE=MySQL",true)) {
            var a=JdbcClient.create(alpha);var b=JdbcClient.create(beta);
            for(var jdbc:List.of(a,b)) {
                jdbc.sql("CREATE TABLE employee(id BIGINT PRIMARY KEY, account_id BIGINT, name VARCHAR(80), specialization VARCHAR(80), active BOOLEAN)").update();
                jdbc.sql("CREATE TABLE customer(id BIGINT PRIMARY KEY, account_id BIGINT, name VARCHAR(100), email VARCHAR(100))").update();
            }
            a.sql("INSERT INTO employee VALUES(1,11,'Ana','Corte',TRUE),(2,12,'Beatriz','Masaje',TRUE),(3,13,'Carla','Corte',FALSE)").update();
            a.sql("INSERT INTO customer VALUES(1,51,'Cliente anterior','uno@example.test'),(2,NULL,'Cliente nuevo','dos@example.test')").update();
            b.sql("INSERT INTO employee VALUES(1,21,'Otro tenant','Corte',TRUE)").update();
            b.sql("INSERT INTO customer VALUES(99,NULL,'Otro cliente','otro@example.test')").update();
            var platform=mock(PlatformController.class); var registry=mock(TenantRegistry.class);
            var company=new PlatformController.Company(1,"alpha","Alpha","UTC","COP","tenant_alpha",true);
            var other=new PlatformController.Company(2,"beta","Beta","UTC","COP","tenant_beta",true);
            var employee=new PlatformController.Access(11L,List.of(EMPLOYEE));
            var customer=new PlatformController.Access(51L,List.of(CUSTOMER));
            var orphan=new PlatformController.Access(999L,List.of(EMPLOYEE));
            var e=jwt("employee");var c=jwt("customer");var o=jwt("orphan");
            when(platform.company("alpha",true)).thenReturn(company);
            when(platform.company("beta",true)).thenReturn(other);
            when(platform.access(company,e)).thenReturn(employee);
            when(platform.access(company,c)).thenReturn(customer);
            when(platform.access(company,o)).thenReturn(orphan);
            when(platform.access(other,e)).thenThrow(new ResponseStatusException(org.springframework.http.HttpStatus.FORBIDDEN));
            when(registry.database("tenant_alpha")).thenReturn(new TenantRegistry.TenantDatabase(null,a,null));
            when(registry.database("tenant_beta")).thenReturn(new TenantRegistry.TenantDatabase(null,b,null));
            var operations=new OperationsController(platform,registry,null,null,null);
            var controller=new BookingController(platform,registry,null,null,null);
            var clients=operations.assignedCustomers("alpha",e);
            assertEquals(List.of("Cliente anterior","Cliente nuevo"),clients.stream().map(OperationsController.AssignedCustomer::name).toList());
            assertEquals(2L,BookingService.customerId(a,employee,2L));
            assertThrows(ResponseStatusException.class,()->BookingService.customerId(a,employee,99L));
            assertThrows(ResponseStatusException.class,()->BookingService.customerId(a,customer,2L));
            var staff=controller.bookingProfessionals("alpha",e);
            assertEquals(List.of("Ana","Beatriz","Carla"),staff.stream().map(BookingController.StaffProfessional::name).toList());
            assertTrue(staff.get(0).owned());assertFalse(staff.get(1).owned());
            assertTrue(staff.get(1).active());assertFalse(staff.get(2).active());
            assertDoesNotThrow(()->BookingService.requireEmployeeRecord(a,employee));
            assertThrows(ResponseStatusException.class,()->BookingService.requireEmployeeRecord(a,orphan));
            assertThrows(ResponseStatusException.class,()->operations.assignedCustomers("alpha",c));
            assertThrows(ResponseStatusException.class,()->controller.bookingProfessionals("alpha",c));
            assertThrows(ResponseStatusException.class,()->controller.bookingProfessionals("alpha",o));
            assertThrows(ResponseStatusException.class,()->operations.assignedCustomers("beta",e));
            assertThrows(ResponseStatusException.class,()->controller.bookingProfessionals("beta",e));
        }
    }
    private static Jwt jwt(String subject) {return Jwt.withTokenValue(subject).header("alg","none").subject(subject).build();}
}
