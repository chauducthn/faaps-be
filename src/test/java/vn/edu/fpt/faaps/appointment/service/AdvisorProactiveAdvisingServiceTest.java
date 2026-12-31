package vn.edu.fpt.faaps.appointment.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import vn.edu.fpt.faaps.appointment.google.GoogleMeetProvisioner;
import vn.edu.fpt.faaps.appointment.google.GoogleMeetProvisioner.ProvisionedMeeting;
import vn.edu.fpt.faaps.appointment.service.AdvisorProactiveAdvisingService.ProactiveAppointmentRequest;
import vn.edu.fpt.faaps.appointment.service.AdvisorProactiveAdvisingService.ProactiveSessionResult;
import vn.edu.fpt.faaps.infrastructure.mail.EmailService;

class AdvisorProactiveAdvisingServiceTest {
    private JdbcTemplate jdbc;
    private EmailService emailService;
    private GoogleMeetProvisioner meetProvisioner;
    private AdvisorProactiveAdvisingService service;
    private final UUID studentId = UUID.randomUUID();
    private final UUID advisorId = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        jdbc = new JdbcTemplate(new DriverManagerDataSource(
                "jdbc:h2:mem:proactive-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", ""));
        jdbc.execute("CREATE TABLE users(id VARCHAR(36) PRIMARY KEY, full_name VARCHAR(255), email VARCHAR(255))");
        jdbc.execute("CREATE TABLE students(user_id VARCHAR(36) PRIMARY KEY)");
        jdbc.execute("""
                CREATE TABLE advising_sessions(
                  id VARCHAR(36) PRIMARY KEY, student_id VARCHAR(36), advisor_id VARCHAR(36),
                  session_type VARCHAR(20), consultation_mode VARCHAR(10),
                  scheduled_at TIMESTAMP, started_at TIMESTAMP, ended_at TIMESTAMP, report_submitted_at TIMESTAMP,
                  location VARCHAR(255), meeting_link VARCHAR(500), meeting_link_source VARCHAR(20),
                  agenda TEXT, summary TEXT, status VARCHAR(30)
                )
                """);
        jdbc.execute("""
                CREATE TABLE notifications(
                  id VARCHAR(36) PRIMARY KEY, recipient_user_id VARCHAR(36), notification_type VARCHAR(30),
                  title VARCHAR(255), message TEXT, action_url VARCHAR(500), related_student_id VARCHAR(36)
                )
                """);
        jdbc.update("INSERT INTO users VALUES (?, 'Student One', 'student@fpt.edu.vn')", studentId.toString());
        jdbc.update("INSERT INTO students VALUES (?)", studentId.toString());
        jdbc.update("INSERT INTO users VALUES (?, 'Advisor One', 'advisor@fpt.edu.vn')", advisorId.toString());
        emailService = mock(EmailService.class);
        meetProvisioner = mock(GoogleMeetProvisioner.class);
        service = new AdvisorProactiveAdvisingService(jdbc, emailService, meetProvisioner);
    }

    @Test
    void autoProvisionsMeetLinkForVirtualProactiveAppointmentWhenBlank() {
        when(meetProvisioner.tryProvision(any(UUID.class), eq(advisorId)))
                .thenReturn(new ProvisionedMeeting("https://meet.google.com/auto-xyz", "evt-123"));

        ProactiveSessionResult result = service.createProactiveAppointment(
                advisorId,
                new ProactiveAppointmentRequest(studentId, "VIRTUAL", "2026-12-10T09:00", null, null, "Check progress"));

        assertEquals("https://meet.google.com/auto-xyz", result.meetingLink());
        verify(meetProvisioner).tryProvision(UUID.fromString(result.sessionId()), advisorId);
        verify(emailService).sendAdvisingMessage(
                eq("student@fpt.edu.vn"),
                eq("Student One"),
                eq("Advisor One"),
                eq("Advising Appointment Scheduled"),
                // The room opens 15 minutes before the start, so the early mail points to FAAPS instead of the link.
                org.mockito.ArgumentMatchers.argThat(text -> text.contains("opens 15 minutes before the start")
                        && !text.contains("https://meet.google.com/auto-xyz")));
        Timestamp endedAt = jdbc.queryForObject(
                "SELECT ended_at FROM advising_sessions WHERE id=?", Timestamp.class, result.sessionId());
        assertEquals(LocalDateTime.of(2026, 12, 10, 9, 30), endedAt.toLocalDateTime());
    }

    @Test
    void anOutreachEmailOwesNoConsultationReport() {
        ProactiveSessionResult sent = service.sendEmailAdvising(advisorId,
                new AdvisorProactiveAdvisingService.EmailAdvisingRequest(studentId, "Attendance", "Please attend."));

        assertNotNull(jdbc.queryForObject("SELECT report_submitted_at FROM advising_sessions WHERE id=?",
                Timestamp.class, sent.sessionId()));
    }

    @Test
    void skipsAutoProvisioningWhenManualLinkProvidedOrInPerson() {
        ProactiveSessionResult manual = service.createProactiveAppointment(
                advisorId,
                new ProactiveAppointmentRequest(studentId, "VIRTUAL", "2026-12-10T10:00", null,
                        "https://meet.google.com/manual-1", "Discuss study plan"));
        assertEquals("https://meet.google.com/manual-1", manual.meetingLink());

        ProactiveSessionResult offline = service.createProactiveAppointment(
                advisorId,
                new ProactiveAppointmentRequest(studentId, "SCHEDULED", "2026-12-10T11:00", "Room 204",
                        null, "In-person review"));
        assertNull(offline.meetingLink());

        verify(meetProvisioner, never()).tryProvision(any(), any());
    }
}
