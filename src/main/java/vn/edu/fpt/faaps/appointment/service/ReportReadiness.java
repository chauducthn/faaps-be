package vn.edu.fpt.faaps.appointment.service;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.server.ResponseStatusException;

/**
 * When the advisor may file the consultation report. Filing it is also how a session is completed, so this is
 * the single gate for completion:
 * - after the slot (AWAITING_REPORT), or to edit it later (COMPLETED / RESOLVED);
 * - during an accepted session, which ends it early ("End session"):
 *   - CHAT once the chat is open (CHAT_OPEN_LEAD_MINUTES before the start), provided someone actually talked: at
 *     least one human message that is not just an @AI request. The chat-open time keeps "can talk" and "can end"
 *     the same moment;
 *   - Meet / in person once the slot has started. There is no chat to check, so the advisor's report is the record.
 */
final class ReportReadiness {
    private static final Set<String> AFTER_SESSION = Set.of("AWAITING_REPORT", "COMPLETED", "RESOLVED");
    private static final Set<String> STILL_OPEN = Set.of("ACCEPTED", "AWAITING_REPORT");
    private static final Pattern AI_MENTION = Pattern.compile("(?i)(?<!\\w)@AI\\b");

    private ReportReadiness() {}

    static void require(JdbcTemplate jdbc, String sessionId, String status) {
        if (AFTER_SESSION.contains(status)) return;
        String liveMode = "ACCEPTED".equals(status) ? liveSessionMode(jdbc, sessionId) : null;
        if (liveMode == null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "The report can be filed once the session has started or ended");
        }
        if ("CHAT".equals(liveMode)) requireHumanNonAiMessage(jdbc, sessionId);
    }

    /** True when filing the report is what closes the session, so open chat views must be told it ended. */
    static boolean closesOpenSession(String status) {
        return STILL_OPEN.contains(status);
    }

    /** The session's mode when it is live enough to end now (see the class comment), otherwise null. */
    private static String liveSessionMode(JdbcTemplate jdbc, String sessionId) {
        Instant now = Instant.now();
        Timestamp chatOpensBy = Timestamp.from(now.plus(AppointmentChatService.CHAT_OPEN_LEAD_MINUTES, ChronoUnit.MINUTES));
        List<String> modes = jdbc.query("""
                SELECT COALESCE(consultation_mode, '') AS mode FROM advising_sessions
                WHERE id=? AND scheduled_at <= CASE WHEN consultation_mode='CHAT' THEN ? ELSE ? END
                """, (rs, row) -> rs.getString("mode"), sessionId, chatOpensBy, Timestamp.from(now));
        return modes.isEmpty() ? null : modes.get(0);
    }

    private static void requireHumanNonAiMessage(JdbcTemplate jdbc, String sessionId) {
        List<String> contents = jdbc.query(
                "SELECT content FROM appointment_messages WHERE session_id=? AND sender_role IN ('STUDENT','ADVISOR')",
                (rs, row) -> rs.getString("content"), sessionId);
        boolean talked = contents.stream().anyMatch(c -> c != null && !c.isBlank() && !AI_MENTION.matcher(c).find());
        if (!talked) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "At least one non-AI message is required before ending the session");
        }
    }
}
