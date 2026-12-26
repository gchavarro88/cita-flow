package com.evolthia.citaflow;

import java.time.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import static org.junit.jupiter.api.Assertions.*;
import static com.evolthia.citaflow.RenewalNotices.Outcome.*;

class RenewalNoticesTest {
    private static final Instant END = Instant.parse("2030-03-15T04:00:00Z");
    private static final String ZONE = "America/Bogota";

    @Test void windowsAndLocalDate() {
        var trial = Memberships.Period.trialAt(END.minus(Duration.ofDays(30)));
        for (int d : new int[]{8, 7, 6, 4, 3, 2, 1, 0, -1}) {
            var sub = trial.view(ZONE, END.minus(Duration.ofDays(d)));
            Integer expected = d > 7 ? null : Integer.valueOf(d > 3 ? 7 : d > 1 ? 3 : Math.max(d, 0));
            assertEquals(expected, sub.renewalThreshold());
        }
        assertNull(new Memberships.Period("FREE", END, null, false).view(ZONE, END).renewalThreshold());
        var now = END.minus(Duration.ofHours(5));
        assertTrue(trial.view(ZONE, now).dueToday());
        assertFalse(trial.view("UTC", now).dueToday());
        var message = RenewalNotices.message(new RenewalNotices.Candidate("Demo", trial.view(ZONE, now)));
        for (var text : new String[]{"Demo", "prueba gratuita", "Básico", "$29.900", "23:00", "573001490502"})
            assertTrue(message.contains(text), message);
        assertFalse(RenewalNotices.validEmail("bad@example.test,other@example.test"));
        assertFalse(RenewalNotices.validEmail("bad@example.test\r\nBcc: x@example.test"));
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "CF_RENEWAL_MYSQL_TEST", matches = "true")
    void isolatedMysql() throws Exception {
        var source = new DriverManagerDataSource("jdbc:mysql://127.0.0.1:49201/cf_renewal_test?sslMode=REQUIRED",
                "root", System.getenv("CF_RENEWAL_TEST_PASSWORD"));
        var db = JdbcClient.create(source);
        assertEquals(0, db.sql("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE()")
                .query(Integer.class).single(), "Use a fresh temporary database");
        Flyway.configure().dataSource(source).locations("classpath:db/master").load().migrate();
        var tx = new TransactionTemplate(new DataSourceTransactionManager(source));
        db.sql("""
                INSERT INTO company (slug,name,zone_id,currency,database_name,initial_admin_subject,status)
                VALUES ('alpha','Alpha','America/Bogota','COP','citaflow_tenant_alpha','admin','ACTIVE'),
                       ('beta','Beta','UTC','COP','citaflow_tenant_beta','other','ACTIVE')
                """).update();
        db.sql("INSERT INTO account(subject) VALUES ('admin'),('other'),('staff'),('customer')").update();
        db.sql("INSERT INTO membership VALUES (1,1,'COMPANY_ADMIN'),(2,2,'COMPANY_ADMIN'),(1,3,'EMPLOYEE'),(1,4,'CUSTOMER')").update();
        db.sql("INSERT INTO local_credential SELECT id, CONCAT(subject,'@example.test'), subject, 'fake', false FROM account").update();
        var trial = Memberships.Period.trialAt(END.minus(Duration.ofDays(30)));
        trial.save(db, 1);
        var now = END.minus(Duration.ofDays(5));
        var clock = Clock.fixed(now, ZoneOffset.UTC);
        var deliveries = new ConcurrentLinkedQueue<String>();
        RenewalNotices.Sender fake = (recipient, subject, body) -> {
            deliveries.add(recipient);
            assertTrue(body.contains(recipient.startsWith("admin") ? "Alpha" : "Beta"));
            return SENT;
        };
        try (var workers = Executors.newFixedThreadPool(4)) {
            var start = new CountDownLatch(1);
            var jobs = new java.util.ArrayList<Future<?>>();
            for (int n = 0; n < 4; n++) jobs.add(workers.submit(() -> {
                start.await();
                new RenewalNotices(db, tx, clock, fake).dispatch();
                return null;
            }));
            start.countDown();
            for (var job : jobs) job.get(15, TimeUnit.SECONDS);
        }
        new RenewalNotices(db, tx, clock, fake).dispatch();
        assertEquals(java.util.List.of("admin@example.test"), java.util.List.copyOf(deliveries));
        assertEquals(7, db.sql("SELECT threshold_days FROM membership_notice WHERE status='SENT'").query(Integer.class).single());
        trial.save(db, 2);
        var attempts = new AtomicInteger();
        RenewalNotices.Sender rejected = (recipient, subject, body) -> {
            assertEquals("other@example.test", recipient);
            attempts.incrementAndGet();
            return REJECTED;
        };
        for (int minute : new int[]{0, 1, 15, 20, 45, 90})
            new RenewalNotices(db, tx, Clock.offset(clock, Duration.ofMinutes(minute)), rejected).dispatch();
        assertEquals(3, attempts.get());
        assertEquals("FAILED", db.sql("SELECT status FROM membership_notice WHERE company_id=2 AND channel='EMAIL'")
                .query(String.class).single());
        new Memberships.Period("PREMIUM", now, END.plus(Duration.ofDays(30)), false).save(db, 1);
        new RenewalNotices(db, tx, Clock.fixed(END, ZoneOffset.UTC), fake).dispatch();
        assertEquals(java.util.List.of("admin@example.test", "other@example.test"), java.util.List.copyOf(deliveries));
        new RenewalNotices(db, tx, Clock.fixed(END.plus(Duration.ofDays(25)), ZoneOffset.UTC), fake).dispatch();
        assertEquals(3, deliveries.size());
        assertEquals(2, db.sql("SELECT COUNT(*) FROM membership_notice WHERE company_id=1 AND status='SENT'")
                .query(Integer.class).single());
        var uncertain = new AtomicInteger();
        var atThree = Clock.fixed(END.plus(Duration.ofDays(27)), ZoneOffset.UTC);
        for (int i = 0; i < 2; i++) {
            new RenewalNotices(db, tx, atThree, (recipient, subject, body) -> {
                uncertain.incrementAndGet();
                return UNKNOWN;
            }).dispatch();
        }
        assertEquals(1, uncertain.get());
        assertEquals(1, db.sql("SELECT COUNT(*) FROM membership_notice WHERE status='REVIEW'").query(Integer.class).single());
        db.sql("UPDATE account SET enabled=false WHERE id=1").update();
        new RenewalNotices(db, tx, Clock.fixed(END.plus(Duration.ofDays(29)), ZoneOffset.UTC), fake).dispatch();
        assertEquals(3, deliveries.size());
        assertEquals(1, db.sql("SELECT COUNT(*) FROM membership_notice WHERE reason='NO_VALID_ADMIN'").query(Integer.class).single());
    }
}
