package vn.edu.fpt.faaps.appointment.service;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.LocalDateTime;
import org.junit.jupiter.api.Test;

class SessionTextTest {
    @Test
    void writesTimesAndModesForPeople() {
        assertEquals("28/12/2026 11:00", SessionText.time("2026-12-28T11:00:00"));
        assertEquals("10/12/2026 09:30", SessionText.time(LocalDateTime.of(2026, 12, 10, 9, 30)));
        assertEquals("soon", SessionText.time("soon"));
        assertEquals("Google Meet", SessionText.mode("MEET"));
    }
}
