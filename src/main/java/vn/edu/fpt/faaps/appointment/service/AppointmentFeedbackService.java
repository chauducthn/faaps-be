package vn.edu.fpt.faaps.appointment.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.beans.factory.annotation.Value;
import vn.edu.fpt.faaps.infrastructure.mail.EmailService;
import vn.edu.fpt.faaps.notification.service.AdminNotificationPublisher;

@Service
public class AppointmentFeedbackService {
    private static final List<String> FEEDBACK_READY_STATUSES = List.of("COMPLETED", "RESOLVED");

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final AdminNotificationPublisher notifications;
    private final EmailService mailer;
    private final String frontendUrl;

    public AppointmentFeedbackService(JdbcTemplate jdbc, ObjectMapper json, AdminNotificationPublisher notifications,
            EmailService mailer, @Value("${faaps.frontend-url:http://localhost:5173}") String frontendUrl) {
        this.jdbc = jdbc;
        this.json = json;
        this.notifications = notifications;
        this.mailer = mailer;
        this.frontendUrl = frontendUrl.replaceAll("/$", "");
    }

    @Transactional
    public Map<String, Object> saveReport(UUID sessionId, UUID advisorId, ReportInput input) {
        Session session = ownedSession(sessionId, "advisor_id", advisorId);
        ReportReadiness.require(jdbc, sessionId.toString(), session.status());
        String reportId = jdbc.query("SELECT id FROM appointment_reports WHERE session_id=?",
                (rs, row) -> rs.getString(1), sessionId.toString()).stream().findFirst().orElse(null);
        if (reportId == null) {
            reportId = UUID.randomUUID().toString();
            jdbc.update("""
                    INSERT INTO appointment_reports(id,session_id,summary,outcome,internal_note,created_by)
                    VALUES(?,?,?,?,?,?)
                    """, reportId, sessionId.toString(), input.summary().strip(), input.outcome(),
                    input.internalNote(), advisorId.toString());
        } else {
            jdbc.update("""
                    UPDATE appointment_reports SET summary=?,outcome=?,internal_note=?,updated_at=CURRENT_TIMESTAMP
                    WHERE id=? AND session_id=?
                    """, input.summary().strip(), input.outcome(), input.internalNote(), reportId, sessionId.toString());
        }
        replaceActionItems(session, advisorId, input.actionItems());
        jdbc.update("""
                INSERT INTO appointment_report_revisions(id,report_id,summary,outcome,internal_note,action_items_json,edited_by)
                VALUES(?,?,?,?,?,?,?)
                """, UUID.randomUUID().toString(), reportId, input.summary().strip(), input.outcome(),
                input.internalNote(), encode(input.actionItems()), advisorId.toString());
        jdbc.update("""
                UPDATE advising_sessions SET status='COMPLETED',consultation_summary=?,summary=?,
                    report_submitted_at=COALESCE(report_submitted_at,CURRENT_TIMESTAMP),updated_at=CURRENT_TIMESTAMP
                WHERE id=?
                """, input.summary().strip(), input.summary().strip(), sessionId.toString());
        if (ReportReadiness.closesOpenSession(session.status())) {
            // Filing the report closed a still-open session: close the chat on both sides too.
            Map<String, Object> ended = Map.of("type", "session_ended", "appointmentId", sessionId.toString(), "status", "COMPLETED");
            notifications.notifyAppointment(session.studentId(), ended);
            notifications.notifyAppointment(session.advisorId(), ended);
        }
        String title = "Your consultation report is ready";
        String message = "Your advisor has shared the appointment outcome and next steps.";
        String actionUrl = frontendUrl + "/student/appointments?appointment=" + sessionId;
        jdbc.update("""
                INSERT INTO notifications(id,recipient_user_id,notification_type,title,message,action_url,is_read)
                VALUES(?,?,'APPOINTMENT',?,?,?,FALSE)
                """, UUID.randomUUID().toString(), session.studentId(), title, message, actionUrl);
        notifications.notifyStudent(session.studentId(), Map.of("type", "APPOINTMENT", "title", title,
                "message", message, "actionUrl", actionUrl));
        String email = jdbc.queryForObject("SELECT email FROM users WHERE id=?", String.class, session.studentId());
        mailer.sendHtmlEmail(email, "[FAAPS] " + title,
                "<div style=\"font-family:Arial,sans-serif\"><h2>Academic advising</h2><p>" + message
                        + "</p><p><a href=\"" + actionUrl + "\">View your appointment</a></p></div>");
        return report(sessionId, false);
    }

    @Transactional
    public Map<String, Object> rate(UUID sessionId, UUID raterId, String role, RatingInput input) {
        if (input == null || !isValidStar(input.overall()) || !isValidStar(input.criterion1())
                || !isValidStar(input.criterion2()) || !isValidStar(input.criterion3())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "All 4 star ratings are required (1 to 5)");
        }
        String normalizedRole = role.toUpperCase();
        if (!"STUDENT".equals(normalizedRole) && !"ADVISOR".equals(normalizedRole)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Only students and advisors can rate");
        }
        Session session = ownedSession(sessionId, "STUDENT".equals(normalizedRole) ? "student_id" : "advisor_id", raterId);
        LocalDateTime now = LocalDateTime.now();
        boolean studentConfirmedStarted = "STUDENT".equals(normalizedRole) && ("AWAITING_REPORT".equals(session.status())
                || ("ACCEPTED".equals(session.status()) && session.scheduledAt() != null && !now.isBefore(session.scheduledAt())));
        boolean statusAllowed = FEEDBACK_READY_STATUSES.contains(session.status()) || studentConfirmedStarted;
        boolean expired = session.endedAt() != null && now.isAfter(session.endedAt().plusDays(7));
        if (!statusAllowed || (!studentConfirmedStarted && session.endedAt() == null) || expired) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "STUDENT".equals(normalizedRole)
                            ? "Rating is available once the confirmed session starts and within 7 days after it ends"
                            : "Rating is only available within 7 days after the session is completed or resolved");
        }
        Integer existing = jdbc.queryForObject("SELECT COUNT(*) FROM appointment_ratings WHERE session_id=? AND rater_role=?",
                Integer.class, sessionId.toString(), normalizedRole);
        if (existing != null && existing > 0) throw new ResponseStatusException(HttpStatus.CONFLICT, "Rating already submitted");
        String rateeId = "STUDENT".equals(normalizedRole) ? session.advisorId() : session.studentId();
        jdbc.update("""
                INSERT INTO appointment_ratings(id,session_id,rater_user_id,rater_role,ratee_user_id,overall,
                  criterion_1,criterion_2,criterion_3,comment) VALUES(?,?,?,?,?,?,?,?,?,?)
                """, UUID.randomUUID().toString(), sessionId.toString(), raterId.toString(), normalizedRole,
                rateeId, input.overall(), input.criterion1(), input.criterion2(), input.criterion3(), input.comment());
        return Map.of("submitted", true);
    }

    private static boolean isValidStar(int value) {
        return value >= 1 && value <= 5;
    }

    public Map<String, Object> reportForStudent(UUID sessionId, UUID studentId) {
        ownedSession(sessionId, "student_id", studentId);
        return report(sessionId, true);
    }

    public Map<String, Object> reportForAdvisor(UUID sessionId, UUID advisorId) {
        ownedSession(sessionId, "advisor_id", advisorId);
        return report(sessionId, false);
    }

    public Map<String, Object> reportForAdmin(UUID sessionId) {
        if (jdbc.queryForList("SELECT id FROM advising_sessions WHERE id=?", sessionId.toString()).isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Appointment not found");
        }
        return report(sessionId, false);
    }

    public Map<String, Object> ratings(UUID sessionId, UUID viewerId, String role) {
        String normalized = role.toUpperCase(java.util.Locale.ROOT);
        if (!"STUDENT".equals(normalized) && !"ADVISOR".equals(normalized)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Invalid appointment role");
        }
        ownedSession(sessionId, "STUDENT".equals(normalized) ? "student_id" : "advisor_id", viewerId);
        List<Map<String, Object>> rows = ratingRows(sessionId);
        Map<String, Object> result = new java.util.LinkedHashMap<>();
        result.put("myRating", rows.stream().filter(row -> normalized.equals(row.get("raterRole"))).findFirst().orElse(null));
        result.put("counterpartRating", "ADVISOR".equals(normalized)
                ? rows.stream().filter(row -> "STUDENT".equals(row.get("raterRole"))).findFirst().orElse(null)
                : null);
        return result;
    }

    public List<Map<String, Object>> ratingRows(UUID sessionId) {
        return jdbc.query("""
                SELECT id,rater_user_id,rater_role,ratee_user_id,overall,criterion_1,criterion_2,criterion_3,comment,created_at
                FROM appointment_ratings WHERE session_id=? ORDER BY created_at
                """, (rs, row) -> {
            Map<String, Object> value = new java.util.LinkedHashMap<>();
            value.put("id", rs.getString("id"));
            value.put("raterUserId", rs.getString("rater_user_id"));
            value.put("raterRole", rs.getString("rater_role"));
            value.put("rateeUserId", rs.getString("ratee_user_id"));
            value.put("overall", rs.getInt("overall"));
            value.put("criterion1", rs.getInt("criterion_1"));
            value.put("criterion2", rs.getInt("criterion_2"));
            value.put("criterion3", rs.getInt("criterion_3"));
            value.put("comment", rs.getString("comment"));
            value.put("createdAt", rs.getTimestamp("created_at"));
            return value;
        }, sessionId.toString());
    }

    private Map<String, Object> report(UUID sessionId, boolean redactInternal) {
        List<Map<String, Object>> rows = jdbc.query("""
                SELECT id,session_id,summary,outcome,internal_note,created_by,created_at,updated_at
                FROM appointment_reports WHERE session_id=?
                """, (rs, row) -> {
            Map<String, Object> value = new java.util.LinkedHashMap<>();
            value.put("id", rs.getString("id"));
            value.put("sessionId", rs.getString("session_id"));
            value.put("summary", rs.getString("summary"));
            value.put("outcome", rs.getString("outcome"));
            value.put("internalNote", redactInternal ? null : rs.getString("internal_note"));
            value.put("createdBy", rs.getString("created_by"));
            value.put("createdAt", rs.getTimestamp("created_at"));
            value.put("updatedAt", rs.getTimestamp("updated_at"));
            return value;
        }, sessionId.toString());
        if (rows.isEmpty()) return Map.of("sessionId", sessionId.toString(), "summary", "", "actionItems", List.of());
        Map<String, Object> result = rows.get(0);
        List<Map<String, Object>> actionItems = jdbc.query("""
                SELECT id,content,due_date FROM advising_notes
                WHERE advising_session_id=? AND note_type='ACTION_ITEM' AND action_required=TRUE ORDER BY due_date
                """, (rs, row) -> Map.of("id", rs.getString("id"), "content", rs.getString("content"),
                "dueDate", rs.getDate("due_date") == null ? "" : rs.getDate("due_date").toString()), sessionId.toString());
        result.put("actionItems", actionItems);
        return result;
    }

    private void replaceActionItems(Session session, UUID advisorId, List<ActionItemInput> items) {
        jdbc.update("DELETE FROM advising_notes WHERE advising_session_id=? AND note_type='ACTION_ITEM' AND action_required=TRUE",
                session.id());
        if (items == null) return;
        for (ActionItemInput item : items) {
            jdbc.update("""
                    INSERT INTO advising_notes(id,student_id,advising_session_id,note_type,content,is_private,
                      action_required,due_date,created_by_user_id) VALUES(?,?,?,'ACTION_ITEM',?,FALSE,TRUE,?,?)
                    """, UUID.randomUUID().toString(), session.studentId(), session.id(), item.content().strip(),
                    item.dueDate() == null || item.dueDate().isBlank() ? null : item.dueDate(), advisorId.toString());
        }
    }

    private Session ownedSession(UUID id, String ownerColumn, UUID owner) {
        if (!"student_id".equals(ownerColumn) && !"advisor_id".equals(ownerColumn)) throw new IllegalArgumentException("Invalid owner");
        List<Session> rows = jdbc.query("SELECT id,student_id,advisor_id,status,scheduled_at,ended_at FROM advising_sessions WHERE id=? AND "
                + ownerColumn + "=?", (rs, row) -> new Session(rs.getString("id"), rs.getString("student_id"),
                rs.getString("advisor_id"), rs.getString("status"),
                rs.getTimestamp("scheduled_at") == null ? null : rs.getTimestamp("scheduled_at").toLocalDateTime(),
                rs.getTimestamp("ended_at") == null ? null : rs.getTimestamp("ended_at").toLocalDateTime()), id.toString(), owner.toString());
        if (rows.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Appointment not found");
        return rows.get(0);
    }

    private String encode(Object value) {
        try { return json.writeValueAsString(value == null ? List.of() : value); }
        catch (JsonProcessingException ex) { throw new IllegalStateException("Unable to store report revision", ex); }
    }

    private record Session(String id, String studentId, String advisorId, String status, LocalDateTime scheduledAt, LocalDateTime endedAt) {}
    public record ActionItemInput(String content, String dueDate) {}
    public record ReportInput(String summary, String outcome, String internalNote, List<ActionItemInput> actionItems) {}
    public record RatingInput(int overall, int criterion1, int criterion2, int criterion3, String comment) {
        public RatingInput {
            for (int value : new int[] {overall, criterion1, criterion2, criterion3}) {
                if (value < 1 || value > 5) throw new IllegalArgumentException("Ratings must be between 1 and 5");
            }
        }
    }
}
