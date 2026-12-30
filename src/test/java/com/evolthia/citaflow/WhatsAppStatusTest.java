package com.evolthia.citaflow;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import static org.junit.jupiter.api.Assertions.*;
import static com.evolthia.citaflow.BookingService.State.*;
import com.evolthia.citaflow.WhatsAppBookings.StatusNotice;

class WhatsAppStatusTest {
    private final ObjectMapper json = new ObjectMapper();
    private final PlatformController.Company company = new PlatformController.Company(1L, "master-barber", "Master Barber", "America/Bogota", "COP", "tenant_test", true);
    private final Instant start = Instant.parse("2026-12-30T15:00:00Z"), end = Instant.parse("2026-12-30T16:00:00Z");

    private WhatsAppBookings service(boolean enabled) {
        return new WhatsAppBookings(null, null, json, true, "v25.0", "12345", "dummy-token",
                "citaflow_reserva_agendada_v2", "es_CO", "", true,
                "citaflow_recordatorio_cita_v1", "es_CO", "", "", "", enabled, "citaflow_estado_cita_v1", "es_CO");
    }

    @Test void statusPayloadHasSevenOrderedParametersAndNoButtonsOrHeader() {
        for (var notice : StatusNotice.values()) {
            var template = json.valueToTree(service(true).statusPayload(company, 123, "573001234567", "Ana", "Daniel", start, end, notice)).path("template");
            assertEquals("citaflow_estado_cita_v1", template.path("name").asText());
            assertEquals("es_CO", template.path("language").path("code").asText());
            var components = template.path("components"); assertEquals(1, components.size());
            assertEquals("body", components.get(0).path("type").asText());
            var params = components.get(0).path("parameters"); assertEquals(7, params.size());
            var actual = new java.util.ArrayList<String>(); params.forEach(p -> actual.add(p.path("text").asText()));
            assertEquals(Arrays.asList("Ana", "123", "Master Barber", notice.label, "Daniel", "30/12/2026", "10:00 a 11:00"), actual);
        }
    }

    @Test void sendsOnlyRealSupportedTransitionsAndReschedules() {
        assertEquals(StatusNotice.CONFIRMED, BookingService.statusNotice(PENDING, CONFIRMED, false));
        assertEquals(StatusNotice.CANCELLED, BookingService.statusNotice(PENDING, CANCELLED, false));
        assertEquals(StatusNotice.COMPLETED, BookingService.statusNotice(CONFIRMED, COMPLETED, false));
        assertEquals(StatusNotice.RESCHEDULED, BookingService.statusNotice(CONFIRMED, CONFIRMED, true));
        assertEquals(StatusNotice.RESCHEDULED, BookingService.statusNotice(PENDING, PENDING, true));
        assertNull(BookingService.statusNotice(CONFIRMED, CONFIRMED, false));
        assertNull(BookingService.statusNotice(PENDING, NO_SHOW, false));
        assertNull(BookingService.statusNotice(PENDING, PENDING, false));
        assertNull(BookingService.statusNotice(COMPLETED, COMPLETED, true));
    }

    @Test void optInAndFeatureFlagGateTransactionRegistration() {
        try (var db = new SingleConnectionDataSource("jdbc:h2:mem:;MODE=MySQL", true)) {
            var jdbc = JdbcClient.create(db);
            jdbc.sql("CREATE TABLE customer(id BIGINT, name VARCHAR(40), phone VARCHAR(20))").update();
            jdbc.sql("CREATE TABLE employee(id BIGINT, name VARCHAR(40))").update();
            jdbc.sql("CREATE TABLE appointment(id BIGINT, customer_id BIGINT, employee_id BIGINT, whatsapp_opt_in_phone VARCHAR(20), guest_name VARCHAR(160), guest_contact_snapshot BOOLEAN DEFAULT FALSE)").update();
            jdbc.sql("INSERT INTO customer VALUES(1,'Ana','+573001234567')").update();
            jdbc.sql("INSERT INTO employee VALUES(1,'Daniel')").update();
            jdbc.sql("INSERT INTO appointment(id,customer_id,employee_id,whatsapp_opt_in_phone) VALUES(123,1,1,NULL)").update();
            TransactionSynchronizationManager.initSynchronization();
            try {
                // Spring adds a JDBC connection synchronization of its own.
                jdbc.sql("SELECT COUNT(*) FROM appointment").query(Integer.class).single();
                int base = TransactionSynchronizationManager.getSynchronizations().size();
                var enabled = service(true);
                assertTrue(enabled.statusNotificationsConfigured());
                assertFalse(service(false).statusNotificationsConfigured());
                enabled.afterStatusCommit(jdbc, company, 123, start, end, StatusNotice.CONFIRMED);
                assertEquals(base, TransactionSynchronizationManager.getSynchronizations().size());
                jdbc.sql("UPDATE appointment SET whatsapp_opt_in_phone='573009876543'").update();
                enabled.afterStatusCommit(jdbc, company, 123, start, end, StatusNotice.CONFIRMED);
                assertEquals(base, TransactionSynchronizationManager.getSynchronizations().size());
                jdbc.sql("UPDATE appointment SET whatsapp_opt_in_phone='573001234567'").update();
                service(false).afterStatusCommit(jdbc, company, 123, start, end, StatusNotice.CONFIRMED);
                assertEquals(base, TransactionSynchronizationManager.getSynchronizations().size());
                enabled.afterStatusCommit(jdbc, company, 123, start, end, StatusNotice.CONFIRMED);
                assertEquals(base + 1, TransactionSynchronizationManager.getSynchronizations().size());
                // Guest snapshot: notify only submitted number, independent of a subsequently edited profile.
                jdbc.sql("UPDATE appointment SET guest_contact_snapshot=TRUE, guest_name='Cliente', whatsapp_opt_in_phone='573009876543'").update();
                enabled.afterStatusCommit(jdbc, company, 123, start, end, StatusNotice.CONFIRMED);
                assertEquals(base+2, TransactionSynchronizationManager.getSynchronizations().size());
                jdbc.sql("UPDATE appointment SET whatsapp_opt_in_phone=NULL").update();
                enabled.afterStatusCommit(jdbc, company, 123, start, end, StatusNotice.CONFIRMED);
                assertEquals(base+2, TransactionSynchronizationManager.getSynchronizations().size());
                // A rollback must not execute afterCommit; no transport invoked here.
            } finally {
                var synchronizations = TransactionSynchronizationManager.getSynchronizations();
                TransactionSynchronizationManager.clearSynchronization();
                org.springframework.transaction.support.TransactionSynchronizationUtils.invokeAfterCompletion(
                        synchronizations, org.springframework.transaction.support.TransactionSynchronization.STATUS_ROLLED_BACK);
            }
        }
    }
}
