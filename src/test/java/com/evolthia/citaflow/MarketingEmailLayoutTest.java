package com.evolthia.citaflow;

import jakarta.mail.internet.MimeMessage;
import jakarta.mail.internet.MimeMultipart;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class MarketingEmailLayoutTest {
    @Test void footerContainsClearUnsubscribeInBothMimeAlternativesAndHeader() throws Exception {
        var graph = mock(GraphMail.class);
        when(graph.enabled()).thenReturn(true);
        var registry = mock(TenantRegistry.class);
        var company = new PlatformController.Company(1, "alpha", "Alpha", "UTC", "COP", "citaflow_tenant_alpha", true);
        var url = "https://citaflow.evolthia.com/api/v1/public/alpha/marketing-unsubscribe?token=fixture";
        var mail = new AppointmentEmails(graph, registry, "", 587, "", "");
        try {
            mail.sendCampaign(company, "fixture@example.test", "Oferta de prueba", "Mensaje comercial", null, url);
            var capture = org.mockito.ArgumentCaptor.forClass(MimeMessage.class);
            verify(graph).send(eq("info@evolthia.com"),capture.capture());
            var message = capture.getValue();
            assertEquals("<"+url+">",message.getHeader("List-Unsubscribe",null));
            var alternatives=(MimeMultipart)message.getContent();
            String text=alternatives.getBodyPart(0).getContent().toString();
            var related=(MimeMultipart)alternatives.getBodyPart(1).getContent();
            String html=related.getBodyPart(0).getContent().toString();
            assertTrue(text.indexOf("Dejar de recibir publicidad")>text.indexOf("Powered by Evolthia"));
            assertTrue(html.indexOf("Dejar de recibir publicidad")>html.indexOf("Powered by Evolthia"));
            assertTrue(html.contains(url));
            assertFalse(html.contains("Si no deseas recibir más campañas"));
            assertFalse(html.contains("display:inline-block;padding:13px 20px"));
        } finally { mail.close(); }
    }
    @Test void transactionalCallToActionRemainsUnchanged() {
        String html=EmailLayout.render("Cita","Mensaje",0,"https://example.test","Abrir CitaFlow",List.of(),null,null);
        assertTrue(html.contains("display:inline-block;padding:13px 20px"));
        assertFalse(html.contains(EmailLayout.MARKETING_UNSUBSCRIBE));
    }
}
