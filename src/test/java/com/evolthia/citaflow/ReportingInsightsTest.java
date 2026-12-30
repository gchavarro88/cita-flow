package com.evolthia.citaflow;

import static com.evolthia.citaflow.BookingService.State.*;
import static com.evolthia.citaflow.PlatformController.Role.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import java.math.BigDecimal;
import java.time.*;
import java.util.List;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.server.ResponseStatusException;

class ReportingInsightsTest {
    private static final Instant NOW = Instant.parse("2026-02-01T12:00:00Z");
    private static final LocalDate START = LocalDate.parse("2026-01-01"), END = LocalDate.parse("2026-01-31");
    private static final PlatformController.Company ALPHA = new PlatformController.Company(1,"alpha","Alpha","America/Bogota","COP","tenant_alpha",true);
    private static final PlatformController.Company BETA = new PlatformController.Company(2,"beta","Beta","America/Bogota","COP","tenant_beta",true);
    private static final PlatformController.Access ADMIN = new PlatformController.Access(11L,List.of(COMPANY_ADMIN));
    private static final PlatformController.Access EMP = new PlatformController.Access(11L,List.of(EMPLOYEE));
    private static final PlatformController.Access CUSTOMER_ACCESS = new PlatformController.Access(77L,List.of(CUSTOMER));

    @Test void reportsAllStatusesAndValuesHistoricalPriorPeriodAndTenantDay() {
        try(var data = fixture("amounts")) {
            var jdbc = JdbcClient.create(data);
            visit(jdbc,1,1,1,1,"2025-12-31T23:00:00",100,"COMPLETED"); // Previous local month
            visit(jdbc,2,1,1,1,"2026-01-01T04:00:00",120,"COMPLETED"); // Also previous local month
            visit(jdbc,3,1,1,1,"2026-01-01T05:00:00",500,"COMPLETED"); // First local day
            visit(jdbc,4,2,1,2,"2026-01-02T12:00:00",200,"PENDING");
            visit(jdbc,5,1,2,1,"2026-01-03T12:00:00",300,"CONFIRMED");
            visit(jdbc,6,2,2,2,"2026-01-04T12:00:00",90,"CANCELLED");
            visit(jdbc,7,2,2,2,"2026-02-01T04:00:00",110,"NO_SHOW"); // Last local day
            visit(jdbc,8,2,2,2,"2026-02-01T05:00:00",1000,"COMPLETED");
            var report = ReportingInsights.report(jdbc,ALPHA,ADMIN,START,END,null,null,NOW);
            var current = report.insights().current();
            assertEquals(5,current.total());
            assertEquals(0, current.projected().compareTo(new BigDecimal("1200")));
            assertEquals(500,current.states().get(COMPLETED).value().intValue());
            assertEquals(200,current.states().get(PENDING).value().intValue());
            assertEquals(300,current.states().get(CONFIRMED).value().intValue());
            assertEquals(90,current.states().get(CANCELLED).value().intValue());
            assertEquals(110,current.states().get(NO_SHOW).value().intValue());
            assertEquals(2,current.pastUnresolved());
            assertEquals(1L,report.activity().get(START));
            assertEquals(1L,report.activity().get(END));
            assertEquals(220,report.insights().previous().summary().projected().intValue());
            assertEquals(2,report.insights().professionals().size());
            assertEquals(2,report.insights().services().size());
            assertEquals(2,ReportingInsights.report(jdbc,ALPHA,ADMIN,START,END,1L,null,NOW).insights().current().total());
            assertEquals(1,ReportingInsights.report(jdbc,ALPHA,ADMIN,START,END,1L,2L,NOW).insights().current().total());
            var employee = ReportingInsights.report(jdbc,ALPHA,EMP,START,END,null,null,NOW);
            assertEquals(2,employee.insights().current().total());
            assertEquals(220,employee.insights().previous().summary().projected().intValue());
            assertEquals(0,ReportingInsights.report(jdbc,ALPHA,EMP,START,END,2L,null,NOW).insights().current().total());
            assertThrows(ResponseStatusException.class,()->ReportingInsights.report(jdbc,ALPHA,CUSTOMER_ACCESS,START,END,null,null,NOW));
        }
    }

    @Test void retentionCountsUniqueClientsAndDistinctVisitDaysWithoutInventingVisitsOrConsent() {
        try(var data = fixture("retention")) {
            var jdbc=JdbcClient.create(data);
            visit(jdbc,1,1,1,1,"2025-12-01T13:00:00",50,"COMPLETED");
            visit(jdbc,2,1,1,1,"2025-12-11T13:00:00",60,"COMPLETED");
            visit(jdbc,3,1,1,1,"2025-12-21T13:00:00",70,"COMPLETED");
            visit(jdbc,4,1,1,1,"2025-12-21T14:00:00",80,"COMPLETED");
            visit(jdbc,5,1,1,1,"2026-01-29T13:00:00",100,"CANCELLED");
            visit(jdbc,6,2,2,2,"2026-01-20T13:00:00",200,"COMPLETED");
            visit(jdbc,7,3,1,2,"2026-01-25T13:00:00",250,"COMPLETED");
            visit(jdbc,8,3,1,2,"2026-01-30T13:00:00",150,"COMPLETED");
            visit(jdbc,9,3,1,2,"2026-02-03T13:00:00",500,"COMPLETED"); // Future completion not counted
            var result=ReportingInsights.retention(jdbc,ALPHA,ADMIN,START,END,null,null,NOW);
            assertEquals(3,result.rows().size());
            assertEquals(2,result.activeCustomers());
            assertEquals(1,result.newCustomers());
            assertEquals(1,result.returningCustomers());
            var risk=result.rows().getFirst();
            assertEquals(1,risk.customerId());
            assertEquals(4,risk.visits());
            assertEquals(10.0,risk.medianIntervalDays());
            assertEquals(10.0,risk.averageIntervalDays());
            assertEquals(0,risk.visitsInPeriod());
            assertEquals("AT_RISK",risk.segment());
            assertEquals(260,risk.totalValue().intValue());
            assertEquals(1,result.atRisk());
            assertEquals(2,result.insufficientHistory());
            assertNull(result.withoutVisits()); // Historical customer creation dates aren't stored
            var filtered=ReportingInsights.retention(jdbc,ALPHA,ADMIN,START,END,1L,2L,NOW);
            assertEquals(1,filtered.rows().size());
            assertEquals(3,filtered.rows().getFirst().customerId());
            assertNull(filtered.rows().getFirst().medianIntervalDays());
            var onlyToday=ReportingInsights.retention(jdbc,ALPHA,ADMIN,START,LocalDate.parse("2026-02-28"),null,null,NOW);
            assertEquals(LocalDate.parse("2026-02-01"),onlyToday.asOf());
            assertEquals(1L,onlyToday.withoutVisits());
            assertThrows(ResponseStatusException.class,()->ReportingInsights.retention(jdbc,ALPHA,EMP,START,END,null,null,NOW));
        }
    }

    @Test void authenticatedEntryPointsFilterPaginationAndRetentionAcrossTwoTenantDatabases() {
        try(var a=fixture("controllerA");var b=fixture("controllerB")) {
            var alpha=JdbcClient.create(a); var beta=JdbcClient.create(b);
            for(int i=1;i<=205;i++)visit(alpha,i,1,1,1,"2026-01-02T11:00:00",100,"COMPLETED");
            visit(alpha,206,2,2,2,"2026-01-02T12:00:00",75,"PENDING");
            visit(beta,1,1,1,1,"2026-01-02T11:00:00",50,"COMPLETED");
            var persistence=mock(TenantPersistence.class);
            when(persistence.read(anyString(),any())).thenAnswer(invocation -> {
                when(persistence.jdbc()).thenReturn(invocation.getArgument(0).equals(ALPHA.database())? alpha : beta);
                return ((Supplier<?>)invocation.getArgument(1)).get();
            });
            var platform=mock(PlatformController.class);
            Jwt admin=jwt("admin"), employee=jwt("employee"), customer=jwt("customer");
            when(platform.company("alpha",true)).thenReturn(ALPHA);when(platform.company("beta",true)).thenReturn(BETA);
            when(platform.access(ALPHA,admin)).thenReturn(ADMIN);
            when(platform.access(ALPHA,employee)).thenReturn(EMP);
            when(platform.access(ALPHA,customer)).thenReturn(CUSTOMER_ACCESS);
            when(platform.access(BETA,admin)).thenReturn(ADMIN);
            when(platform.access(BETA,employee)).thenThrow(new ResponseStatusException(org.springframework.http.HttpStatus.FORBIDDEN));
            var booking=new BookingService(persistence,null,null,null,null,null,null,null);
            var controller=new BookingController(platform,null,booking,null,null);
            var report=controller.report("alpha",admin,START,END,0,20,null,1L);
            assertEquals(205,report.total());
            assertEquals(20,report.rows().size());
            assertEquals(20500,report.insights().current().projected().intValue());
            assertEquals(5,controller.report("alpha",admin,START,END,10,20,null,1L).rows().size());
            assertEquals(205,controller.report("alpha",employee,START,END,0,20,null,null).total());
            assertEquals(0,controller.report("alpha",employee,START,END,0,20,2L,null).total());
            assertEquals(1,controller.report("beta",admin,START,END,0,20,null,null).total());
            assertThrows(ResponseStatusException.class,()->controller.report("beta",employee,START,END,0,20,null,null));
            assertThrows(ResponseStatusException.class,()->controller.report("alpha",customer,START,END,0,20,null,null));
            var retention=new RetentionController(platform,persistence);
            assertEquals(205,retention.report("alpha",admin,START,END,null,null).rows().getFirst().visits());
            assertEquals(1,retention.report("beta",admin,START,END,null,null).rows().getFirst().visits());
            assertThrows(ResponseStatusException.class,()->retention.report("alpha",employee,START,END,null,null));
            assertThrows(ResponseStatusException.class,()->retention.report("beta",employee,START,END,null,null));
        }
    }

    @Test void emptyAndInvalidRanges() {
        try(var data=fixture("empty")) {
            var jdbc=JdbcClient.create(data);
            var report=ReportingInsights.report(jdbc,ALPHA,ADMIN,START,END,null,null,NOW);
            assertEquals(0,report.insights().current().total());
            assertEquals(0,report.insights().current().projected().signum());
            assertEquals(5,report.states().size());
            assertTrue(report.insights().professionals().isEmpty());
            assertTrue(ReportingInsights.retention(jdbc,ALPHA,ADMIN,START,END,null,null,NOW).rows().isEmpty());
            assertThrows(ResponseStatusException.class,()->ReportingInsights.report(jdbc,ALPHA,ADMIN,END,START,null,null,NOW));
        }
    }

    private static SingleConnectionDataSource fixture(String name) {
        var ds=new SingleConnectionDataSource("jdbc:h2:mem:report_"+name+";MODE=MySQL",true);
        JdbcClient jdbc=JdbcClient.create(ds);
        jdbc.sql("CREATE TABLE customer(id BIGINT PRIMARY KEY,name VARCHAR(80))").update();
        jdbc.sql("CREATE TABLE employee(id BIGINT PRIMARY KEY,account_id BIGINT,name VARCHAR(80))").update();
        jdbc.sql("CREATE TABLE service_category(id BIGINT PRIMARY KEY,name VARCHAR(80))").update();
        jdbc.sql("CREATE TABLE service(id BIGINT PRIMARY KEY,name VARCHAR(80),category_id BIGINT)").update();
        jdbc.sql("CREATE TABLE appointment(id BIGINT PRIMARY KEY,customer_id BIGINT,employee_id BIGINT,service_id BIGINT,starts TIMESTAMP,ends TIMESTAMP,price DECIMAL(12,2),status VARCHAR(20),guest_token_hash VARBINARY)").update();
        jdbc.sql("INSERT INTO customer VALUES(1,'Ana'),(2,'Bea'),(3,'Clara'),(4,'Sin citas')").update();
        jdbc.sql("INSERT INTO employee VALUES(1,11,'Profesional A'),(2,12,'Profesional B')").update();
        jdbc.sql("INSERT INTO service_category VALUES(1,'Belleza')").update();
        jdbc.sql("INSERT INTO service VALUES(1,'Corte',1),(2,'Masaje',1)").update();
        return ds;
    }
    private static void visit(JdbcClient jdbc,long id,long customer,long employee,long service,String date,long price,String state) {
        var start=LocalDateTime.parse(date);
        jdbc.sql("INSERT INTO appointment VALUES(?,?,?,?,?,?,?,?,NULL)").params(id,customer,employee,service,start,start.plusMinutes(30),price,state).update();
    }
    private static Jwt jwt(String subject){return Jwt.withTokenValue(subject).header("alg","none").subject(subject).build();}
}
