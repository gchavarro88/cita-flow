package com.evolthia.citaflow;

import com.evolthia.citaflow.PlatformController.Access;
import com.evolthia.citaflow.PlatformController.Company;
import com.evolthia.citaflow.PlatformController.Role;
import jakarta.mail.MessagingException;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.util.*;
import java.time.*;
import java.util.concurrent.*;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class MarketingCampaignsTest {
    @Test void largePhotoReducedAndMetadataDiscarded() throws Exception {
        var photo = new BufferedImage(2600, 2200, BufferedImage.TYPE_INT_RGB);
        var random = new Random(0);
        for (int y=0; y<photo.getHeight(); y++) for (int x=0; x<photo.getWidth(); x++) photo.setRGB(x,y,random.nextInt());
        var bytes = new ByteArrayOutputStream();
        assertTrue(ImageIO.write(photo,"png",bytes));
        photo.flush();
        assertTrue(bytes.size() > 10 * 1024 * 1024);
        assertTrue(bytes.size() <= MarketingImage.MAX_UPLOAD);
        byte[] optimized = MarketingImage.optimize(new MockMultipartFile("image","test.png","image/png",bytes.toByteArray()));
        assertTrue(optimized.length <= MarketingImage.MAX_MAIL_BYTES);
        var decoded = ImageIO.read(new java.io.ByteArrayInputStream(optimized));
        assertNotNull(decoded);
        assertEquals(1600,decoded.getWidth());
        assertTrue(decoded.getHeight() < 1600);
        assertThrows(ResponseStatusException.class, () -> MarketingImage.optimize(new MockMultipartFile("image","bad.png","image/png","<svg/>".getBytes())));
        assertEquals(413, assertThrows(ResponseStatusException.class, () -> MarketingImage.optimize(
                new MockMultipartFile("image","big.png","image/png",new byte[MarketingImage.MAX_UPLOAD+1]))).getStatusCode().value());
    }

    @Test void normalizesValidCustomerEmailOnly() {
        assertEquals("alice@example.test", MarketingCampaigns.normalized(" ALICE@Example.Test "));
        for (String invalid : List.of("", "a", "a@b", "a@b.test, b@b.test", "Alice <a@b.test>", "a@b.test\r\nBcc: other@test.test"))
            assertNull(MarketingCampaigns.normalized(invalid));
        assertNull(MarketingCampaigns.normalized(null));
        assertTrue(MarketingCampaigns.token().matches(MarketingCampaigns.TOKEN_PATTERN));
    }

    @Test void controllerRestrictsEmployeeAndSuperAdminAndGetDoesNotUnsubscribe() {
        var platform = mock(PlatformController.class);
        var campaigns = mock(MarketingCampaigns.class);
        var controller = new MarketingCampaignController(platform,campaigns);
        Company company = company("alpha",1);
        Jwt admin = jwt("admin"), employee=jwt("employee"), superadmin=jwt("superadmin");
        when(platform.company("alpha",true)).thenReturn(company);
        when(platform.access(company,admin)).thenReturn(new Access(1L,List.of(Role.COMPANY_ADMIN)));
        when(platform.access(company,employee)).thenReturn(new Access(2L,List.of(Role.EMPLOYEE)));
        when(platform.access(company,superadmin)).thenReturn(new Access(null,List.of(Role.COMPANY_ADMIN)));
        var input = input(List.of(1L));
        controller.view("alpha",admin);
        verify(campaigns).view(company);
        assertEquals(403,assertThrows(ResponseStatusException.class,()->controller.view("alpha",employee)).getStatusCode().value());
        assertEquals(403,assertThrows(ResponseStatusException.class,()->controller.send("alpha",employee,input,null)).getStatusCode().value());
        assertEquals(403,assertThrows(ResponseStatusException.class,()->controller.send("alpha",superadmin,input,null)).getStatusCode().value());
        assertEquals(403,assertThrows(ResponseStatusException.class,()->controller.send("alpha",jwt(DemoAccess.SUBJECT),input,null)).getStatusCode().value());
        verify(campaigns,never()).enqueue(any(),anyLong(),any(),any());
        String token = MarketingCampaigns.token();
        assertTrue(controller.confirm("alpha",token).getBody().contains("Confirmar baja"));
        verify(campaigns,never()).unsubscribe(any(),any());
        when(platform.registeredCompany("alpha",false)).thenReturn(company);
        when(campaigns.unsubscribe(company,token)).thenReturn(true);
        var mvc = org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(controller).build();
        try {
            mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/api/v1/public/alpha/marketing-unsubscribe")
                    .contentType("application/x-www-form-urlencoded").param("token",token))
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk())
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.content().string(org.hamcrest.Matchers.containsString("Ya no recibirás campañas")));
        } catch (Exception e) { throw new AssertionError(e); }
        verify(campaigns).unsubscribe(company,token);
    }

    @Test @EnabledIfEnvironmentVariable(named="MARKETING_TEST_MYSQL", matches=".+")
    void mysqlQueueHistoryIsolationOptOutAndFailures() throws Exception {
        var registry = mock(TenantRegistry.class);
        var mail = mock(AppointmentEmails.class);
        when(mail.configured()).thenReturn(true);
        var service = new MarketingCampaigns(masterPlans(),registry,mail);
        try {
            Company a=company("alpha",1), b=company("beta",2);
            var da=database("marketing_alpha"); var db=database("marketing_beta");
            when(registry.database(a.database())).thenReturn(da);
            when(registry.database(b.database())).thenReturn(db);
            JdbcClient ja=da.jdbc(), jb=db.jdbc();
            ja.sql("INSERT INTO customer VALUES (1,'Alice','alice@example.test'),(2,'Duplicate','ALICE@example.test'),(3,'No email',NULL),(4,'Bob','bob@example.test'),(5,'Carol','carol@example.test')").update();
            jb.sql("INSERT INTO customer VALUES (1,'Other tenant','other@example.test')").update();
            assertEquals(3L,service.view(a).customers().stream().filter(c->c.eligibility().equals("ELIGIBLE")).count());
            assertEquals(1, service.view(b).customers().size());
            assertThrows(ResponseStatusException.class, ()->service.enqueue(a,1,input(List.of(2L)),null));
            assertThrows(ResponseStatusException.class, ()->service.enqueue(a,1,input(List.of(999L)),null));
            assertTrue(service.view(a).campaigns().isEmpty());
            var campaign=input(List.of(1L,4L,5L));
            assertEquals(campaign.id(),service.enqueue(a,1,campaign,null));
            service.enqueue(a,1,campaign,null);
            assertEquals(1,service.view(a).campaigns().size());
            assertEquals(3,service.view(a).campaigns().getFirst().pending());
            assertTrue(service.view(b).campaigns().isEmpty());
            // Address changes between enqueue and delivery are omitted.
            ja.sql("UPDATE customer SET email='changed@example.test' WHERE id=5").update();
            doThrow(new MessagingException("synthetic provider failure")).when(mail)
                    .sendCampaign(eq(a),eq("bob@example.test"),anyString(),anyString(),isNull(),anyString());
            service.dispatchCompany(a,ja);
            service.dispatchCompany(a,ja);
            var result=service.view(a).campaigns().getFirst();
            assertEquals(1,result.accepted()); assertEquals(1,result.failed()); assertEquals(1,result.skipped()); assertEquals(0,result.pending());
            var url = org.mockito.ArgumentCaptor.forClass(String.class);
            verify(mail,times(1)).sendCampaign(eq(a),eq("alice@example.test"),anyString(),anyString(),isNull(),url.capture());
            verify(mail,times(1)).sendCampaign(eq(a),eq("bob@example.test"),anyString(),anyString(),isNull(),anyString());
            verify(mail,never()).sendCampaign(eq(a),eq("carol@example.test"),anyString(),anyString(),any(),anyString());
            String token=url.getValue().split("token=")[1];
            assertFalse(service.unsubscribe(b,token));
            assertTrue(service.unsubscribe(a,token));
            assertTrue(service.unsubscribe(a,token));
            assertEquals(2L,service.view(a).customers().stream().filter(c->c.eligibility().equals("OPTED_OUT")).count());
            assertThrows(ResponseStatusException.class,()->service.enqueue(a,1,input(List.of(1L)),null));
            assertEquals(1,service.view(a).campaigns().size());
            assertTrue(service.view(b).campaigns().isEmpty());
        } finally { service.close(); }
    }

    @Test void campaignQuotaResetsAtCompanyLocalMidnight() {
        var co = new Company(1, "alpha", "Alpha", "America/Bogota", "COP", "tenant_alpha", true);
        var previous = MarketingCampaigns.month(co, Instant.parse("2027-02-01T04:59:59.999999Z"));
        var next = MarketingCampaigns.month(co, Instant.parse("2027-02-01T05:00:00Z"));
        assertEquals(LocalDateTime.parse("2027-01-01T05:00"), previous.startUtc());
        assertEquals(LocalDateTime.parse("2027-02-01T05:00"), previous.endUtc());
        assertEquals(previous.endUtc(), next.startUtc());
        assertEquals(Instant.parse("2027-03-01T05:00:00Z"), next.resetsAt());
    }

    @Test void tenantQuotaCountsCampaignsAndRespectsPlanWithConcurrentFinalSlot() throws Exception {
        var registry = mock(TenantRegistry.class);
        var mail = mock(AppointmentEmails.class);
        when(mail.configured()).thenReturn(true);
        var master = masterPlans();
        var a = company("alpha", 1);
        var b = company("beta", 2);
        var da = h2Tenant();
        var db = h2Tenant();
        when(registry.database(a.database())).thenReturn(da);
        when(registry.database(b.database())).thenReturn(db);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var service = new MarketingCampaigns(master,registry,mail);
            try {
                var now = Instant.now();
                var month = MarketingCampaigns.month(a,now);
                // Historical campaigns outside the half-open window do not count.
                seedCampaign(da.jdbc(),month.startUtc().minusSeconds(1));
                seedCampaign(da.jdbc(),month.endUtc());
                for (int i=0;i<6;i++) seedCampaign(da.jdbc(),month.startUtc());
                assertEquals(6L,service.quota(a,da.jdbc(),now).used());
                assertEquals(7,service.quota(a,da.jdbc(),now).monthlyLimit());
                assertEquals(0L,service.quota(b,db.jdbc(),now).used());
                assertThrows(ResponseStatusException.class, ()->service.enqueue(a,1,input(List.of(999L)),null));
                assertEquals(6L,service.quota(a,da.jdbc(),now).used());
                var left = input(List.of(1L,2L)); var right = input(List.of(1L,2L));
                Callable<String> first = () -> tryCampaign(service,a,left);
                Callable<String> second = () -> tryCampaign(service,a,right);
                var f1=executor.submit(first); var f2=executor.submit(second);
                var results=List.of(f1.get(10,TimeUnit.SECONDS),f2.get(10,TimeUnit.SECONDS));
                assertEquals(1L,results.stream().filter("LIMIT"::equals).count());
                assertEquals(7L,service.quota(a,da.jdbc(),now).used());
                var winner=results.contains(left.id())?left:right;
                assertEquals(winner.id(),service.enqueue(a,1,winner,null));
                assertEquals(2L,da.jdbc().sql("SELECT COUNT(*) FROM marketing_recipient").query(Long.class).single());
                assertEquals(7L,service.quota(a,da.jdbc(),now).used());
                da.jdbc().sql("UPDATE marketing_recipient SET status='FAILED'").update();
                assertEquals(7L,service.quota(a,da.jdbc(),now).used());
                master.sql("UPDATE subscription SET plan_code='PREMIUM' WHERE company_id=1").update();
                assertEquals(8L,service.quota(a,da.jdbc(),now).remaining());
                master.sql("UPDATE subscription SET plan_code='ULTIMATE' WHERE company_id=1").update();
                assertEquals(43L,service.quota(a,da.jdbc(),now).remaining());
                assertEquals(15,service.quota(b,db.jdbc(),now).monthlyLimit());
            } finally { service.close(); }
        }
    }

    private static String tryCampaign(MarketingCampaigns service, Company company, MarketingCampaigns.Input input) {
        try { return service.enqueue(company,1,input,null); }
        catch (ResponseStatusException e) {
            assertEquals(409,e.getStatusCode().value());
            assertEquals("CAMPAIGN_LIMIT",e.getBody().getProperties().get("code"));
            return "LIMIT";
        }
    }

    private static void seedCampaign(JdbcClient jdbc, LocalDateTime at) {
        jdbc.sql("INSERT INTO marketing_campaign (id,subject,body,created_by,created_at) VALUES (?,?,?,1,?)")
                .params(UUID.randomUUID().toString(),"Test","Test",at).update();
    }

    private static JdbcClient masterPlans() {
        var ds = new DriverManagerDataSource("jdbc:h2:mem:plans-"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1","sa","");
        var jdbc=JdbcClient.create(ds);
        jdbc.sql("CREATE TABLE subscription (company_id BIGINT PRIMARY KEY, plan_code VARCHAR(24))").update();
        jdbc.sql("INSERT INTO subscription VALUES (1,'BASIC'),(2,'PREMIUM')").update();
        return jdbc;
    }

    private static TenantRegistry.TenantDatabase h2Tenant() {
        var ds = new DriverManagerDataSource("jdbc:h2:mem:marketing-"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1","sa","");
        var j=JdbcClient.create(ds);
        j.sql("CREATE TABLE customer(id BIGINT PRIMARY KEY,name VARCHAR(160),email VARCHAR(254))").update();
        j.sql("INSERT INTO customer VALUES (1,'Alice','alice@example.test'),(2,'Bob','bob@example.test')").update();
        j.sql("CREATE TABLE marketing_campaign(id VARCHAR(36) PRIMARY KEY,subject VARCHAR(200),body VARCHAR(5000), image_data BLOB,created_by BIGINT,created_at TIMESTAMP)").update();
        j.sql("CREATE TABLE marketing_recipient(campaign_id VARCHAR(36), customer_id BIGINT, destination VARCHAR(254), email_hash BINARY(32), status VARCHAR(16) DEFAULT 'PENDING', PRIMARY KEY(campaign_id,email_hash))").update();
        j.sql("CREATE TABLE marketing_opt_out(email_hash BINARY(32) PRIMARY KEY)").update();
        j.sql("CREATE ALIAS IF NOT EXISTS HEX FOR 'com.evolthia.citaflow.MarketingCampaignsTest.hex'").update();
        j.sql("CREATE TABLE marketing_campaign_guard(id TINYINT PRIMARY KEY)").update();
        j.sql("INSERT INTO marketing_campaign_guard VALUES(1)").update();
        var tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        tx.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_READ_COMMITTED);
        return new TenantRegistry.TenantDatabase(null,j,tx);
    }

    public static String hex(byte[] bytes) { return HexFormat.of().formatHex(bytes); }

    private static TenantRegistry.TenantDatabase database(String name) {
        String base=System.getenv("MARKETING_TEST_MYSQL");
        var root=new DriverManagerDataSource(base,"root","marketing-test-only");
        var admin=JdbcClient.create(root);
        admin.sql("CREATE DATABASE IF NOT EXISTS "+name).update();
        var data=new DriverManagerDataSource(base.replace("/mysql","/"+name),"root","marketing-test-only");
        var jdbc=JdbcClient.create(data);
        jdbc.sql("DROP TABLE IF EXISTS marketing_campaign_guard").update();
        jdbc.sql("DROP TABLE IF EXISTS marketing_recipient").update();
        jdbc.sql("DROP TABLE IF EXISTS marketing_campaign").update();
        jdbc.sql("DROP TABLE IF EXISTS marketing_opt_out").update();
        jdbc.sql("DROP TABLE IF EXISTS customer").update();
        jdbc.sql("CREATE TABLE customer(id BIGINT PRIMARY KEY,name VARCHAR(160),email VARCHAR(254))").update();
        new ResourceDatabasePopulator(new ClassPathResource("db/tenant/V16__marketing_campaigns.sql"),
                new ClassPathResource("db/tenant/V21__marketing_campaign_quota.sql")).execute(data);
        return new TenantRegistry.TenantDatabase(null,jdbc,new TransactionTemplate(new DataSourceTransactionManager(data)));
    }
    private static Company company(String name,long id) {return new Company(id,name,name,"UTC","COP","citaflow_tenant_"+name,true);}
    private static Jwt jwt(String name){return Jwt.withTokenValue(name).header("alg","none").subject(name).build();}
    private static MarketingCampaigns.Input input(List<Long> ids){return new MarketingCampaigns.Input(UUID.randomUUID().toString(),"Promoción","Mensaje de prueba",ids,true);}
}
