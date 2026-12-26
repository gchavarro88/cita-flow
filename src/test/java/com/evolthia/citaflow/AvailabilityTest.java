package com.evolthia.citaflow;

import java.time.LocalDate;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import static org.junit.jupiter.api.Assertions.*;

class AvailabilityTest {
    @Test void impactUsesLocalDayAcrossDstAndOnlyLiveAppointments() {
        try (var db = new SingleConnectionDataSource("jdbc:h2:mem:;MODE=MySQL", true)) {
            var jdbc = JdbcClient.create(db);
            jdbc.sql("CREATE TABLE appointment(starts DATETIME, status VARCHAR(20))").update();
            jdbc.sql("""
                    INSERT INTO appointment VALUES
                    ('2027-03-14 04:59:59','PENDING'), ('2027-03-14 05:00:00','PENDING'),
                    ('2027-03-15 03:59:59','CONFIRMED'), ('2027-03-15 04:00:00','CONFIRMED'),
                    ('2027-03-14 10:00:00','CANCELLED')
                    """).update();
            var day = LocalDate.of(2027, 3, 14);
            assertEquals(2, AvailabilityController.count(jdbc, "America/New_York", day).appointments());
            assertEquals(3, AvailabilityController.count(jdbc, "America/Bogota", day).appointments());
            jdbc.sql("CREATE TABLE business_closure(closed_on DATE PRIMARY KEY)").update();
            jdbc.sql("INSERT INTO business_closure VALUES (?)").param(day).update();
            assertTrue(BookingService.closed(jdbc, day));
            assertFalse(BookingService.closed(jdbc, day.plusDays(1)));
        }
    }
}
