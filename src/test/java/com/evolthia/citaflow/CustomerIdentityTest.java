package com.evolthia.citaflow;

import java.util.*;
import java.util.concurrent.*;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;

class CustomerIdentityTest {
    @Test void canonicalInput() {
        assertEquals("ana@example.test", CustomerIdentity.normalize(" ANA@example.TEST "));
        assertNull(CustomerIdentity.normalize("  "));
        assertNull(CustomerIdentity.normalize(null));
        assertEquals("ana@example.test",new BookingService.Guest("Ana"," ANA@EXAMPLE.TEST ",null,false).email());
        assertEquals("ana@example.test",new OperationsController.CustomerUpdate("Ana"," ANA@EXAMPLE.TEST ",null).email());
    }

    @Test void optionalEmailAndValidContact() {
        try(var factory=jakarta.validation.Validation.buildDefaultValidatorFactory()) {
            var validator=factory.getValidator();
            assertTrue(validator.validate(new BookingService.Guest("Ana",null,"+573001234567",true)).isEmpty());
            assertTrue(validator.validate(new BookingService.Guest("Ana","ana@example.test",null,false)).isEmpty());
            assertFalse(validator.validate(new BookingService.Guest("Ana",null,null,false)).isEmpty());
            assertFalse(validator.validate(new BookingService.Guest("Ana",null,"+123",true)).isEmpty());
            assertFalse(validator.validate(new BookingService.Guest("Ana","ana@example.test","+123",true)).isEmpty());
            assertFalse(validator.validate(new BookingService.Guest("Ana","invalid",null,false)).isEmpty());
        }
    }

    @Test @EnabledIfEnvironmentVariable(named="CUSTOMER_ID_TEST_MYSQL",matches=".+")
    void phoneFallbackPreservesEmailAndSeparatesSharedNumbersConcurrently() throws Exception {
        var alpha=db("contact_alpha");var beta=db("contact_beta");migrate(alpha);migrate(beta);
        var a=JdbcClient.create(alpha);var b=JdbcClient.create(beta);
        var tx=new TransactionTemplate(new DataSourceTransactionManager(alpha));
        var pool=Executors.newFixedThreadPool(8);
        try {
            var calls=new ArrayList<Callable<Long>>();
            for(int i=0;i<24;i++) calls.add(()->tx.execute(s->CustomerIdentity.reserve(a,"ANA",null,"+573001234567")));
            var ids=new HashSet<Long>();for(var future:pool.invokeAll(calls)) ids.add(future.get());
            assertEquals(1,ids.size());long phoneOnly=ids.iterator().next();
            long promoted=tx.execute(s->CustomerIdentity.reserve(a,"ANA","ana@example.test","+573001234567"));
            assertEquals(phoneOnly,promoted);
            assertEquals("ana@example.test",a.sql("SELECT email FROM customer WHERE id=?").param(promoted).query(String.class).single());
            long other=tx.execute(s->CustomerIdentity.reserve(a,"BEATRIZ",null,"573001234567"));
            assertNotEquals(phoneOnly,other);
            long known=tx.execute(s->CustomerIdentity.reserve(a,"CARLOS","carlos@example.test","+573001234567"));
            assertEquals(known,tx.execute(s->CustomerIdentity.reserve(a,"CARLOS",null,"+573001234567")).longValue());
            assertEquals("carlos@example.test",a.sql("SELECT email FROM customer WHERE id=?").param(known).query(String.class).single());
            assertEquals(known,tx.execute(s->CustomerIdentity.reserve(a,"CARLOS"," CARLOS@EXAMPLE.TEST ","+573001234568")).longValue());
            assertEquals("+573001234568",a.sql("SELECT phone FROM customer WHERE id=?").param(known).query(String.class).single());
            CustomerIdentity.create(a,99L,"Cuenta vinculada","linked@example.test","+573001234567");
            long anonymous=tx.execute(s->CustomerIdentity.reserve(a,"Cuenta vinculada",null,"+573001234567"));
            assertTrue(a.sql("SELECT account_id FROM customer WHERE id=?").param(anonymous).query(Long.class).optional().isEmpty());
            a.sql("INSERT INTO customer(name,phone) VALUES ('ANA','+573001234567')").update();
            assertEquals(422,assertThrows(ResponseStatusException.class,()->tx.execute(s->CustomerIdentity.reserve(a,"ANA",null,"+573001234567"))).getStatusCode().value());
            assertEquals(1L,CustomerIdentity.reserve(b,"ANA",null,"+573001234567"));
            assertEquals(1L,b.sql("SELECT COUNT(*) FROM customer").query(Long.class).single());
        } finally {pool.shutdownNow();}
    }

    @Test @EnabledIfEnvironmentVariable(named="CUSTOMER_ID_TEST_MYSQL",matches=".+")
    void tenantMigrationPreservesReferencesAndConcurrentIdentity() throws Exception {
        var alpha=db("identity_alpha"); var beta=db("identity_beta");
        legacy(alpha); legacy(beta);
        var a=JdbcClient.create(alpha); var b=JdbcClient.create(beta);
        a.sql("INSERT INTO customer(id,name,email,phone) VALUES (1,'Ana anterior',' ANA@EXAMPLE.TEST ','123'),(2,'Ana nuevo','ana@example.test','456'),(3,'Sin correo',NULL,NULL),(4,'Otro sin correo','',NULL)").update();
        a.sql("INSERT INTO employee(id,account_id,name) VALUES (1,10,'Profesional')").update();
        a.sql("INSERT INTO service(id,name,price,duration_minutes) VALUES (1,'Servicio',100,30)").update();
        a.sql("INSERT INTO appointment(id,customer_id,employee_id,service_id,starts,ends,price,status) VALUES (1,1,1,1,'2027-01-01 10:00:00','2027-01-01 10:30:00',100,'CONFIRMED')").update();
        a.sql("INSERT INTO scheduled_reminder(customer_id,recipient_name,destination,channel,subject,body,scheduled_at) VALUES(1,'Ana antigua','ana@example.test','EMAIL','Test','Prueba','2027-01-01 09:00:00')").update();
        String campaign=UUID.randomUUID().toString();
        a.sql("INSERT INTO marketing_campaign(id,subject,body,created_by) VALUES(?,?,?,1)").params(campaign,"Test","Test").update();
        a.sql("INSERT INTO marketing_recipient(campaign_id,customer_id,destination,email_hash) VALUES(?,1,'ana@example.test',?)").params(campaign,MarketingCampaigns.hash("ana@example.test")).update();
        a.sql("INSERT INTO marketing_opt_out(email_hash) VALUES(?)").param(MarketingCampaigns.hash("ana@example.test")).update();
        b.sql("INSERT INTO customer(id,name,email) VALUES(1,'Otra empresa','ana@example.test')").update();
        migrate(alpha); migrate(beta);
        assertEquals(3L,a.sql("SELECT COUNT(*) FROM customer").query(Long.class).single());
        assertEquals(2L,a.sql("SELECT customer_id FROM appointment WHERE id=1").query(Long.class).single());
        assertEquals(2L,a.sql("SELECT customer_id FROM scheduled_reminder").query(Long.class).single());
        assertEquals(2L,a.sql("SELECT customer_id FROM marketing_recipient").query(Long.class).single());
        assertEquals(3L,a.sql("SELECT COUNT(*) FROM customer_email_merge_reference").query(Long.class).single());
        assertEquals("Ana anterior",a.sql("SELECT name FROM customer_email_merge_archive WHERE original_id=1").query(String.class).single());
        assertEquals(1L,a.sql("SELECT COUNT(*) FROM marketing_opt_out").query(Long.class).single());
        assertEquals(1L,CustomerIdentity.reserve(b,"Otra empresa actualizada","ANA@example.test","321"));
        assertEquals(2L,CustomerIdentity.reserve(a,"Ana actualizada"," ANA@example.test ","777"));
        assertEquals("Ana actualizada",a.sql("SELECT name FROM customer WHERE id=2").query(String.class).single());
        assertEquals("777",a.sql("SELECT phone FROM customer WHERE id=2").query(String.class).single());
        assertEquals("Otra empresa actualizada",b.sql("SELECT name FROM customer WHERE id=1").query(String.class).single());
        assertEquals(409,assertThrows(ResponseStatusException.class,()->CustomerIdentity.create(a,null,"Duplicado","ANA@example.test",null)).getStatusCode().value());
        assertEquals(409,assertThrows(ResponseStatusException.class,()->CustomerIdentity.update(a,3,"Duplicado","ANA@example.test",null)).getStatusCode().value());
        CustomerIdentity.create(a,null,"Tercero sin correo",null,null);
        long distinct=CustomerIdentity.reserve(a,"Ana actualizada","another@example.test","777");
        assertNotEquals(2L,distinct);
        CustomerIdentity.create(a,99L,"Cliente vinculado","verified@example.test","123");
        long linked=CustomerIdentity.reserve(a,"Otro","VERIFIED@example.test","999");
        assertEquals("Cliente vinculado",a.sql("SELECT name FROM customer WHERE id=?").param(linked).query(String.class).single());
        assertEquals(99L,a.sql("SELECT account_id FROM customer WHERE id=?").param(linked).query(Long.class).single());
        var tx=new TransactionTemplate(new DataSourceTransactionManager(alpha));
        var executor=Executors.newFixedThreadPool(8);
        try {
            var tasks=new ArrayList<Callable<Long>>();
            for(int i=0;i<24;i++){ final int n=i; tasks.add(()->tx.execute(s->CustomerIdentity.reserve(a,"Prueba "+n," race@EXAMPLE.test ","987"))); }
            var ids=new HashSet<Long>();
            for(var f:executor.invokeAll(tasks)) ids.add(f.get());
            assertEquals(1,ids.size());
            assertEquals(1L,a.sql("SELECT COUNT(*) FROM customer WHERE email='race@example.test'").query(Long.class).single());
        } finally { executor.shutdownNow(); }
        assertEquals(1L,a.sql("SELECT COUNT(*) FROM marketing_opt_out").query(Long.class).single());
    }

    @Test @EnabledIfEnvironmentVariable(named="CUSTOMER_ID_TEST_MYSQL",matches=".+")
    void migrationRefusesToMergeDifferentLinkedAccounts() {
        var ds=db("identity_conflict"); legacy(ds);
        var jdbc=JdbcClient.create(ds);
        jdbc.sql("INSERT INTO customer(account_id,name,email) VALUES(1,'Cuenta A','same@example.test'),(2,'Cuenta B','SAME@example.test')").update();
        assertThrows(Exception.class,()->migrate(ds));
        assertEquals(2L,jdbc.sql("SELECT COUNT(*) FROM customer").query(Long.class).single());
        assertEquals(0L,jdbc.sql("SELECT COUNT(*) FROM customer_email_merge_archive").query(Long.class).single());
    }

    private DriverManagerDataSource db(String name) {
        String base=System.getenv("CUSTOMER_ID_TEST_MYSQL");
        var root=new DriverManagerDataSource(base,"root","email-id-test-only");
        var jdbc=JdbcClient.create(root);
        jdbc.sql("DROP DATABASE IF EXISTS "+name).update();
        jdbc.sql("CREATE DATABASE "+name+" CHARACTER SET utf8mb4").update();
        return new DriverManagerDataSource(base.replace("/mysql","/"+name),"root","email-id-test-only");
    }
    private void legacy(DriverManagerDataSource ds) {
        Flyway.configure().dataSource(ds).locations("classpath:db/tenant").target("16").load().migrate();
    }
    private void migrate(DriverManagerDataSource ds) {
        Flyway.configure().dataSource(ds).locations("classpath:db/tenant").load().migrate();
    }
}
