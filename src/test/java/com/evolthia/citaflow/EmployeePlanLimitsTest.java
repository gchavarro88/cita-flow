package com.evolthia.citaflow;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.UUID;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class EmployeePlanLimitsTest {
    @Test void boundariesAndLegacyPlan() {
        for (var plan : Memberships.PLANS) {
            int max = switch (plan.code()) {
                case "BASIC" -> 8;
                case "PREMIUM" -> 16;
                case "ULTIMATE" -> 50;
                default -> throw new AssertionError();
            };
            assertEquals(max, plan.maxEmployees());
            Memberships.requireEmployeeSeat(plan, 0, false);
            Memberships.requireEmployeeSeat(plan, max - 1, false);
            var error = assertThrows(Memberships.EmployeeLimit.class,
                    () -> Memberships.requireEmployeeSeat(plan, max, false));
            assertEquals(409, error.getStatusCode().value());
            assertEquals("EMPLOYEE_LIMIT", error.getBody().getProperties().get("code"));
            assertEquals(max, error.getBody().getProperties().get("limit"));
            Memberships.requireEmployeeSeat(plan, max + 2, true); // idempotent retries
        }
        assertEquals("BASIC", Memberships.planFor("FREE").code());
        assertEquals("BASIC", Memberships.planFor(null).code());
    }

    @Test void concurrentRegistrationsCountOwnerAndRemainTenantScoped() throws Exception {
        var ds = source();
        var master = JdbcClient.create(ds);
        master.sql("CREATE TABLE company(id BIGINT PRIMARY KEY, slug VARCHAR(50), status VARCHAR(20))").update();
        master.sql("CREATE TABLE subscription(company_id BIGINT PRIMARY KEY, plan_code VARCHAR(20), expires_at_utc TIMESTAMP)").update();
        master.sql("CREATE TABLE account(id BIGINT PRIMARY KEY, subject VARCHAR(50) UNIQUE)").update();
        master.sql("INSERT INTO company VALUES(1,'alpha','ACTIVE'),(2,'beta','ACTIVE')").update();
        master.sql("INSERT INTO subscription(company_id,plan_code) VALUES(1,'BASIC'),(2,'PREMIUM')").update();
        master.sql("INSERT INTO account VALUES(1,'owner'),(8,'eighth'),(9,'ninth')").update();

        var alphaDb = staffDatabase();
        var betaDb = staffDatabase();
        for (var id = 1L; id <= 7; id++) {
            alphaDb.sql("INSERT INTO employee(account_id,active) VALUES (?,?)").params(id, id != 2).update();
        }
        var registry = mock(TenantRegistry.class);
        when(registry.database("alpha_db")).thenReturn(new TenantRegistry.TenantDatabase(null, alphaDb, null));
        when(registry.database("beta_db")).thenReturn(new TenantRegistry.TenantDatabase(null, betaDb, null));
        var platform = new PlatformController(master, registry,
                new TransactionTemplate(new DataSourceTransactionManager(ds)), null, null, "", null, null, "local");
        var alpha = new PlatformController.Company(1,"alpha","Alpha","UTC","COP","alpha_db",true);
        var beta = new PlatformController.Company(2,"beta","Beta","UTC","COP","beta_db",true);
        var entered = new CountDownLatch(1);
        var attempted = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var eighth = executor.submit(() -> platform.withEmployeeSeat(alpha,"eighth", () -> {
                entered.countDown();
                try {
                    if (!release.await(5,TimeUnit.SECONDS)) throw new AssertionError("timeout");
                } catch (InterruptedException e) { throw new AssertionError(e); }
                return alphaDb.sql("INSERT INTO employee(account_id,active) VALUES(8,TRUE)").update();
            }));
            try {
                assertTrue(entered.await(5,TimeUnit.SECONDS));
                var ninth = executor.submit(() -> {
                    attempted.countDown();
                    return platform.withEmployeeSeat(alpha,"ninth", () -> {
                        fail("the callback must not run if the plan is full");
                        return -1;
                    });
                });
                assertTrue(attempted.await(5,TimeUnit.SECONDS));
                release.countDown();
                assertEquals(1,eighth.get(5,TimeUnit.SECONDS));
                assertInstanceOf(Memberships.EmployeeLimit.class,
                        assertThrows(ExecutionException.class, () -> ninth.get(5,TimeUnit.SECONDS)).getCause());
            } finally { release.countDown(); }
        }
        assertEquals(8L, alphaDb.sql("SELECT COUNT(*) FROM employee").query(Long.class).single());
        // Existing owner (including an administrator working personally) uses one seat only.
        assertEquals("retry", platform.withEmployeeSeat(alpha,"owner", () -> "retry"));
        // The same account may occupy a different tenant's seat, without affecting Alpha.
        platform.withEmployeeSeat(beta,"ninth", () -> betaDb.sql("INSERT INTO employee(account_id,active) VALUES(9,TRUE)").update());
        assertEquals(1L,betaDb.sql("SELECT COUNT(*) FROM employee").query(Long.class).single());
        assertEquals(8L,alphaDb.sql("SELECT COUNT(*) FROM employee").query(Long.class).single());
    }

    private static JdbcClient staffDatabase() {
        var db = JdbcClient.create(source());
        db.sql("CREATE TABLE employee(account_id BIGINT PRIMARY KEY, active BOOLEAN)").update();
        return db;
    }

    private static JdbcDataSource source() {
        var ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=5000");
        return ds;
    }
}
