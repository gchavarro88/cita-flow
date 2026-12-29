package com.evolthia.citaflow;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class WhatsAppTemplatesTest {
    private final ObjectMapper json = new ObjectMapper();

    private WhatsAppBookings bookings(String reminderTemplate, String image) {
        // No live transport: only inspect the constructed payload and config.
        return new WhatsAppBookings(null, null, json, true, "v25.0", "1566311883228072",
                "dummy-token", "citaflow_reserva_agendada_v2", "es_CO", "", true,
                reminderTemplate, "es_CO", image, true, "citaflow_estado_cita_v1", "es_CO");
    }

    @Test void bookingUsesElevenPositionalBodyParametersAndNoButtons() {
        var service = bookings("citaflow_recordatorio_cita_v1", "");
        var company = new PlatformController.Company(1L, "master-barber", "Master Barber",
                "America/Bogota", "COP", "tenant_test", true);
        var appointment = new WhatsAppBookings.Appointment("Ana", "ana@example.com", "573001234567",
                "Daniel", Instant.parse("2026-12-24T21:30:00Z"), Instant.parse("2026-12-24T22:30:00Z"));
        var payload = json.valueToTree(service.bookingPayload(company, 50L, "573001234567", appointment));
        assertEquals("573001234567", payload.path("to").asText());
        var template = payload.path("template");
        assertEquals("citaflow_reserva_agendada_v2", template.path("name").asText());
        assertEquals("es_CO", template.path("language").path("code").asText());
        var components = template.path("components");
        assertEquals(1, components.size());
        assertEquals("body", components.get(0).path("type").asText());
        var params = components.get(0).path("parameters");
        assertEquals(11, params.size());
        assertEquals("Ana", params.get(0).path("text").asText());
        assertEquals("Master Barber", params.get(1).path("text").asText());
        assertEquals("Daniel", params.get(2).path("text").asText());
        assertEquals("50", params.get(3).path("text").asText());
        assertTrue(params.get(4).path("text").asText().contains("diciembre"));
        assertEquals("16:30 a 17:30", params.get(5).path("text").asText());
        assertEquals("America/Bogota", params.get(6).path("text").asText());
        var actions = List.of("CONFIRM", "CANCEL", "RESCHEDULE");
        for (int i = 0; i < actions.size(); i++) {
            assertEquals("https://citaflow.evolthia.com/?company=master-barber#manage&number=50&email=ana%40example.com&action=" + actions.get(i),
                    params.get(7 + i).path("text").asText());
        }
        assertEquals("Master Barber", params.get(10).path("text").asText());
    }

    @Test void reminderUsesOnlyOneBodyParameterEvenWithLegacyImageSetting() {
        var service = bookings("citaflow_recordatorio_cita_v1", "https://example.com/old.png");
        assertTrue(service.remindersConfigured());
        var payload = json.valueToTree(service.reminderPayload("573001234567", "Hola, Ana.\nTu cita es mañana."));
        var template = payload.path("template");
        assertEquals("citaflow_recordatorio_cita_v1", template.path("name").asText());
        assertEquals("es_CO", template.path("language").path("code").asText());
        var components = template.path("components");
        assertEquals(1, components.size());
        assertEquals("body", components.get(0).path("type").asText());
        var params = components.get(0).path("parameters");
        assertEquals(1, params.size());
        assertEquals("Hola, Ana. Tu cita es mañana.", params.get(0).path("text").asText());
    }
}
