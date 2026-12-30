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
                reminderTemplate, "es_CO", image, "", "", false, "citaflow_estado_cita_v1", "es_CO");
    }

    @Test void phoneOnlyBookingLinksContainCodeWithoutEmail() {
        var service=bookings("citaflow_recordatorio_cita_v1", "");
        var company=new PlatformController.Company(1L,"master-barber","Master Barber","America/Bogota","COP","tenant_test",true);
        var appointment=new WhatsAppBookings.Appointment("Ana",null,"573001234567","Daniel",Instant.parse("2026-12-24T21:30:00Z"),Instant.parse("2026-12-24T22:30:00Z"));
        var params=json.valueToTree(service.bookingPayload(company,50L,"573001234567",appointment,"Ab1Cd2")).path("template").path("components").get(0).path("parameters");
        assertTrue(params.get(7).path("text").asText().contains("&token=Ab1Cd2&action=CONFIRM"));
        assertFalse(params.get(7).path("text").asText().contains("email="));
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

    private WhatsAppBookings legacy(String secret, String image) {
        return new WhatsAppBookings(null, null, json, true, "v25.0", "1596045063584174",
                "dummy-token", "citaflow_reserva_agendada_v1", "es_CO", secret, true,
                "citaflow_recordatorio_cita_v1", "es_CO", image, "", "", false, "citaflow_estado_cita_v1", "es_CO");
    }

    @Test void legacyBookingUsesEightParametersAndSixSignedQuickReplies() throws Exception {
        var service = legacy("unit-test-only-secret", "");
        var company = new PlatformController.Company(1L, "master-barber", "Master Barber",
                "America/Bogota", "COP", "tenant_test", true);
        var appointment = new WhatsAppBookings.Appointment("Ana", "ana@example.com", "573001234567",
                "Daniel", Instant.parse("2026-12-24T21:30:00Z"), Instant.parse("2026-12-24T22:30:00Z"));
        var template = json.valueToTree(service.bookingPayload(company, 50L, "573001234567", appointment)).path("template");
        assertEquals("citaflow_reserva_agendada_v1", template.path("name").asText());
        var components = template.path("components");
        assertEquals(7, components.size());
        assertEquals(8, components.get(0).path("parameters").size());
        assertEquals("Master Barber", components.get(0).path("parameters").get(7).path("text").asText());
        var actions = List.of("CONFIRM", "RESCHEDULE", "CANCEL", "GOOGLE", "MICROSOFT", "CALENDAR");
        for (int i = 0; i < actions.size(); i++) {
            var button = components.get(i + 1);
            assertEquals("quick_reply", button.path("sub_type").asText());
            assertEquals(Integer.toString(i), button.path("index").asText());
            String action = "master-barber:50:" + actions.get(i);
            var mac = javax.crypto.Mac.getInstance("HmacSHA256");
            mac.init(new javax.crypto.spec.SecretKeySpec("unit-test-only-secret".getBytes(java.nio.charset.StandardCharsets.UTF_8), "HmacSHA256"));
            String signature = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(
                    mac.doFinal(("citaflow:booking-button:" + action + ":573001234567").getBytes(java.nio.charset.StandardCharsets.UTF_8)));
            assertEquals(action + ":" + signature, button.path("parameters").get(0).path("payload").asText());
        }
    }

    @Test void legacyReminderUsesImageAndOneBodyParameter() {
        var service = legacy("unit-test-only-secret", "");
        var components = json.valueToTree(service.reminderPayload("573001234567", "Hola, Ana.")).path("template").path("components");
        assertTrue(service.remindersConfigured());
        assertEquals(2, components.size());
        assertEquals("header", components.get(0).path("type").asText());
        assertEquals("https://citaflow.evolthia.com/api/v1/public/branding/whatsapp-reminder.png",
                components.get(0).path("parameters").get(0).path("image").path("link").asText());
        assertEquals("body", components.get(1).path("type").asText());
        assertEquals(1, components.get(1).path("parameters").size());
    }

    @Test void approvedUtilityReminderHasSixBodyFieldsAndLeavesBookingAndGeneralReminderIntact() {
        var service = new WhatsAppBookings(null, null, json, true, "v25.0", "1596045063584174",
                "dummy-token", "citaflow_reserva_agendada_v1", "es_CO", "unit-test-only-secret", true,
                "citaflow_recordatorio_cita_v1", "es_CO", "", "citaflow_recordatorio_reserva_v2", "", false, "citaflow_estado_cita_v1", "es_CO");
        var company = new PlatformController.Company(1L, "master-barber", "Master Barber",
                "America/Bogota", "COP", "tenant_test", true);
        var start = Instant.parse("2026-12-30T15:00:00Z");
        assertTrue(service.appointmentReminderConfigured());
        var payload = json.valueToTree(service.appointmentReminderPayload("573001234567", company, 181L,
                "Ana", "Corte de cabello", start));
        var template = payload.path("template");
        assertEquals("citaflow_recordatorio_reserva_v2", template.path("name").asText());
        assertEquals("es_CO", template.path("language").path("code").asText());
        assertEquals(1, template.path("components").size());
        var body = template.path("components").get(0);
        assertEquals("body", body.path("type").asText());
        var parameters = body.path("parameters");
        assertEquals(6, parameters.size());
        var expected = List.of("Ana", "Master Barber", "30 de diciembre de 2026", "10:00", "Corte de cabello", "181");
        for (int i = 0; i < expected.size(); i++) assertEquals(expected.get(i), parameters.get(i).path("text").asText());
        var booking = new WhatsAppBookings.Appointment("Ana", "ana@example.com", "573001234567",
                "Daniel", start, start.plusSeconds(3600));
        var existing = json.valueToTree(service.bookingPayload(company, 181L, "573001234567", booking)).path("template");
        assertEquals("citaflow_reserva_agendada_v1", existing.path("name").asText());
        assertEquals(7, existing.path("components").size());
        var general = json.valueToTree(service.reminderPayload("573001234567", "General")).path("template");
        assertEquals("citaflow_recordatorio_cita_v1", general.path("name").asText());
        assertEquals(2, general.path("components").size());
        assertFalse(legacy("unit-test-only-secret", "").appointmentReminderConfigured());
    }

    @Test void approvedReservationLinksKeepBothRemindersAndLegacyReplySupport() {
        var service = new WhatsAppBookings(null, null, json, true, "v25.0", "1596045063584174",
                "dummy-token", "citaflow_reserva_enlaces_v3", "es_CO", "unit-test-only-secret", true,
                "citaflow_recordatorio_cita_v1", "es_CO", "", "citaflow_recordatorio_reserva_v2", "", false, "citaflow_estado_cita_v1", "es_CO");
        var company = new PlatformController.Company(1L, "master-barber", "Master Barber",
                "America/Bogota", "COP", "tenant_test", true);
        var start = Instant.parse("2026-12-30T15:00:00Z");
        var appointment = new WhatsAppBookings.Appointment("Ana", "ana@example.com", "573001234567",
                "Daniel", start, start.plusSeconds(3600));
        var template = json.valueToTree(service.bookingPayload(company, 50L, "573001234567", appointment)).path("template");
        assertEquals("citaflow_reserva_enlaces_v3", template.path("name").asText());
        assertEquals("es_CO", template.path("language").path("code").asText());
        assertEquals(1, template.path("components").size());
        var params = template.path("components").get(0).path("parameters");
        assertEquals(11, params.size());
        var expected = List.of("Ana", "Master Barber", "Daniel", "50", "miércoles 30 de diciembre de 2026",
                "10:00 a 11:00", "America/Bogota",
                "https://citaflow.evolthia.com/?company=master-barber#manage&number=50&email=ana%40example.com&action=CONFIRM",
                "https://citaflow.evolthia.com/?company=master-barber#manage&number=50&email=ana%40example.com&action=CANCEL",
                "https://citaflow.evolthia.com/?company=master-barber#manage&number=50&email=ana%40example.com&action=RESCHEDULE",
                "Master Barber");
        for (int i = 0; i < expected.size(); i++) assertEquals(expected.get(i), params.get(i).path("text").asText());
        var general = json.valueToTree(service.reminderPayload("573001234567", "General")).path("template");
        assertEquals("citaflow_recordatorio_cita_v1", general.path("name").asText());
        assertEquals(2, general.path("components").size());
        assertEquals("header", general.path("components").get(0).path("type").asText());
        assertEquals("https://citaflow.evolthia.com/api/v1/public/branding/whatsapp-reminder.png",
                general.path("components").get(0).path("parameters").get(0).path("image").path("link").asText());
        assertTrue(service.appointmentReminderConfigured());
        var utility = json.valueToTree(service.appointmentReminderPayload("573001234567", company, 50L,
                "Ana", "Consulta", start)).path("template");
        assertEquals("citaflow_recordatorio_reserva_v2", utility.path("name").asText());
        assertEquals(1, utility.path("components").size());
        assertEquals(6, utility.path("components").get(0).path("parameters").size());
    }

    @Test void newLinksOnOldAccountRetainCustomReminderImageAndRequireSecret() {
        var service = new WhatsAppBookings(null, null, json, true, "v25.0", "1596045063584174",
                "dummy-token", "citaflow_reserva_enlaces_v3", "es_CO", "unit-test-only-secret", true,
                "citaflow_recordatorio_cita_v1", "es_CO", "https://example.com/old.png", "", "", false, "citaflow_estado_cita_v1", "es_CO");
        var components = json.valueToTree(service.reminderPayload("573001234567", "General")).path("template").path("components");
        assertEquals("https://example.com/old.png", components.get(0).path("parameters").get(0).path("image").path("link").asText());
        var missingSecret = new WhatsAppBookings(null, null, json, true, "v25.0", "1596045063584174",
                "dummy-token", "citaflow_reserva_enlaces_v3", "es_CO", "", true,
                "citaflow_recordatorio_cita_v1", "es_CO", "", "", "", false, "citaflow_estado_cita_v1", "es_CO");
        assertFalse(missingSecret.remindersConfigured());
    }

    @Test void legacyModeRequiresAppSecretForSignedButtons() {
        assertFalse(legacy("", "").remindersConfigured());
    }
    @Test void optInGeneralTextTemplateDoesNotChangeAppointmentOrLegacyImagePayloads() {
        var service = new WhatsAppBookings(null, null, json, true, "v25.0", "1596045063584174",
                "dummy-token", "citaflow_reserva_enlaces_v3", "es_CO", "unit-test-only-secret", true,
                "citaflow_recordatorio_cita_v1", "es_CO", "https://example.com/old.png", "citaflow_recordatorio_reserva_v2",
                "citaflow_recordatorio_general_texto_v2", false, "citaflow_estado_cita_v1", "es_CO");
        var general = json.valueToTree(service.generalReminderPayload("573001234567", "Hola, Ana. Reserva tu próxima cita.")).path("template");
        assertEquals("citaflow_recordatorio_general_texto_v2", general.path("name").asText());
        assertEquals("es_CO", general.path("language").path("code").asText());
        var components = general.path("components");
        assertEquals(1, components.size());
        assertEquals("body", components.get(0).path("type").asText());
        assertEquals("Hola, Ana. Reserva tu próxima cita.", components.get(0).path("parameters").get(0).path("text").asText());
        assertEquals(2, json.valueToTree(service.reminderPayload("573001234567", "Hola, Ana.")).path("template").path("components").size());
        assertTrue(service.appointmentReminderConfigured());
        var legacy = legacy("unit-test-only-secret", "");
        assertEquals(legacy.reminderPayload("573001234567", "Hola"), legacy.generalReminderPayload("573001234567", "Hola"));
    }
}
