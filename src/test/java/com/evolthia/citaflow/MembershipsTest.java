package com.evolthia.citaflow;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;

class MembershipsTest {
    private final Instant now = Instant.parse("2028-01-31T18:00:00Z");

    @Test void blockOnlyWhenDeadlineHasPassedOrBeenReached() {
        Memberships.requireCurrent(null, now);
        Memberships.requireCurrent(now.plusSeconds(1), now);
        for (var deadline : new Instant[]{now, now.minusSeconds(1)}) {
            assertEquals(402, assertThrows(ResponseStatusException.class,
                    () -> Memberships.requireCurrent(deadline, now)).getStatusCode().value());
        }
    }

    @Test void trialIsExactlyThirtyDays() {
        var trial = Memberships.Period.trialAt(now);
        assertEquals("BASIC", trial.planCode());
        assertEquals(Duration.ofDays(30), Duration.between(now, trial.expiresAt()));
        assertEquals(30L, trial.view("UTC", now).daysLeft());
        assertEquals(1L, trial.view("UTC", trial.expiresAt().minusNanos(1)).daysLeft());
        assertEquals("EXPIRED", trial.view("UTC", trial.expiresAt()).status());
        assertEquals(0L, trial.view("UTC", trial.expiresAt().plusSeconds(1)).daysLeft());
    }

    @Test void calendarMonthsRespectLeapYearAndDaylightSaving() {
        var change = new Memberships.Change("PREMIUM", new ObjectMapper().valueToTree(1));
        var period = Memberships.Period.grant(change, "America/New_York", now);
        assertEquals(Instant.parse("2028-02-29T18:00:00Z"), period.expiresAt());
        assertEquals(Instant.parse("2028-03-29T17:00:00Z"),
                Memberships.Period.grant(change, "America/New_York", period.expiresAt()).expiresAt());
    }

    @Test void rejectsUnknownPlansAndNonIntegerMonths() throws Exception {
        var mapper = new ObjectMapper();
        for (String json : new String[]{"0","-1","121","1.2","null","true","4294967297"}) {
            var change = new Memberships.Change("ULTIMATE", mapper.readTree(json));
            assertThrows(ResponseStatusException.class, change::validatedMonths);
        }
        assertThrows(ResponseStatusException.class,
                () -> new Memberships.Change("FREE", mapper.valueToTree(1)).validatedMonths());
    }
}
