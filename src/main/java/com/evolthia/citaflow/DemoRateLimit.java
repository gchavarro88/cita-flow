package com.evolthia.citaflow;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** Bounded per-instance backstop. The ingress also limits by real client IP. */
final class DemoRateLimit {
    private final Map<String, Integer> counts = new HashMap<>();
    private long minute = -1;
    private int total;

    synchronized boolean allow(String address, boolean booking, long nanos) {
        long now = TimeUnit.NANOSECONDS.toMinutes(nanos);
        if (now != minute) {
            minute = now;
            counts.clear();
            total = 0;
        }
        if (total >= 600) return false;
        String key = (booking ? "booking:" : "start:") + address;
        int count = counts.getOrDefault(key, 0);
        if (count >= (booking ? 8 : 20)) return false;
        counts.put(key, count + 1);
        total++;
        return true;
    }
}
