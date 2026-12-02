package vn.edu.fpt.faaps.appointment.service;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import vn.edu.fpt.faaps.infrastructure.mail.EmailService;
import vn.edu.fpt.faaps.notification.service.AdminNotificationPublisher;

/** In-app, socket and e-mail notifications for scheduler-driven appointment transitions. */
class AppointmentLifecycleNotifier {
    private static final ZoneId ZONE = ZoneId.of("Asia/Ho_Chi_Minh");
    private static final DateTimeFormatter DISPLAY = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm").withZone(ZONE);

    /** Columns read by {@link #map}; append a WHERE clause to select the sessions of interest. */
    static final String SESSION_SELECT = """
            SELECT s.id,s.student_id,s.advisor_id,s.scheduled_at,s.consultation_mode,s.meeting_link,s.location,
                   us.email AS student_email,us.full_name AS student_name,ua.email AS advisor_email,ua.full_name AS advisor_name
            FROM advising_sessions s JOIN users us ON us.id=s.student_id JOIN users ua ON ua.id=s.advisor_id
            """;

    record Session(String id, String studentId, String advisorId, Instant startsAt, String mode, String meetingLink,
            String location, String studentEmail, String studentName, String advisorEmail, String advisorName) {}

    private final JdbcTemplate jdbc;
    private final EmailService mailer;
    private final AdminNotificationPublisher notifications;
    private final String frontendUrl;

    AppointmentLifecycleNotifier(JdbcTemplate jdbc, EmailService mailer, AdminNotificationPublisher notifications,
            String frontendUrl) {
        this.jdbc = jdbc;
        this.mailer = mailer;
        this.notifications = notifications;
        this.frontendUrl = frontendUrl;
    }

    static Session map(ResultSet rs, int row) throws SQLException {
        return new Session(rs.getString("id"), rs.getString("student_id"), rs.getString("advisor_id"),
                rs.getTimestamp("scheduled_at").toInstant(), rs.getString("consultation_mode"),
                rs.getString("meeting_link"), rs.getString("location"), rs.getString("student_email"),
                rs.getString("student_name"), rs.getString("advisor_email"), rs.getString("advisor_name"));
    }

    Session load(String id) {
        return jdbc.queryForObject(SESSION_SELECT + " WHERE s.id=?", AppointmentLifecycleNotifier::map, id);
    }

    String studentUrl(String id) {
        return frontendUrl + "/student/appointments?appointment=" + id;
    }

    String advisorUrl(String id) {
        return frontendUrl + "/advisor/advising-requests?appointment=" + id;
    }

    /** Closes any open chat view on both sides with the final status. */
    void sessionClosed(Session session, String status) {
        Map<String, Object> event = Map.of("type", "session_ended", "appointmentId", session.id(), "status", status);
        notifications.notifyAppointment(session.studentId(), event);
        notifications.notifyAppointment(session.advisorId(), event);
    }

    void reportDue(Session session) {
        String message = "The appointment has ended. Please complete the session report or mark the student absent.";
        notify(session.advisorId(), "Appointment report due", message, advisorUrl(session.id()));
        notify(session.studentId(), "Appointment ended", "Your advisor will share the report shortly.",
                studentUrl(session.id()));
        email(session.advisorEmail(), "Appointment report due", message);
    }

    void reminder(Session session) {
        String title = "Appointment reminder";
        String message = "Your appointment starts in about 15 minutes.";
        notify(session.studentId(), title, message, studentUrl(session.id()));
        notify(session.advisorId(), title, message, advisorUrl(session.id()));
        String format = session.mode() == null ? "Appointment" : session.mode();
        String place = "OFFLINE".equalsIgnoreCase(session.mode()) ? "Location: " + session.location()
                : session.meetingLink() == null ? "Open the appointment page for details."
                : "Join: " + session.meetingLink();
        String details = message + " " + DISPLAY.format(session.startsAt()) + " (" + format + "). " + place;
        email(session.studentEmail(), title, details);
        email(session.advisorEmail(), title, details);
    }

    void notify(String userId, String title, String message, String actionUrl) {
        jdbc.update("""
                INSERT INTO notifications(id,recipient_user_id,notification_type,title,message,action_url,is_read)
                VALUES(?,?,'APPOINTMENT',?,?,?,FALSE)
                """, UUID.randomUUID().toString(), userId, title, message, actionUrl);
        Map<String, Object> event = Map.of("type", "APPOINTMENT", "title", title, "message", message,
                "actionUrl", actionUrl);
        if (!jdbc.queryForList("SELECT 1 FROM advisors WHERE user_id=?", userId).isEmpty()) {
            notifications.notifyAdvisor(userId, event);
        } else {
            notifications.notifyStudent(userId, event);
        }
    }

    void email(String address, String subject, String message) {
        String escaped = message.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
        mailer.sendHtmlEmail(address, "[FAAPS] " + subject,
                "<div style=\"font-family:Arial,sans-serif;max-width:600px;margin:auto\"><h2>Academic advising</h2><p>"
                        + escaped + "</p><p><a href=\"" + frontendUrl + "\">Open FAAPS</a></p></div>");
    }
}
