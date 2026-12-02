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
import vn.edu.fpt.faaps.appointment.dto.AppointmentDtos.AdvisorAppointmentDto;
import vn.edu.fpt.faaps.appointment.dto.AppointmentDtos.BulkDeleteHistoryResultDto;
import vn.edu.fpt.faaps.appointment.service.AppointmentService;

class AdvisorAppointmentBulkDeleteTest {

    private JdbcTemplate jdbc;
    private AppointmentService service;
    private UUID advisorId;
    private UUID otherAdvisorId;
    private UUID studentId;

    @BeforeEach
    void setUp() {
        DriverManagerDataSource ds = new DriverManagerDataSource(
                "jdbc:h2:mem:advisor-bulk-del-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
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
        otherAdvisorId = UUID.randomUUID();
        studentId = UUID.randomUUID();
        jdbc.update("INSERT INTO users (id, full_name) VALUES (?, ?)", advisorId.toString(), "Advisor A");
        jdbc.update("INSERT INTO users (id, full_name) VALUES (?, ?)", otherAdvisorId.toString(), "Advisor B");
        jdbc.update("INSERT INTO users (id, full_name) VALUES (?, ?)", studentId.toString(), "Student A");
        jdbc.update("INSERT INTO advisors (user_id) VALUES (?)", advisorId.toString());
        jdbc.update("INSERT INTO advisors (user_id) VALUES (?)", otherAdvisorId.toString());
        jdbc.update("INSERT INTO students (user_id, student_code) VALUES (?, ?)", studentId.toString(), "SE190001");

        service = new AppointmentService(jdbc);
    }

    private UUID insertSession(UUID ownerAdvisorId, String status, LocalDateTime start) {
        UUID id = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO advising_sessions
                (id, student_id, advisor_id, scheduled_at, ended_at, duration_minutes, agenda, status, created_at, consultation_mode)
                VALUES (?, ?, ?, ?, ?, 60, 'Agenda', ?, CURRENT_TIMESTAMP, 'CHAT')
                """, id.toString(), studentId.toString(), ownerAdvisorId.toString(),
                Timestamp.valueOf(start), Timestamp.valueOf(start.plusHours(1)), status);
        return id;
    }

    @Test
    void deletesOnlyClosedStatusesOwnedByAdvisor() {
        LocalDateTime now = LocalDateTime.now();
        UUID completedId = insertSession(advisorId, "COMPLETED", now.minusDays(2));
        UUID rejectedId = insertSession(advisorId, "REJECTED", now.minusDays(1));
        UUID noShowId = insertSession(advisorId, "NO_SHOW", now.minusDays(1));
        UUID cancelledId = insertSession(advisorId, "CANCELLED", now.minusDays(3));
        UUID expiredId = insertSession(advisorId, "EXPIRED", now.minusDays(4));
        UUID pendingId = insertSession(advisorId, "PENDING", now.plusDays(1));
        UUID acceptedId = insertSession(advisorId, "ACCEPTED", now.plusDays(2));
        UUID awaitingId = insertSession(advisorId, "AWAITING_REPORT", now.minusHours(2));
        UUID otherAdvisorCompleted = insertSession(otherAdvisorId, "COMPLETED", now.minusDays(2));

        BulkDeleteHistoryResultDto result = service.hideAdvisorAppointments(
                advisorId,
                List.of(completedId, rejectedId, noShowId, cancelledId, expiredId,
                        pendingId, acceptedId, awaitingId, otherAdvisorCompleted));

        assertEquals(5, result.deletedCount());

        List<AdvisorAppointmentDto> remaining = service.getAdvisorAppointments(advisorId, null, null, null);
        assertEquals(3, remaining.size());
        assertEquals(
                List.of(awaitingId.toString(), pendingId.toString(), acceptedId.toString()),
                remaining.stream().map(AdvisorAppointmentDto::id).toList());

        // Student still sees their own records (soft-hide does not destroy student/admin audit).
        assertEquals(9, service.getStudentAppointments(studentId).size());
    }

    @Test
    void rejectsEmptyOrOversizedBulkRequests() {
        ResponseStatusException emptyEx = assertThrows(
                ResponseStatusException.class,
                () -> service.hideAdvisorAppointments(advisorId, List.of()));
        assertEquals(HttpStatus.BAD_REQUEST, emptyEx.getStatusCode());

        List<UUID> tooMany = new ArrayList<>();
        for (int i = 0; i < 101; i++) {
            tooMany.add(UUID.randomUUID());
        }
        ResponseStatusException maxEx = assertThrows(
                ResponseStatusException.class,
                () -> service.hideAdvisorAppointments(advisorId, tooMany));
        assertEquals(HttpStatus.BAD_REQUEST, maxEx.getStatusCode());
    }
}
