package com.evolthia.citaflow;

import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.server.ResponseStatusException;
import static com.evolthia.citaflow.PlatformController.Role.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class EmployeeEmailTest {
    @Test void adminRequestsEmployeeConfirmsWithoutChangingPasswordOrOtherAccounts() {
        try(var source=new SingleConnectionDataSource("jdbc:h2:mem:;MODE=MySQL",true)) {
            var db=JdbcClient.create(source);
            for(var ddl: List.of(
                    "CREATE TABLE account(id BIGINT PRIMARY KEY, subject VARCHAR(255) UNIQUE, enabled BOOLEAN)",
                    "CREATE TABLE local_credential(account_id BIGINT PRIMARY KEY,email VARCHAR(254) UNIQUE,password_hash VARCHAR(255),super_admin BOOLEAN)",
                    "CREATE TABLE membership(company_id BIGINT,account_id BIGINT,role VARCHAR(20))",
                    "CREATE TABLE employee(id BIGINT PRIMARY KEY,account_id BIGINT)",
                    "CREATE TABLE employee_email_request(account_id BIGINT PRIMARY KEY,company_id BIGINT,old_email VARCHAR(254),new_email VARCHAR(254),requested_at DATETIME,expires_at DATETIME)",
                    "CREATE TABLE browser_session(account_id BIGINT)",
                    "CREATE TABLE password_recovery(account_id BIGINT,used_at DATETIME)",
                    "CREATE TABLE platform_audit(actor VARCHAR(255),company_id BIGINT,action VARCHAR(40))"
            )) db.sql(ddl).update();
            String old=EmployeeEmailController.employeeSubject("alpha","old@example.test");
            db.sql("INSERT INTO account VALUES (1,'admin',TRUE),(2,?,TRUE),(3,'other',TRUE),(4,'shared',TRUE)").param(old).update();
            db.sql("INSERT INTO local_credential VALUES (1,'admin@example.test','synthetic-admin',FALSE),(2,'old@example.test','synthetic-employee',FALSE),(3,'other@example.test','synthetic-other',FALSE),(4,'shared@example.test','synthetic-shared',FALSE)").update();
            db.sql("INSERT INTO membership VALUES (1,1,'COMPANY_ADMIN'),(1,2,'EMPLOYEE'),(2,3,'EMPLOYEE'),(1,4,'EMPLOYEE'),(2,4,'EMPLOYEE')").update();
            db.sql("INSERT INTO employee VALUES (10,2),(20,4)").update();
            db.sql("INSERT INTO browser_session VALUES (2),(3)").update();
            db.sql("INSERT INTO password_recovery VALUES (2,NULL),(2,'2026-01-01 00:00:00'),(3,NULL)").update();
            var platform=mock(PlatformController.class); var tenants=mock(TenantRegistry.class);
            var company=new PlatformController.Company(1,"alpha","Alpha","UTC","COP","tenant_alpha",true);
            when(platform.company("alpha",true)).thenReturn(company);
            when(tenants.database("tenant_alpha")).thenReturn(new TenantRegistry.TenantDatabase(null,db,null));
            var admin=token("admin"); var employee=token(old); var other=token("other"); var demo=token(DemoAccess.SUBJECT);
            when(platform.access(company,admin)).thenReturn(new PlatformController.Access(1L,List.of(COMPANY_ADMIN)));
            when(platform.access(company,employee)).thenReturn(new PlatformController.Access(2L,List.of(EMPLOYEE)));
            when(platform.access(company,other)).thenReturn(new PlatformController.Access(3L,List.of(EMPLOYEE)));
            when(platform.access(company,demo)).thenReturn(new PlatformController.Access(1L,List.of(COMPANY_ADMIN)));
            var controller=new EmployeeEmailController(platform,tenants,db);
            assertEquals("old@example.test",controller.view("alpha",10,admin).email());
            assertFalse(controller.view("alpha",20,admin).editable());
            assertThrows(ResponseStatusException.class,()->controller.view("alpha",10,employee));
            assertThrows(ResponseStatusException.class,()->controller.view("alpha",10,demo));
            assertThrows(ResponseStatusException.class,()->controller.request("alpha",20,admin,new EmployeeEmailController.EmailInput("new@example.test")));
            assertThrows(ResponseStatusException.class,()->controller.request("alpha",10,admin,new EmployeeEmailController.EmailInput("other@example.test")));
            controller.request("alpha",10,admin,new EmployeeEmailController.EmailInput("NEW@example.test"));
            assertEquals("old@example.test",controller.view("alpha",10,admin).email());
            assertEquals("new@example.test",controller.ownPending("alpha",employee).pendingEmail());
            assertThrows(ResponseStatusException.class,()->controller.approve("alpha",admin,new EmployeeEmailController.EmailInput("new@example.test")));
            assertThrows(ResponseStatusException.class,()->controller.approve("alpha",other,new EmployeeEmailController.EmailInput("new@example.test")));
            assertThrows(ResponseStatusException.class,()->controller.approve("alpha",employee,new EmployeeEmailController.EmailInput("wrong@example.test")));
            controller.approve("alpha",employee,new EmployeeEmailController.EmailInput("new@example.test"));
            assertEquals("new@example.test",controller.view("alpha",10,admin).email());
            assertNull(controller.view("alpha",10,admin).pendingEmail());
            assertEquals("synthetic-employee",db.sql("SELECT password_hash FROM local_credential WHERE account_id=2").query(String.class).single());
            assertEquals(EmployeeEmailController.employeeSubject("alpha","new@example.test"),db.sql("SELECT subject FROM account WHERE id=2").query(String.class).single());
            assertEquals(0L,db.sql("SELECT COUNT(*) FROM browser_session WHERE account_id=2").query(Long.class).single());
            assertEquals(1L,db.sql("SELECT COUNT(*) FROM browser_session WHERE account_id=3").query(Long.class).single());
            assertEquals(1L,db.sql("SELECT COUNT(*) FROM password_recovery WHERE account_id=2 AND used_at IS NOT NULL").query(Long.class).single());
            assertEquals(0L,db.sql("SELECT COUNT(*) FROM password_recovery WHERE account_id=2 AND used_at IS NULL").query(Long.class).single());
            assertEquals(1L,db.sql("SELECT COUNT(*) FROM platform_audit").query(Long.class).single());
        }
    }
    private static Jwt token(String subject) {
        return Jwt.withTokenValue("test").header("alg","HS256").subject(subject).issuedAt(Instant.now()).expiresAt(Instant.now().plusSeconds(600)).build();
    }
}
