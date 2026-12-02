package vn.edu.fpt.faaps.appointment.service;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import vn.edu.fpt.faaps.appointment.service.AppointmentLifecycleNotifier.Session;
import vn.edu.fpt.faaps.infrastructure.mail.EmailService;
import vn.edu.fpt.faaps.notification.service.AdminNotificationPublisher;

/**
 * Time-driven appointment transitions:
 * PENDING -> EXPIRED once the slot starts unanswered (advisors can only accept before the start);
 * ACCEPTED -> AWAITING_REPORT once the slot ends;
 * CHAT ACCEPTED/AWAITING_REPORT -> NO_SHOW once the chat window closes without a single student message.
 * Nothing is ever moved to COMPLETED here: completion always comes with the advisor's report.
 */
@Component
public class AppointmentLifecycleScheduler {
    /** Matches the frontend chat window: the chat stays writable this long after the scheduled end. */
    static final long CHAT_CLOSE_GRACE_MINUTES = 15L;
    private static final long REMINDER_LEAD_MINUTES = 15L;
    private static final int BATCH = 200;

    private final JdbcTemplate jdbc;
    private final AppointmentChatPresenceStore presence;
    private final AppointmentLifecycleNotifier notifier;

    @Autowired
    public AppointmentLifecycleScheduler(JdbcTemplate jdbc, EmailService mailer,
            AdminNotificationPublisher notifications, AppointmentChatPresenceStore presence,
            @Value("${faaps.frontend-url:http://localhost:5173}") String frontendUrl) {
        this.jdbc = jdbc;
        this.presence = presence;
        this.notifier = new AppointmentLifecycleNotifier(jdbc, mailer, notifications, frontendUrl.replaceAll("/$", ""));
    }

    public AppointmentLifecycleScheduler(JdbcTemplate jdbc, EmailService mailer,
            AdminNotificationPublisher notifications, String frontendUrl) {
        this(jdbc, mailer, notifications, new AppointmentChatPresenceStore(), frontendUrl);
    }

    @Scheduled(fixedDelayString = "${faaps.appointments.lifecycle-delay-ms:60000}")
    @Transactional
    public void runLifecycle() {
        remindUpcoming();
        expirePending();
        openReportWindow();
        markChatNoShows();
    }

    private void remindUpcoming() {
        Instant now = Instant.now();
        List<Session> due = jdbc.query(AppointmentLifecycleNotifier.SESSION_SELECT + """
                 WHERE s.status='ACCEPTED' AND s.reminder_sent_at IS NULL AND s.scheduled_at BETWEEN ? AND ?
                 LIMIT 200
                """, AppointmentLifecycleNotifier::map,
                Timestamp.from(now), Timestamp.from(now.plus(REMINDER_LEAD_MINUTES, ChronoUnit.MINUTES)));
        for (Session session : due) {
            int claimed = jdbc.update("""
                    UPDATE advising_sessions SET reminder_sent_at=CURRENT_TIMESTAMP
                    WHERE id=? AND status='ACCEPTED' AND reminder_sent_at IS NULL
                    """, session.id());
            if (claimed == 1) notifier.reminder(session);
        }
    }

    private void expirePending() {
        for (String id : idsWhere("status='PENDING' AND scheduled_at<=NOW()")) {
            int claimed = jdbc.update("""
                    UPDATE advising_sessions SET status='EXPIRED',updated_at=CURRENT_TIMESTAMP
                    WHERE id=? AND status='PENDING' AND scheduled_at<=NOW()
                    """, id);
            if (claimed != 1) continue;
            Session session = notifier.load(id);
            notifier.notify(session.studentId(), "Appointment expired", "The request expired before it was confirmed.",
                    notifier.studentUrl(id));
            notifier.email(session.studentEmail(), "Appointment expired",
                    "Your appointment request expired before it was confirmed.");
        }
    }

    private void openReportWindow() {
        for (String id : idsWhere("status='ACCEPTED' AND ended_at<=NOW()")) {
            int claimed = jdbc.update("""
                    UPDATE advising_sessions SET status='AWAITING_REPORT',updated_at=CURRENT_TIMESTAMP
                    WHERE id=? AND status='ACCEPTED' AND ended_at<=NOW()
                    """, id);
            if (claimed == 1) notifier.reportDue(notifier.load(id));
        }
    }

    /**
     * CHAT attendance is observable: a student who sent at least one message while the chat was open (5 minutes
     * before the start until CHAT_CLOSE_GRACE_MINUTES after the end) attended, even if late. A chat window that
     * closed without any student message is a no-show. Attended sessions stay AWAITING_REPORT for the advisor.
     */
    private void markChatNoShows() {
        Timestamp chatClosedBefore = Timestamp.from(Instant.now().minus(CHAT_CLOSE_GRACE_MINUTES, ChronoUnit.MINUTES));
        List<String> due = jdbc.query("""
                SELECT s.id FROM advising_sessions s
                WHERE s.consultation_mode='CHAT' AND s.status IN ('ACCEPTED', 'AWAITING_REPORT')
                  AND s.ended_at IS NOT NULL AND s.ended_at<=?
                  AND NOT EXISTS (SELECT 1 FROM appointment_messages m WHERE m.session_id=s.id AND m.sender_role='STUDENT')
                ORDER BY s.ended_at LIMIT 200
                """, (rs, row) -> rs.getString("id"), chatClosedBefore);
        for (String id : due) {
            int claimed = jdbc.update("""
                    UPDATE advising_sessions SET status='NO_SHOW', updated_at=CURRENT_TIMESTAMP
                    WHERE id=? AND status IN ('ACCEPTED', 'AWAITING_REPORT')
                      AND NOT EXISTS (SELECT 1 FROM appointment_messages m WHERE m.session_id=? AND m.sender_role='STUDENT')
                    """, id, id);
            if (claimed != 1) continue;
            presence.clearSession(id);
            Session session = notifier.load(id);
            notifier.sessionClosed(session, "NO_SHOW");
            notifier.notify(session.studentId(), "Missed advising appointment",
                    "You did not join the chat for this appointment, so it was marked as a no-show.",
                    notifier.studentUrl(id));
            notifier.notify(session.advisorId(), "Appointment marked as no-show",
                    "The student did not join the chat, so the appointment was marked as a no-show.",
                    notifier.advisorUrl(id));
        }
    }

    /** The WHERE fragment is a constant from this class, never user input. */
    private List<String> idsWhere(String condition) {
        return jdbc.query("SELECT id FROM advising_sessions WHERE " + condition + " LIMIT " + BATCH,
                (rs, row) -> rs.getString(1));
    }
}
