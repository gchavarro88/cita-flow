package com.evolthia.citaflow;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class DemoRateLimitTest {
    @Test void limitsByAddressAndOperationAndResets() {
        var limit = new DemoRateLimit();
        for (int i=0; i<20; i++) assertTrue(limit.allow("a",false,0));
        assertFalse(limit.allow("a",false,0));
        assertTrue(limit.allow("b",false,0));
        for (int i=0; i<8; i++) assertTrue(limit.allow("a",true,0));
        assertFalse(limit.allow("a",true,0));
        assertTrue(limit.allow("a",true,60_000_000_000L));
    }
}
