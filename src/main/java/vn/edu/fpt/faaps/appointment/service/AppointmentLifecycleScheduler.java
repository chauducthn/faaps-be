package vn.edu.fpt.faaps.appointment.service;

import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import vn.edu.fpt.faaps.infrastructure.mail.EmailService;
import vn.edu.fpt.faaps.notification.service.AdminNotificationPublisher;

@Component
public class AppointmentLifecycleScheduler {
    private static final ZoneId ZONE = ZoneId.of("Asia/Ho_Chi_Minh");
    private static final DateTimeFormatter DISPLAY = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm").withZone(ZONE);
    private final JdbcTemplate jdbc;
    private final EmailService mailer;
    private final AdminNotificationPublisher notifications;
    private final String frontendUrl;

    public AppointmentLifecycleScheduler(JdbcTemplate jdbc, EmailService mailer,
            AdminNotificationPublisher notifications,
            @Value("${faaps.frontend-url:http://localhost:5173}") String frontendUrl) {
        this.jdbc = jdbc;
        this.mailer = mailer;
        this.notifications = notifications;
        this.frontendUrl = frontendUrl.replaceAll("/$", "");
    }

    @Scheduled(fixedDelayString = "${faaps.appointments.lifecycle-delay-ms:60000}")
    @Transactional
    public void runLifecycle() {
        remindUpcoming();
        expirePending();
        openFeedbackWindow();
    }

    private void remindUpcoming() {
        java.time.Instant now = java.time.Instant.now();
        java.sql.Timestamp windowStart = java.sql.Timestamp.from(now);
        java.sql.Timestamp windowEnd = java.sql.Timestamp.from(now.plus(15, java.time.temporal.ChronoUnit.MINUTES));
        List<Session> due = jdbc.query("""
                SELECT s.id,s.student_id,s.advisor_id,s.scheduled_at,s.consultation_mode,s.meeting_link,s.location,
                       us.email AS student_email,us.full_name AS student_name,ua.email AS advisor_email,ua.full_name AS advisor_name
                FROM advising_sessions s JOIN users us ON us.id=s.student_id JOIN users ua ON ua.id=s.advisor_id
                WHERE s.status='ACCEPTED' AND s.reminder_sent_at IS NULL
                  AND s.scheduled_at BETWEEN ? AND ?
                """, (rs, row) -> new Session(rs.getString("id"), rs.getString("student_id"),
                rs.getString("advisor_id"), rs.getTimestamp("scheduled_at").toInstant(),
                rs.getString("consultation_mode"), rs.getString("meeting_link"), rs.getString("location"),
                rs.getString("student_email"), rs.getString("student_name"), rs.getString("advisor_email"),
                rs.getString("advisor_name")), windowStart, windowEnd);
        for (Session session : due) {
            int claimed = jdbc.update("""
                    UPDATE advising_sessions SET reminder_sent_at=CURRENT_TIMESTAMP
                    WHERE id=? AND status='ACCEPTED' AND reminder_sent_at IS NULL
                    """, session.id());
            if (claimed == 1) notifyBoth(session, "Appointment reminder", "Your appointment starts in about 15 minutes.", "reminder");
        }
    }

    private void expirePending() {
        List<String> ids = jdbc.query(
                "SELECT id FROM advising_sessions WHERE status='PENDING' AND COALESCE(ended_at, scheduled_at)<=NOW()",
                (rs, row) -> rs.getString(1));
        for (String id : ids) {
            int claimed = jdbc.update("""
                    UPDATE advising_sessions SET status='EXPIRED',updated_at=CURRENT_TIMESTAMP
                    WHERE id=? AND status='PENDING' AND COALESCE(ended_at, scheduled_at)<=NOW()
                    """, id);
            if (claimed == 1) {
                Session session = session(id);
                notify(session.studentId(), "Appointment expired", "The request expired before it was confirmed.",
                        frontendUrl + "/student/appointments?appointment=" + id);
                send(session.studentEmail(), "Appointment expired", "Your appointment request expired before it was confirmed.");
            }
        }
    }

    private void openFeedbackWindow() {
        List<String> ids = jdbc.query("""
                SELECT id FROM advising_sessions WHERE status='ACCEPTED' AND ended_at<=NOW()
                """, (rs, row) -> rs.getString(1));
        for (String id : ids) {
            int claimed = jdbc.update("""
                    UPDATE advising_sessions SET status='AWAITING_REPORT',updated_at=CURRENT_TIMESTAMP
                    WHERE id=? AND status='ACCEPTED' AND ended_at<=NOW()
                    """, id);
            if (claimed == 1) {
                Session session = session(id);
                String message = "The appointment has ended. Please leave feedback and complete the session report.";
                notify(session.studentId(), "Rate your advising appointment", "Your advisor will complete the report shortly.",
                        frontendUrl + "/student/appointments?appointment=" + id);
                notify(session.advisorId(), "Appointment report due", message,
                        frontendUrl + "/advisor/advising-requests?appointment=" + id);
                send(session.studentEmail(), "Rate your advising appointment", "Your appointment has ended. You can now leave feedback.");
                send(session.advisorEmail(), "Appointment report due", message);
            }
        }
    }

    private void notifyBoth(Session session, String title, String message, String eventType) {
        String studentUrl = frontendUrl + "/student/appointments?appointment=" + session.id();
        String advisorUrl = frontendUrl + "/advisor/advising-requests?appointment=" + session.id();
        notify(session.studentId(), title, message, studentUrl);
        notify(session.advisorId(), title, message, advisorUrl);
        String when = DISPLAY.format(session.startsAt());
        String format = session.mode() == null ? "Appointment" : session.mode();
        String place = "OFFLINE".equalsIgnoreCase(session.mode()) ? "Location: " + session.location()
                : session.meetingLink() == null ? "Open the appointment page for details."
                : "Join: " + session.meetingLink();
        String details = message + " " + when + " (" + format + "). " + place;
        send(session.studentEmail(), title, details);
        send(session.advisorEmail(), title, details);
    }

    private void notify(String userId, String title, String message, String actionUrl) {
        jdbc.update("""
                INSERT INTO notifications(id,recipient_user_id,notification_type,title,message,action_url,is_read)
                VALUES(?,?,'APPOINTMENT',?,?,?,FALSE)
                """, UUID.randomUUID().toString(), userId, title, message, actionUrl);
        Map<String, Object> event = Map.of("type", "APPOINTMENT", "title", title, "message", message,
                "actionUrl", actionUrl);
        if (jdbc.queryForList("SELECT 1 FROM advisors WHERE user_id=?", userId).size() > 0) {
            notifications.notifyAdvisor(userId, event);
        } else {
            notifications.notifyStudent(userId, event);
        }
    }

    private void send(String email, String subject, String message) {
        String escaped = message.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
        mailer.sendHtmlEmail(email, "[FAAPS] " + subject,
                "<div style=\"font-family:Arial,sans-serif;max-width:600px;margin:auto\"><h2>Academic advising</h2><p>"
                        + escaped + "</p><p><a href=\"" + frontendUrl + "\">Open FAAPS</a></p></div>");
    }

    private Session session(String id) {
        return jdbc.queryForObject("""
                SELECT s.id,s.student_id,s.advisor_id,s.scheduled_at,s.consultation_mode,s.meeting_link,s.location,
                       us.email AS student_email,us.full_name AS student_name,ua.email AS advisor_email,ua.full_name AS advisor_name
                FROM advising_sessions s JOIN users us ON us.id=s.student_id JOIN users ua ON ua.id=s.advisor_id WHERE s.id=?
                """, (rs, row) -> new Session(rs.getString("id"), rs.getString("student_id"), rs.getString("advisor_id"),
                rs.getTimestamp("scheduled_at").toInstant(), rs.getString("consultation_mode"), rs.getString("meeting_link"),
                rs.getString("location"), rs.getString("student_email"), rs.getString("student_name"),
                rs.getString("advisor_email"), rs.getString("advisor_name")), id);
    }

    private record Session(String id, String studentId, String advisorId, java.time.Instant startsAt,
            String mode, String meetingLink, String location, String studentEmail, String studentName,
            String advisorEmail, String advisorName) {}
}
