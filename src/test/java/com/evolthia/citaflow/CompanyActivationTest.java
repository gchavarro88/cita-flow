package com.evolthia.citaflow;

import java.sql.*;
import java.time.Instant;
import java.util.*;
import java.io.ByteArrayInputStream;
import javax.imageio.ImageIO;
import com.google.zxing.*;
import com.google.zxing.common.HybridBinarizer;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.server.ResponseStatusException;
import com.evolthia.citaflow.persistence.master.CompanyRepository;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class CompanyActivationTest {
    private PlatformController.Company company(String slug) {
        return new PlatformController.Company(1L, slug, "Test <Business>", "America/Bogota", "COP", "citaflow_tenant_test", true);
    }

    @Test void groupsDistinguishKnownDemoAndUnknownReality() {
        assertEquals("ZERO", CompanyActivation.group(0, false));
        assertEquals("STARTING", CompanyActivation.group(1, false));
        assertEquals("STARTING", CompanyActivation.group(4, false));
        assertEquals("ACTIVE", CompanyActivation.group(5, false));
        assertEquals("DEMO", CompanyActivation.group(500, true));
    }

    @Test void readOnlyChecklistReflectsRealConfigurationAndSeparateTenants() throws Exception {
        try (var alpha = DriverManager.getConnection("jdbc:h2:mem:activation_alpha;MODE=MySQL");
             var beta = DriverManager.getConnection("jdbc:h2:mem:activation_beta;MODE=MySQL")) {
            for (var conn : List.of(alpha, beta)) try (var s = conn.createStatement()) {
                s.execute("CREATE TABLE appointment(id BIGINT PRIMARY KEY)");
                s.execute("CREATE TABLE company_profile(id INT PRIMARY KEY, contact_email VARCHAR(100),contact_phone VARCHAR(50),address VARCHAR(100),logo_type VARCHAR(50),logo_data BLOB,instagram_url VARCHAR(200),facebook_url VARCHAR(200),tiktok_url VARCHAR(200),visual_theme VARCHAR(30))");
                s.execute("CREATE TABLE service(id INT PRIMARY KEY, price DECIMAL, duration_minutes INT)");
                s.execute("CREATE TABLE employee(id INT PRIMARY KEY,active BOOLEAN)");
                s.execute("CREATE TABLE employee_service(employee_id INT,service_id INT)");
                s.execute("CREATE TABLE employee_schedule(employee_id INT,starts TIME,ends TIME)");
            }
            try (var s = alpha.createStatement()) {
                s.execute("INSERT INTO appointment VALUES (1),(2),(3),(4)");
                s.execute("INSERT INTO company_profile(id,contact_phone,visual_theme) VALUES (1,'123','nails')");
                s.execute("INSERT INTO service VALUES (1,10000,60),(2,0,30)");
                s.execute("INSERT INTO employee VALUES (1,TRUE),(2,FALSE)");
                s.execute("INSERT INTO employee_service VALUES (1,1),(2,2)");
                s.execute("INSERT INTO employee_schedule VALUES (1,'09:00','09:30')");
            }
            var first = CompanyActivation.read(alpha, company("alpha"), false);
            assertEquals(4, first.count()); assertEquals("STARTING", first.group());
            assertEquals("nails", first.sector()); assertNull(first.qr());
            assertTrue(first.evidence().contains("no existe marca"));
            assertFalse(first.checklist().stream().filter(c -> c.label().equals("Servicios asignados")).findFirst().orElseThrow().complete());
            assertFalse(first.checklist().stream().filter(c -> c.label().equals("Horarios de atención")).findFirst().orElseThrow().complete());
            try (var s = alpha.createStatement()) {
                s.execute("INSERT INTO appointment VALUES (5)");
                s.execute("INSERT INTO employee_service VALUES (1,2)");
                s.execute("UPDATE employee_schedule SET ends='10:30'");
            }
            var ready = CompanyActivation.read(alpha, company("alpha"), true);
            assertEquals("ACTIVE", ready.group());
            assertTrue(ready.checklist().stream().filter(CompanyActivation.Check::required).allMatch(CompanyActivation.Check::complete));
            assertTrue(ready.checklist().stream().anyMatch(c -> !c.required() && !c.complete()));
            var empty = CompanyActivation.read(beta, company("beta"), false);
            assertEquals("ZERO", empty.group()); assertEquals(0, empty.count());
            var demo = CompanyActivation.read(alpha, company("master-barber"), false);
            assertTrue(demo.demo()); assertEquals("DEMO", demo.group());
            assertEquals(5, CompanyActivation.read(alpha, company("alpha"), false).count());
            assertEquals(0, CompanyActivation.read(beta, company("beta"), false).count());
        }
    }

    @Test void exactQrAndPreviewBoundToCompanyRecipientAndCurrentContent() throws Exception {
        var c = company("alpha");
        var url = CompanyActivation.link(c.slug());
        var img = ImageIO.read(new ByteArrayInputStream(CompanyActivation.qrBytes(url)));
        var pixels = img.getRGB(0,0,img.getWidth(),img.getHeight(),null,0,img.getWidth());
        var decoded = new MultiFormatReader().decode(new BinaryBitmap(new HybridBinarizer(
            new RGBLuminanceSource(img.getWidth(),img.getHeight(),pixels))));
        assertEquals(url, decoded.getText());
        var view = new CompanyActivation.View(0, "ZERO", false, "", url, "nails",
                List.of(new CompanyActivation.Check("Servicios", false, true, "Crea servicios")), null, null);
        var preview = CompanyActivation.preview(c, view, "admin@example.test", "Admin");
        assertTrue(preview.text().contains("Crea servicios"));
        assertTrue(preview.text().contains(url)); assertTrue(preview.qr().startsWith("data:image/png;base64,"));
        var confirmations = new CompanyActivation.Confirmations();
        var now = Instant.parse("2026-12-30T10:00:00Z");
        var issued = confirmations.issue(c.slug(),"platform",preview,now);
        var changed = CompanyActivation.preview(c, view, "other@example.test", "Admin");
        assertThrows(ResponseStatusException.class, () -> confirmations.consume(c.slug(),"platform",changed,issued.confirmation(),now));
        assertThrows(ResponseStatusException.class, () -> confirmations.consume("beta","platform",preview,issued.confirmation(),now));
        assertThrows(ResponseStatusException.class, () -> confirmations.consume(c.slug(),"other",preview,issued.confirmation(),now));
        confirmations.consume(c.slug(),"platform",preview,issued.confirmation(),now);
        assertThrows(ResponseStatusException.class, () -> confirmations.consume(c.slug(),"platform",preview,issued.confirmation(),now));
        var expired=confirmations.issue(c.slug(),"platform",preview,now);
        assertThrows(ResponseStatusException.class, () -> confirmations.consume(c.slug(),"platform",preview,expired.confirmation(),now.plusSeconds(601)));
        String html = EmailLayout.render(preview.subject(),preview.text(),1,url,"Abrir CitaFlow",List.of(),c.name(),null);
        assertTrue(html.contains("cid:template-image-0")); assertTrue(html.contains("Test &lt;Business&gt;"));
        assertFalse(html.contains("Test <Business>"));
        var demo = new CompanyActivation.View(0,"DEMO",true,"",url,"nails",List.of(),null,null);
        assertThrows(ResponseStatusException.class, () -> CompanyActivation.preview(c,demo,"admin@example.test","Admin"));
    }

    @Test void masterBarberSupportsManualAdministratorEmailsWithoutChangingDemoGroup() {
        var c = company("master-barber");
        var url = CompanyActivation.link(c.slug());
        var view = new CompanyActivation.View(90,"DEMO",true,"",url,"barber",List.of(),null,null);
        var remind = CompanyActivation.preview(c,view,"master@example.test","Admin");
        var flyer = CompanyActivation.flyerPreview(c,view,"master@example.test","Admin");
        assertEquals("master@example.test",remind.recipient());
        assertEquals("master@example.test",flyer.recipient());
        assertEquals(url,remind.link());
        assertEquals(url,flyer.link());
        assertFalse(remind.text().contains("varias citas registradas"));
        assertEquals("DEMO",CompanyActivation.group(90,true));
        assertThrows(ResponseStatusException.class,()->CompanyActivation.flyerPreview(company("alpha"),view,"admin@example.test","Admin"));
    }

    private String flyer(String url) throws Exception {
        var image = new java.awt.image.BufferedImage(1080,1350,java.awt.image.BufferedImage.TYPE_INT_RGB);
        var graphics = image.createGraphics();
        graphics.setColor(java.awt.Color.WHITE);graphics.fillRect(0,0,1080,1350);
        var qr = ImageIO.read(new ByteArrayInputStream(CompanyActivation.qrBytes(url)));
        graphics.setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION, java.awt.RenderingHints.VALUE_INTERPOLATION_NEAREST_NEIGHBOR);
        graphics.drawImage(qr,625,844,384,384,null);graphics.dispose();
        var bytes = new java.io.ByteArrayOutputStream();
        ImageIO.write(image,"PNG",bytes);
        return Base64.getEncoder().encodeToString(bytes.toByteArray());
    }

    @Test void verifiesFlyerQrRejectsOtherTenantAndBindsSeparatePreview() throws Exception {
        var company = company("alpha");
        var url = CompanyActivation.link(company.slug());
        var view = new CompanyActivation.View(0,"ZERO",false,"",url,"nails",List.of(),null,null);
        assertTrue(CompanyActivation.validateFlyer(flyer(url),url).length>0);
        assertThrows(ResponseStatusException.class,()->CompanyActivation.validateFlyer(flyer(CompanyActivation.link("beta")),url));
        assertThrows(ResponseStatusException.class,()->CompanyActivation.validateFlyer("invalid",url));
        var flyer=CompanyActivation.flyerPreview(company,view,"admin@example.test","Admin");
        assertTrue(flyer.text().contains("Campañas"));
        assertTrue(flyer.text().contains(url));
        var reminder=CompanyActivation.preview(company,view,"admin@example.test","Admin");
        var confirmations=new CompanyActivation.Confirmations();
        var now=Instant.now();
        var issued=confirmations.issue("alpha","platform",flyer,now);
        assertThrows(ResponseStatusException.class,()->confirmations.consume("alpha","platform",reminder,issued.confirmation(),now));
        confirmations.consume("alpha","platform",flyer,issued.confirmation(),now);
        assertThrows(ResponseStatusException.class,()->confirmations.consume("alpha","platform",flyer,issued.confirmation(),now));
    }

    @Test void rejectsNonSuperAdminBeforeTenantLookupAndRequiresConfirmation() {
        var companies = mock(CompanyRepository.class);
        var registry = mock(TenantRegistry.class);
        var emails = mock(AppointmentEmails.class);
        var controller = new PlatformController(null, registry, null, companies, null,
            "platform-admin", null, emails, "external");
        var employee = Jwt.withTokenValue("token").header("alg","none").subject("employee").build();
        var platform = Jwt.withTokenValue("token").header("alg","none").subject("platform-admin").build();
        assertEquals(403,assertThrows(ResponseStatusException.class,()->controller.activation("alpha",employee,true)).getStatusCode().value());
        assertEquals(403,assertThrows(ResponseStatusException.class,()->controller.previewSetupReminder("alpha",employee)).getStatusCode().value());
        assertEquals(400,assertThrows(ResponseStatusException.class,()->controller.sendSetupReminder("alpha",platform,new PlatformController.ReminderConfirmation("x",false))).getStatusCode().value());
        assertEquals(403,assertThrows(ResponseStatusException.class,()->controller.previewActivationFlyer("alpha",employee)).getStatusCode().value());
        assertEquals(400,assertThrows(ResponseStatusException.class,()->controller.sendActivationFlyer("alpha",platform,new PlatformController.FlyerConfirmation("x",false,"fake"))).getStatusCode().value());
        verifyNoInteractions(companies, registry, emails);
    }
}
