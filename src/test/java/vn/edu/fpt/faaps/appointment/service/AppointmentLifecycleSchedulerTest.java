package vn.edu.fpt.faaps.appointment.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import vn.edu.fpt.faaps.infrastructure.mail.EmailService;
import vn.edu.fpt.faaps.notification.service.AdminNotificationPublisher;

class AppointmentLifecycleSchedulerTest {
    private JdbcTemplate jdbc;
    private EmailService mailer;
    private AdminNotificationPublisher notifications;
    private AppointmentLifecycleScheduler scheduler;
    private final String studentId = UUID.randomUUID().toString();
    private final String advisorId = UUID.randomUUID().toString();

    @BeforeEach
    void setUp() {
        jdbc = new JdbcTemplate(new DriverManagerDataSource(
                "jdbc:h2:mem:appt-lifecycle-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", ""));
        jdbc.execute("CREATE TABLE users(id VARCHAR(36) PRIMARY KEY, email VARCHAR(255), full_name VARCHAR(255))");
        jdbc.execute("CREATE TABLE advisors(user_id VARCHAR(36) PRIMARY KEY)");
        jdbc.execute("""
                CREATE TABLE advising_sessions(
                  id VARCHAR(36) PRIMARY KEY, student_id VARCHAR(36), advisor_id VARCHAR(36),
                  status VARCHAR(30), consultation_mode VARCHAR(10), meeting_link VARCHAR(500),
                  location VARCHAR(255), scheduled_at TIMESTAMP, ended_at TIMESTAMP,
                  reminder_sent_at TIMESTAMP NULL, updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
                )
                """);
        jdbc.execute("""
                CREATE TABLE appointment_messages(
                  id VARCHAR(36) PRIMARY KEY, session_id VARCHAR(36), sender_role VARCHAR(10), content TEXT,
                  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
                )
                """);
        jdbc.execute("""
                CREATE TABLE notifications(
                  id VARCHAR(36) PRIMARY KEY, recipient_user_id VARCHAR(36), notification_type VARCHAR(30),
                  title VARCHAR(255), message TEXT, action_url VARCHAR(500), is_read BOOLEAN
                )
                """);
        jdbc.update("INSERT INTO users VALUES (?, 'student@fpt.edu.vn', 'Student A')", studentId);
        jdbc.update("INSERT INTO users VALUES (?, 'advisor@fpt.edu.vn', 'Advisor B')", advisorId);
        jdbc.update("INSERT INTO advisors VALUES (?)", advisorId);
        mailer = mock(EmailService.class);
        notifications = mock(AdminNotificationPublisher.class);
        scheduler = new AppointmentLifecycleScheduler(jdbc, mailer, notifications, "http://localhost:5173");
    }

    @Test
    void sendsReminderOnceExpiresPastPendingAndOpensFeedbackWindow() {
        String upcomingId = UUID.randomUUID().toString();
        String pendingId = UUID.randomUUID().toString();
        String activePendingId = UUID.randomUUID().toString();
        String endedId = UUID.randomUUID().toString();
        Instant now = Instant.now();

        jdbc.update("""
                INSERT INTO advising_sessions(id,student_id,advisor_id,status,consultation_mode,meeting_link,scheduled_at,ended_at)
                VALUES (?,?,?,'ACCEPTED','MEET','https://meet.google.com/abc',?,?)
                """, upcomingId, studentId, advisorId,
                Timestamp.from(now.plus(10, ChronoUnit.MINUTES)), Timestamp.from(now.plus(40, ChronoUnit.MINUTES)));
        jdbc.update("""
                INSERT INTO advising_sessions(id,student_id,advisor_id,status,consultation_mode,scheduled_at,ended_at)
                VALUES (?,?,?,'PENDING','CHAT',?,?)
                """, pendingId, studentId, advisorId,
                Timestamp.from(now.minus(35, ChronoUnit.MINUTES)), Timestamp.from(now.minus(5, ChronoUnit.MINUTES)));
        jdbc.update("""
                INSERT INTO advising_sessions(id,student_id,advisor_id,status,consultation_mode,scheduled_at,ended_at)
                VALUES (?,?,?,'PENDING','CHAT',?,?)
                """, activePendingId, studentId, advisorId,
                Timestamp.from(now.minus(10, ChronoUnit.MINUTES)), Timestamp.from(now.plus(20, ChronoUnit.MINUTES)));
        jdbc.update("""
                INSERT INTO advising_sessions(id,student_id,advisor_id,status,consultation_mode,scheduled_at,ended_at)
                VALUES (?,?,?,'ACCEPTED','OFFLINE',?,?)
                """, endedId, studentId, advisorId,
                Timestamp.from(now.minus(40, ChronoUnit.MINUTES)), Timestamp.from(now.minus(10, ChronoUnit.MINUTES)));

        scheduler.runLifecycle();
        // Run a second time to verify reminder + transitions are idempotent.
        scheduler.runLifecycle();

        assertNotNull(jdbc.queryForObject("SELECT reminder_sent_at FROM advising_sessions WHERE id=?", Timestamp.class, upcomingId));
        assertEquals("EXPIRED", jdbc.queryForObject("SELECT status FROM advising_sessions WHERE id=?", String.class, pendingId));
        // Advisors can only accept before the start, so an unanswered request expires once its slot starts.
        assertEquals("EXPIRED", jdbc.queryForObject("SELECT status FROM advising_sessions WHERE id=?", String.class, activePendingId));
        assertEquals("AWAITING_REPORT", jdbc.queryForObject("SELECT status FROM advising_sessions WHERE id=?", String.class, endedId));

        // Reminder (2) + Expired (2, one per request) + Report due to the advisor (1) = 5 emails across both runs.
        verify(mailer, times(5)).sendHtmlEmail(anyString(), anyString(), anyString());
        // Student: reminder + 2 expiries + "appointment ended"; advisor: reminder + report due.
        verify(notifications, times(4)).notifyStudent(eq(studentId), anyMap());
        verify(notifications, times(2)).notifyAdvisor(eq(advisorId), anyMap());
    }

    private String insertSession(String status, String mode, Instant start, Instant end) {
        String id = UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO advising_sessions(id,student_id,advisor_id,status,consultation_mode,scheduled_at,ended_at)
                VALUES (?,?,?,?,?,?,?)
                """, id, studentId, advisorId, status, mode, Timestamp.from(start), Timestamp.from(end));
        return id;
    }

    private void insertMessage(String sessionId, String role) {
        jdbc.update("INSERT INTO appointment_messages(id,session_id,sender_role,content) VALUES (?,?,?,'hi')",
                UUID.randomUUID().toString(), sessionId, role);
    }

    private String status(String id) {
        return jdbc.queryForObject("SELECT status FROM advising_sessions WHERE id=?", String.class, id);
    }

    @Test
    void neverCompletesWithoutReportAndMarksChatNoShowOnlyAfterTheChatWindowCloses() {
        Instant now = Instant.now();
        String chatNoShow = insertSession("AWAITING_REPORT", "CHAT", now.minus(50, ChronoUnit.MINUTES),
                now.minus(16, ChronoUnit.MINUTES));
        insertMessage(chatNoShow, "ADVISOR");
        String chatLateButPresent = insertSession("AWAITING_REPORT", "CHAT", now.minus(55, ChronoUnit.MINUTES),
                now.minus(20, ChronoUnit.MINUTES));
        insertMessage(chatLateButPresent, "STUDENT");
        String chatWithinGrace = insertSession("ACCEPTED", "CHAT", now.minus(40, ChronoUnit.MINUTES),
                now.minus(10, ChronoUnit.MINUTES));
        String meetPastGrace = insertSession("ACCEPTED", "MEET", now.minus(55, ChronoUnit.MINUTES),
                now.minus(20, ChronoUnit.MINUTES));

        scheduler.runLifecycle();
        scheduler.runLifecycle();

        assertEquals("NO_SHOW", status(chatNoShow));
        // A student who wrote at any point while the chat was open attended, even if late.
        assertEquals("AWAITING_REPORT", status(chatLateButPresent));
        // Still inside the 15 minute grace: the student can still show up.
        assertEquals("AWAITING_REPORT", status(chatWithinGrace));
        // Attendance is unknown for Meet/Offline, so the advisor decides; nothing auto-completes.
        assertEquals("AWAITING_REPORT", status(meetPastGrace));
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM advising_sessions WHERE status='COMPLETED'", Integer.class));

        // Exactly one session_ended (NO_SHOW) per participant, despite two runs.
        verify(notifications, times(1)).notifyAppointment(eq(studentId),
                argThat(m -> m instanceof java.util.Map<?, ?> map && "NO_SHOW".equals(map.get("status"))));
        verify(notifications, times(1)).notifyAppointment(eq(advisorId),
                argThat(m -> m instanceof java.util.Map<?, ?> map && "NO_SHOW".equals(map.get("status"))));
    }
}
