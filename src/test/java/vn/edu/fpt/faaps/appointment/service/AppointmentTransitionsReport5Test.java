package vn.edu.fpt.faaps.appointment.service;

import static org.junit.jupiter.api.Assertions.*;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.web.server.ResponseStatusException;
import vn.edu.fpt.faaps.appointment.dto.AppointmentDtos.BookedAppointmentDto;
import vn.edu.fpt.faaps.appointment.dto.AppointmentDtos.UpdateAppointmentStatusDto;
import vn.edu.fpt.faaps.appointment.repository.AppointmentReadRepository;

/**
 * Report 5 Unit Tests — Appointment state transitions (PENDING->REJECTED, MEET_LINK_REQUIRED, validation guards).
 */
class AppointmentTransitionsReport5Test {

    private JdbcTemplate jdbc;
    private AppointmentStatusHelper statusHelper;
    private UUID advisorId;
    private UUID studentId;

    @BeforeEach
    void setUp() {
        jdbc = new JdbcTemplate(new DriverManagerDataSource(
                "jdbc:h2:mem:appt-trans-r5-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", ""));
        jdbc.execute("""
                CREATE TABLE users (
                    id VARCHAR(36) PRIMARY KEY,
                    email VARCHAR(255),
                    full_name VARCHAR(255)
                )
                """);
        jdbc.execute("""
                CREATE TABLE students (
                    user_id VARCHAR(36) PRIMARY KEY,
                    student_code VARCHAR(50)
                )
                """);
        jdbc.execute("CREATE TABLE advisors (user_id VARCHAR(36) PRIMARY KEY)");
        jdbc.execute("""
                CREATE TABLE advising_sessions (
                    id VARCHAR(36) PRIMARY KEY,
                    student_id VARCHAR(36),
                    advisor_id VARCHAR(36),
                    advising_request_id VARCHAR(36),
                    session_type VARCHAR(20),
                    scheduled_at TIMESTAMP,
                    started_at TIMESTAMP,
                    ended_at TIMESTAMP,
                    duration_minutes INT,
                    location VARCHAR(255),
                    meeting_link VARCHAR(500),
                    agenda TEXT,
                    summary TEXT,
                    consultation_summary TEXT,
                    consultation_mode VARCHAR(10),
                    preferred_location VARCHAR(255),
                    confirmed_at TIMESTAMP,
                    reminder_sent_at TIMESTAMP,
                    report_submitted_at TIMESTAMP,
                    google_event_id VARCHAR(255),
                    meeting_link_source VARCHAR(10),
                    status VARCHAR(20),
                    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
                    updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
                )
                """);
        jdbc.execute("""
                CREATE TABLE notifications (
                    id VARCHAR(36) PRIMARY KEY,
                    recipient_user_id VARCHAR(36),
                    notification_type VARCHAR(50),
                    title VARCHAR(255),
                    message VARCHAR(500),
                    action_url VARCHAR(255),
                    related_student_id VARCHAR(36),
                    is_read BOOLEAN DEFAULT FALSE,
                    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
                )
                """);

        advisorId = UUID.randomUUID();
        studentId = UUID.randomUUID();
        jdbc.update("INSERT INTO users VALUES (?, 'advisor@fe.edu.vn', 'Test Advisor')", advisorId.toString());
        jdbc.update("INSERT INTO users VALUES (?, 'student@fpt.edu.vn', 'Test Student')", studentId.toString());
        jdbc.update("INSERT INTO students VALUES (?, 'SE170001')", studentId.toString());
        jdbc.update("INSERT INTO advisors VALUES (?)", advisorId.toString());

        AppointmentReadRepository reads = new AppointmentReadRepository(jdbc);
        AppointmentBookingHelper booking = new AppointmentBookingHelper(jdbc, reads);
        statusHelper = new AppointmentStatusHelper(jdbc, reads, booking);
    }

    private UUID insertPending(String mode) {
        UUID id = UUID.randomUUID();
        LocalDateTime future = LocalDateTime.now().plusDays(2);
        jdbc.update("""
                INSERT INTO advising_sessions
                (id, student_id, advisor_id, session_type, scheduled_at, duration_minutes, consultation_mode, agenda, status)
                VALUES (?, ?, ?, 'SCHEDULED', ?, 30, ?, 'Study plan review', 'PENDING')
                """, id.toString(), studentId.toString(), advisorId.toString(), Timestamp.valueOf(future), mode);
        return id;
    }

    @Test
    @DisplayName("T2 [Normal]: Advisor rejects PENDING appointment with reason -> status transitions to REJECTED")
    void rejectPendingAppointmentWithReasonSucceeds() {
        UUID id = insertPending("CHAT");
        BookedAppointmentDto rejected = statusHelper.updateAppointmentStatus(
                id, advisorId, new UpdateAppointmentStatusDto("REJECTED", "Schedule conflict", null, null, null));
        assertEquals("REJECTED", rejected.status());
    }

    @Test
    @DisplayName("T2 [Abnormal]: Advisor rejecting PENDING appointment without reason is refused")
    void rejectPendingAppointmentWithoutReasonIsRefused() {
        UUID id = insertPending("CHAT");
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () ->
                statusHelper.updateAppointmentStatus(
                        id, advisorId, new UpdateAppointmentStatusDto("REJECTED", "   ", null, null, null)));
        assertTrue(ex.getMessage().contains("Reason is required"));
    }

    @Test
    @DisplayName("DS-04 [Abnormal]: Accepting MEET without Google Calendar and without manual link throws 409 MEET_LINK_REQUIRED")
    void acceptMeetWithoutGoogleCalendarOrManualLinkThrowsMeetLinkRequired() {
        UUID id = insertPending("MEET");
        ResponseStatusException ex = assertThrows(ResponseStatusException.class, () ->
                statusHelper.updateAppointmentStatus(
                        id, advisorId, new UpdateAppointmentStatusDto("ACCEPTED", null, null, null, null)));
        assertEquals(HttpStatus.CONFLICT, ex.getStatusCode());
        assertEquals("MEET_LINK_REQUIRED", ex.getReason());
    }

    @Test
    @DisplayName("BR-13 [Normal]: Accepting MEET with manual link succeeds and stores meeting_link_source=MANUAL")
    void acceptMeetWithManualLinkSucceedsAndMarksSourceManual() {
        UUID id = insertPending("MEET");
        BookedAppointmentDto accepted = statusHelper.updateAppointmentStatus(
                id, advisorId, new UpdateAppointmentStatusDto("ACCEPTED", null, null, "https://meet.google.com/abc-defg-hij", null));
        assertEquals("ACCEPTED", accepted.status());
        assertEquals("MANUAL", jdbc.queryForObject(
                "SELECT meeting_link_source FROM advising_sessions WHERE id = ?", String.class, id.toString()));
    }

    @Test
    @DisplayName("BR-13 [Abnormal]: Accepting MEET with non-https manual link is refused (e8b601c)")
    void acceptMeetWithNonHttpsManualLinkIsRefused() {
        UUID id = insertPending("MEET");
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () ->
                statusHelper.updateAppointmentStatus(
                        id, advisorId, new UpdateAppointmentStatusDto("ACCEPTED", null, null, "http://meet.google.com/abc-defg-hij", null)));
        assertTrue(ex.getMessage().contains("https://"));
    }

    @Test
    @DisplayName("BR-15 [Abnormal]: Marking appointment COMPLETED without consultationSummary is refused")
    void completeAppointmentWithoutSummaryIsRefused() {
        UUID id = insertPending("CHAT");
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () ->
                statusHelper.updateAppointmentStatus(
                        id, advisorId, new UpdateAppointmentStatusDto("COMPLETED", null, null, null, null)));
        assertTrue(ex.getMessage().contains("consultationSummary is required"));
    }
}
