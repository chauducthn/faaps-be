package vn.edu.fpt.faaps.appointment;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.web.server.ResponseStatusException;
import vn.edu.fpt.faaps.appointment.dto.AppointmentDtos.BookedAppointmentDto;
import vn.edu.fpt.faaps.appointment.dto.AppointmentDtos.BulkDeleteHistoryResultDto;
import vn.edu.fpt.faaps.appointment.service.AppointmentService;

class AppointmentHistoryDeleteTest {

    private JdbcTemplate jdbc;
    private AppointmentService service;
    private UUID advisorId;
    private UUID studentId;
    private UUID otherStudentId;

    @BeforeEach
    void setUp() {
        DriverManagerDataSource ds = new DriverManagerDataSource(
                "jdbc:h2:mem:appt-history-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        jdbc = new JdbcTemplate(ds);

        jdbc.execute("CREATE TABLE users (id VARCHAR(36) PRIMARY KEY, full_name VARCHAR(255))");
        jdbc.execute("CREATE TABLE students (user_id VARCHAR(36) PRIMARY KEY, student_code VARCHAR(50))");
        jdbc.execute("CREATE TABLE advisors (user_id VARCHAR(36) PRIMARY KEY)");
        jdbc.execute("""
                CREATE TABLE advising_sessions (
                    id VARCHAR(36) PRIMARY KEY,
                    student_id VARCHAR(36),
                    advisor_id VARCHAR(36),
                    advising_request_id VARCHAR(36),
                    scheduled_at TIMESTAMP,
                    ended_at TIMESTAMP,
                    duration_minutes INT,
                    agenda TEXT,
                    status VARCHAR(30),
                    summary TEXT,
                    consultation_summary TEXT,
                    created_at TIMESTAMP,
                    consultation_mode VARCHAR(10),
                    location VARCHAR(255),
                    meeting_link VARCHAR(500),
                    confirmed_at TIMESTAMP,
                    report_submitted_at TIMESTAMP
                )
                """);

        advisorId = UUID.randomUUID();
        studentId = UUID.randomUUID();
        otherStudentId = UUID.randomUUID();
        jdbc.update("INSERT INTO users (id, full_name) VALUES (?, ?)", advisorId.toString(), "Do Van Mai");
        jdbc.update("INSERT INTO users (id, full_name) VALUES (?, ?)", studentId.toString(), "Student A");
        jdbc.update("INSERT INTO users (id, full_name) VALUES (?, ?)", otherStudentId.toString(), "Student B");
        jdbc.update("INSERT INTO advisors (user_id) VALUES (?)", advisorId.toString());
        jdbc.update("INSERT INTO students (user_id, student_code) VALUES (?, ?)", studentId.toString(), "SE190001");
        jdbc.update("INSERT INTO students (user_id, student_code) VALUES (?, ?)", otherStudentId.toString(), "SE190002");

        service = new AppointmentService(jdbc);
    }

    private UUID insertSession(UUID ownerStudentId, String status, LocalDateTime start, LocalDateTime end) {
        UUID id = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO advising_sessions
                (id, student_id, advisor_id, scheduled_at, ended_at, duration_minutes, agenda, status, created_at, consultation_mode)
                VALUES (?, ?, ?, ?, ?, 60, 'Agenda', ?, CURRENT_TIMESTAMP, 'CHAT')
                """, id.toString(), ownerStudentId.toString(), advisorId.toString(),
                Timestamp.valueOf(start), Timestamp.valueOf(end), status);
        return id;
    }

    @Test
    void hidesOnlyOwnedHistoryAppointmentsAndPreservesUpcomingAndOtherStudents() {
        LocalDateTime now = LocalDateTime.now();
        UUID completedId = insertSession(studentId, "COMPLETED", now.minusDays(2), now.minusDays(2).plusHours(1));
        UUID cancelledId = insertSession(studentId, "CANCELLED", now.minusDays(1), now.minusDays(1).plusHours(1));
        UUID upcomingId = insertSession(studentId, "PENDING", now.plusDays(1), now.plusDays(1).plusHours(1));
        UUID otherHistoryId = insertSession(otherStudentId, "COMPLETED", now.minusDays(2), now.minusDays(2).plusHours(1));

        BulkDeleteHistoryResultDto first = service.hideStudentHistoryAppointments(
                studentId, List.of(completedId, cancelledId, upcomingId, otherHistoryId));
        assertEquals(2, first.deletedCount());

        // Idempotent repeat call hides nothing more.
        BulkDeleteHistoryResultDto repeat = service.hideStudentHistoryAppointments(
                studentId, List.of(completedId, cancelledId));
        assertEquals(0, repeat.deletedCount());

        List<BookedAppointmentDto> remaining = service.getStudentAppointments(studentId);
        assertEquals(1, remaining.size());
        assertEquals(upcomingId.toString(), remaining.get(0).id());

        // Other student's appointment remains untouched.
        assertEquals(1, service.getStudentAppointments(otherStudentId).size());
    }

    @Test
    void rejectsEmptyOrOverLimitRequests() {
        ResponseStatusException emptyEx = assertThrows(ResponseStatusException.class,
                () -> service.hideStudentHistoryAppointments(studentId, List.of()));
        assertEquals(HttpStatus.BAD_REQUEST, emptyEx.getStatusCode());

        List<UUID> tooMany = new ArrayList<>();
        for (int i = 0; i < 101; i++) {
            tooMany.add(UUID.randomUUID());
        }
        ResponseStatusException overEx = assertThrows(ResponseStatusException.class,
                () -> service.hideStudentHistoryAppointments(studentId, tooMany));
        assertEquals(HttpStatus.BAD_REQUEST, overEx.getStatusCode());
    }
}
