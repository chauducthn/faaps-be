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
        assertEquals("PENDING", jdbc.queryForObject("SELECT status FROM advising_sessions WHERE id=?", String.class, activePendingId));
        assertEquals("AWAITING_REPORT", jdbc.queryForObject("SELECT status FROM advising_sessions WHERE id=?", String.class, endedId));

        // Reminder (2) + Expired (1) + Awaiting report (2) = 5 emails total across both runs.
        verify(mailer, times(5)).sendHtmlEmail(anyString(), anyString(), anyString());
        verify(notifications, times(3)).notifyStudent(eq(studentId), anyMap());
        verify(notifications, times(2)).notifyAdvisor(eq(advisorId), anyMap());
    }
}
