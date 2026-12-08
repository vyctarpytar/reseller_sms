package com.spa.smart_gate_springboot.messaging.shedules;

import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class ScheduleReleaseTimeTest {

    @Test
    void parsesBothStoredFormats() {
        LocalDateTime expected = LocalDateTime.of(2025, 8, 27, 13, 49);
        assertEquals(expected, ScheduleService.parseReleaseTime("2025-08-27 13:49"));
        assertEquals(expected, ScheduleService.parseReleaseTime("2025-08-27 13:49:00"));
        assertEquals(expected, ScheduleService.parseReleaseTime("2025-08-27T13:49"));
        assertNull(ScheduleService.parseReleaseTime("garbage"));
        assertNull(ScheduleService.parseReleaseTime(null));
    }
}
