package vn.edu.fpt.faaps.appointment.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.web.server.ResponseStatusException;
import vn.edu.fpt.faaps.appointment.service.AppointmentFeedbackService.ActionItemInput;
import vn.edu.fpt.faaps.appointment.service.AppointmentFeedbackService.RatingInput;
import vn.edu.fpt.faaps.appointment.service.AppointmentFeedbackService.ReportInput;
import vn.edu.fpt.faaps.infrastructure.mail.EmailService;
import vn.edu.fpt.faaps.notification.service.AdminNotificationPublisher;

class AppointmentFeedbackServiceTest {
    private JdbcTemplate jdbc;
    private AppointmentFeedbackService service;
    private AdminNotificationPublisher notifications;
    private final UUID studentId = UUID.randomUUID();
    private final UUID advisorId = UUID.randomUUID();
    private final UUID sessionId = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        jdbc = new JdbcTemplate(new DriverManagerDataSource(
                "jdbc:h2:mem:appt-feedback-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", ""));
        jdbc.execute("CREATE TABLE users(id VARCHAR(36) PRIMARY KEY, email VARCHAR(255))");
        jdbc.execute("""
                CREATE TABLE advising_sessions(
                  id VARCHAR(36) PRIMARY KEY, student_id VARCHAR(36), advisor_id VARCHAR(36),
                  status VARCHAR(30), consultation_mode VARCHAR(10), scheduled_at TIMESTAMP,
                  ended_at TIMESTAMP, consultation_summary TEXT, summary TEXT,
                  report_submitted_at TIMESTAMP NULL, updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
                )
                """);
        jdbc.execute("""
                CREATE TABLE appointment_reports(
                  id VARCHAR(36) PRIMARY KEY, session_id VARCHAR(36) UNIQUE, summary TEXT, outcome TEXT,
                  internal_note TEXT, created_by VARCHAR(36), created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
                  updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
                )
                """);
        jdbc.execute("""
                CREATE TABLE appointment_report_revisions(
                  id VARCHAR(36) PRIMARY KEY, report_id VARCHAR(36), summary TEXT, outcome TEXT,
                  internal_note TEXT, action_items_json TEXT, edited_by VARCHAR(36),
                  edited_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
                )
                """);
        jdbc.execute("""
                CREATE TABLE advising_notes(
                  id VARCHAR(36) PRIMARY KEY, student_id VARCHAR(36), advising_session_id VARCHAR(36),
                  note_type VARCHAR(30), content TEXT, is_private BOOLEAN, action_required BOOLEAN,
                  due_date DATE NULL, created_by_user_id VARCHAR(36)
                )
                """);
        jdbc.execute("""
                CREATE TABLE appointment_ratings(
                  id VARCHAR(36) PRIMARY KEY, session_id VARCHAR(36), rater_user_id VARCHAR(36),
                  rater_role VARCHAR(10), ratee_user_id VARCHAR(36), overall INT,
                  criterion_1 INT, criterion_2 INT, criterion_3 INT, comment TEXT,
                  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
                )
                """);
        jdbc.execute("""
                CREATE TABLE appointment_messages(
                  id VARCHAR(36) PRIMARY KEY, session_id VARCHAR(36), sender_role VARCHAR(10), content TEXT
                )
                """);
        jdbc.execute("""
                CREATE TABLE notifications(
                  id VARCHAR(36) PRIMARY KEY, recipient_user_id VARCHAR(36), notification_type VARCHAR(30),
                  title VARCHAR(255), message TEXT, action_url VARCHAR(500), is_read BOOLEAN
                )
                """);
        jdbc.update("INSERT INTO users VALUES (?, 'student@fpt.edu.vn')", studentId.toString());
        jdbc.update("""
                INSERT INTO advising_sessions(id,student_id,advisor_id,status,ended_at)
                VALUES (?,?,?,'COMPLETED',?)
                """, sessionId.toString(), studentId.toString(), advisorId.toString(),
                Timestamp.valueOf(LocalDateTime.now().minusHours(1)));
        notifications = mock(AdminNotificationPublisher.class);
        service = new AppointmentFeedbackService(jdbc, new ObjectMapper(),
                notifications, mock(EmailService.class), "http://localhost:5173");
    }

    @Test
    void reportRedactsInternalNoteForStudentAndTracksRevisions() {
        service.saveReport(sessionId, advisorId, new ReportInput(
                "Reviewed study plan", "Take 4 courses", "Needs weekly check-in",
                List.of(new ActionItemInput("Retake MAD101", "2026-12-15"))));
        service.saveReport(sessionId, advisorId, new ReportInput(
                "Updated study plan", "Take 5 courses", "Private advisor note",
                List.of(new ActionItemInput("Retake MAD101", "2026-12-20"))));

        assertEquals("COMPLETED", jdbc.queryForObject("SELECT status FROM advising_sessions WHERE id=?",
                String.class, sessionId.toString()));
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM appointment_report_revisions", Integer.class));

        Map<String, Object> studentView = service.reportForStudent(sessionId, studentId);
        assertEquals("Updated study plan", studentView.get("summary"));
        assertNull(studentView.get("internalNote"));

        Map<String, Object> adminView = service.reportForAdmin(sessionId);
        assertEquals("Private advisor note", adminView.get("internalNote"));
    }

    @Test
    void enforcesRatingVisibilityOnePerRoleAndSevenDayWindow() {
        service.rate(sessionId, studentId, "STUDENT", new RatingInput(5, 5, 4, 5, "Very helpful"));
        service.rate(sessionId, advisorId, "ADVISOR", new RatingInput(4, 4, 5, 4, "Prepared well"));

        // Duplicate rating rejected
        assertThrows(ResponseStatusException.class, () ->
                service.rate(sessionId, studentId, "STUDENT", new RatingInput(3, 3, 3, 3, "Again")));

        // Student cannot see advisor's rating of student; advisor can see student's feedback
        Map<String, Object> studentRatings = service.ratings(sessionId, studentId, "STUDENT");
        assertNotNull(studentRatings.get("myRating"));
        assertNull(studentRatings.get("counterpartRating"));

        Map<String, Object> advisorRatings = service.ratings(sessionId, advisorId, "ADVISOR");
        assertNotNull(advisorRatings.get("myRating"));
        assertNotNull(advisorRatings.get("counterpartRating"));

        // Closed 7-day window rejected
        UUID oldSession = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO advising_sessions(id,student_id,advisor_id,status,ended_at)
                VALUES (?,?,?,'COMPLETED',?)
                """, oldSession.toString(), studentId.toString(), advisorId.toString(),
                Timestamp.valueOf(LocalDateTime.now().minusDays(8)));
        assertThrows(ResponseStatusException.class, () ->
                service.rate(oldSession, studentId, "STUDENT", new RatingInput(5, 5, 5, 5, "Late")));
    }

    @Test
    void filesMandatoryReportOnceTheSlotIsOverButStillBlocksEarlyReportsAndRatings() {
        UUID awaitingSession = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO advising_sessions(id,student_id,advisor_id,status,ended_at)
                VALUES (?,?,?,'AWAITING_REPORT',?)
                """, awaitingSession.toString(), studentId.toString(), advisorId.toString(),
                Timestamp.valueOf(LocalDateTime.now().minusHours(1)));

        // Rating stays closed until the session is completed.
        assertThrows(ResponseStatusException.class, () ->
                service.rate(awaitingSession, advisorId, "ADVISOR", new RatingInput(5, 5, 5, 5, "Good")));
        // The report itself is mandatory once the slot is over, and filing it completes the session.
        service.saveReport(awaitingSession, advisorId, new ReportInput("Summary", "", "", List.of()));
        assertEquals("COMPLETED", jdbc.queryForObject(
                "SELECT status FROM advising_sessions WHERE id=?", String.class, awaitingSession.toString()));

        UUID liveSession = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO advising_sessions(id,student_id,advisor_id,status,ended_at)
                VALUES (?,?,?,'ACCEPTED',?)
                """, liveSession.toString(), studentId.toString(), advisorId.toString(),
                Timestamp.valueOf(LocalDateTime.now().plusHours(1)));
        assertThrows(ResponseStatusException.class, () ->
                service.saveReport(liveSession, advisorId, new ReportInput("Too early", "", "", List.of())));

        UUID resolvedSession = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO advising_sessions(id,student_id,advisor_id,status,ended_at)
                VALUES (?,?,?,'RESOLVED',?)
                """, resolvedSession.toString(), studentId.toString(), advisorId.toString(),
                Timestamp.valueOf(LocalDateTime.now().minusHours(1)));

        assertDoesNotThrow(() ->
                service.rate(resolvedSession, advisorId, "ADVISOR", new RatingInput(5, 5, 5, 5, "Great")));
    }

    private UUID insertLiveChat(String status, String mode, LocalDateTime start) {
        UUID id = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO advising_sessions(id,student_id,advisor_id,status,consultation_mode,scheduled_at,ended_at)
                VALUES (?,?,?,?,?,?,?)
                """, id.toString(), studentId.toString(), advisorId.toString(), status, mode,
                Timestamp.valueOf(start), Timestamp.valueOf(start.plusMinutes(30)));
        return id;
    }

    private void insertMessage(UUID session, String role, String content) {
        jdbc.update("INSERT INTO appointment_messages VALUES (?,?,?,?)", UUID.randomUUID().toString(),
                session.toString(), role, content);
    }

    private String statusOf(UUID id) {
        return jdbc.queryForObject("SELECT status FROM advising_sessions WHERE id=?", String.class, id.toString());
    }

    @Test
    void filingTheReportDuringAStartedChatEndsItAndClosesBothChats() {
        LocalDateTime start = LocalDateTime.now().minusMinutes(10).withNano(0);
        UUID live = insertLiveChat("ACCEPTED", "CHAT", start);
        insertMessage(live, "ADVISOR", "Let us finalize your plan.");

        service.saveReport(live, advisorId, new ReportInput("Agreed on 3 electives", "", "", List.of()));

        assertEquals("COMPLETED", statusOf(live));
        assertNotNull(jdbc.queryForObject("SELECT report_submitted_at FROM advising_sessions WHERE id=?",
                Timestamp.class, live.toString()));
        // Ending early keeps the scheduled end for calendars, slot conflicts and the rating window.
        assertEquals(Timestamp.valueOf(start.plusMinutes(30)), jdbc.queryForObject(
                "SELECT ended_at FROM advising_sessions WHERE id=?", Timestamp.class, live.toString()));
        verify(notifications).notifyAppointment(eq(studentId.toString()), argThat(p ->
                p instanceof java.util.Map<?, ?> map && "session_ended".equals(map.get("type"))));
        verify(notifications).notifyAppointment(eq(advisorId.toString()), argThat(p ->
                p instanceof java.util.Map<?, ?> map && "session_ended".equals(map.get("type"))));
    }

    @Test
    void endingAChatEarlyNeedsARealConversation() {
        UUID live = insertLiveChat("ACCEPTED", "CHAT", LocalDateTime.now().minusMinutes(10));
        insertMessage(live, "STUDENT", "@AI what should I take?");

        assertThrows(ResponseStatusException.class, () ->
                service.saveReport(live, advisorId, new ReportInput("Too early", "", "", List.of())));
        assertEquals("ACCEPTED", statusOf(live));
    }

    @Test
    void reportIsRejectedBeforeAnySessionStarts() {
        UUID upcomingChat = insertLiveChat("ACCEPTED", "CHAT", LocalDateTime.now().plusMinutes(20));
        insertMessage(upcomingChat, "ADVISOR", "See you soon");
        // Meet / in person has no early-open window: it can only be ended once the slot has started.
        UUID upcomingMeet = insertLiveChat("ACCEPTED", "MEET", LocalDateTime.now().plusMinutes(3));

        for (UUID id : List.of(upcomingChat, upcomingMeet)) {
            assertThrows(ResponseStatusException.class, () ->
                    service.saveReport(id, advisorId, new ReportInput("Summary", "", "", List.of())));
            assertEquals("ACCEPTED", statusOf(id));
        }
    }

    @Test
    void chatThatOpenedEarlyCanBeEndedBeforeTheScheduledStart() {
        // The chat opens 5 minutes before the start; once both sides can talk, the advisor can also end it.
        UUID openEarly = insertLiveChat("ACCEPTED", "CHAT", LocalDateTime.now().plusMinutes(3));
        insertMessage(openEarly, "STUDENT", "I am here early.");

        service.saveReport(openEarly, advisorId, new ReportInput("Wrapped up early", "", "", List.of()));

        assertEquals("COMPLETED", statusOf(openEarly));
    }

    @Test
    void startedMeetOrInPersonSessionCanBeEndedByFilingTheReport() {
        // There is no chat to prove attendance, so no message is required.
        UUID liveMeet = insertLiveChat("ACCEPTED", "MEET", LocalDateTime.now().minusMinutes(10));
        UUID liveOffline = insertLiveChat("ACCEPTED", "OFFLINE", LocalDateTime.now().minusMinutes(1));

        for (UUID id : List.of(liveMeet, liveOffline)) {
            service.saveReport(id, advisorId, new ReportInput("Discussed the plan", "", "", List.of()));
            assertEquals("COMPLETED", statusOf(id));
        }
    }

    @Test
    void onlyTheOwningAdvisorCanFileTheReport() {
        UUID live = insertLiveChat("ACCEPTED", "CHAT", LocalDateTime.now().minusMinutes(10));
        insertMessage(live, "ADVISOR", "Hello");

        assertThrows(ResponseStatusException.class, () ->
                service.saveReport(live, studentId, new ReportInput("Student trying", "", "", List.of())));
        assertEquals("ACCEPTED", statusOf(live));
    }

    @Test
    void studentCanRateOnceConfirmedSessionStartsButNotBefore() {
        UUID startedConfirmed = insertLiveChat("ACCEPTED", "CHAT", LocalDateTime.now().minusMinutes(5));
        UUID upcomingConfirmed = insertLiveChat("ACCEPTED", "CHAT", LocalDateTime.now().plusMinutes(20));
        UUID pendingStarted = insertLiveChat("PENDING", "CHAT", LocalDateTime.now().minusMinutes(5));

        assertDoesNotThrow(() ->
                service.rate(startedConfirmed, studentId, "STUDENT", new RatingInput(5, 5, 5, 5, "Helpful")));
        assertThrows(ResponseStatusException.class, () ->
                service.rate(upcomingConfirmed, studentId, "STUDENT", new RatingInput(5, 5, 5, 5, "Too early")));
        assertThrows(ResponseStatusException.class, () ->
                service.rate(pendingStarted, studentId, "STUDENT", new RatingInput(5, 5, 5, 5, "Not confirmed")));
    }
}
