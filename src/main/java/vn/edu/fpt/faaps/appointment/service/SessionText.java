package vn.edu.fpt.faaps.appointment.service;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;

/** Words and dates for the notifications and emails about a session. */
final class SessionText {
    private static final DateTimeFormatter DISPLAY = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm");

    private SessionText() {}

    static String time(LocalDateTime at) {
        return DISPLAY.format(at);
    }

    static String time(String iso) {
        try {
            return time(LocalDateTime.parse(iso));
        } catch (DateTimeParseException | NullPointerException ignored) {
            return String.valueOf(iso);
        }
    }

    static String mode(String mode) {
        return switch (mode) {
            case "CHAT" -> "Chat";
            case "MEET" -> "Google Meet";
            case "OFFLINE" -> "In person";
            default -> mode;
        };
    }
}
