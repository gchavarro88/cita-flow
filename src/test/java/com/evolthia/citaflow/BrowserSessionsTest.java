package com.evolthia.citaflow;

import java.time.Duration;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class BrowserSessionsTest {
    private final BrowserSessions sessions = new BrowserSessions(null, true);

    @Test
    void rejectMalformedValuesBeforeDatabaseLookup() {
        assertTrue(sessions.find(null).isEmpty());
        assertTrue(sessions.find("a".repeat(42)).isEmpty());
        assertFalse(sessions.isActive("z".repeat(64)));
        assertFalse(sessions.isActive("a".repeat(63)));
    }

    @Test
    void separateCookiesAndKeepBrowserProtections() {
        var cookie = sessions.cookie(false, "example", Duration.ofMinutes(5));
        assertEquals("citaflow_session", cookie.getName());
        assertTrue(cookie.isHttpOnly());
        assertTrue(cookie.isSecure());
        assertEquals("Strict", cookie.getSameSite());
        assertEquals("/api/v1/auth", cookie.getPath());
        var logout = sessions.cookie(true, null, Duration.ZERO);
        assertEquals("citaflow_super_session", logout.getName());
        assertEquals(Duration.ZERO, logout.getMaxAge());
        assertEquals("", logout.getValue());
    }
}
