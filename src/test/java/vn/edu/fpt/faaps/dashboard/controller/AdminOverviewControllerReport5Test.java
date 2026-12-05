package vn.edu.fpt.faaps.dashboard.controller;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * Report 5 Unit Tests — Module 7: Admin Overview Dashboard & Appointments (dashboard/controller).
 * Baseline: faaps-be commit e44cfbf (Unlikely to change; all endpoints verified live in FE).
 */
public class AdminOverviewControllerReport5Test {

    private AdminOverviewController controller;
    private UUID session1Id;
    private UUID session2Id;
    private UUID session3Id;
    private UUID majorSeId;

    @BeforeEach
    void setUp() {
        JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(
                "jdbc:h2:mem:dash-r5-" + UUID.randomUUID() + ";MODE=MySQL;NON_KEYWORDS=MONTH;DB_CLOSE_DELAY=-1", "sa", ""));
        jdbc.execute("CREATE ALIAS IF NOT EXISTS DATE_FORMAT FOR \""
                + AdminOverviewControllerReport5Test.class.getName() + ".dateFormat\"");
        jdbc.execute("CREATE TABLE roles (id VARCHAR(36) PRIMARY KEY, code VARCHAR(20))");
        jdbc.execute("""
                CREATE TABLE users (
                    id VARCHAR(36) PRIMARY KEY,
                    role_id VARCHAR(36),
                    full_name VARCHAR(255),
                    created_at TIMESTAMP
                )
                """);
        jdbc.execute("CREATE TABLE majors (id VARCHAR(36) PRIMARY KEY, code VARCHAR(20), name VARCHAR(100))");
        jdbc.execute("CREATE TABLE curriculum_versions (id VARCHAR(36) PRIMARY KEY, major_id VARCHAR(36), version VARCHAR(20))");
        jdbc.execute("CREATE TABLE students (user_id VARCHAR(36) PRIMARY KEY, major_id VARCHAR(36))");
        jdbc.execute("""
                CREATE TABLE advising_sessions (
                    id VARCHAR(36) PRIMARY KEY,
                    student_id VARCHAR(36),
                    advisor_id VARCHAR(36),
                    scheduled_at TIMESTAMP,
                    ended_at TIMESTAMP,
                    location VARCHAR(100),
                    agenda VARCHAR(255),
                    summary VARCHAR(500),
                    consultation_summary VARCHAR(500),
                    status VARCHAR(20),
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
                    is_read BOOLEAN DEFAULT FALSE,
                    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
                )
                """);

        majorSeId = UUID.randomUUID();
        String stuId = UUID.randomUUID().toString();
        String advId = UUID.randomUUID().toString();
        session1Id = UUID.randomUUID();
        session2Id = UUID.randomUUID();
        session3Id = UUID.randomUUID();

        jdbc.execute("INSERT INTO roles VALUES ('r-stu', 'STUDENT'), ('r-adv', 'ADVISOR')");
        jdbc.update("INSERT INTO majors VALUES (?, 'SE', 'Software Engineering')", majorSeId.toString());
        jdbc.update("INSERT INTO curriculum_versions VALUES (?, ?, 'K18')", UUID.randomUUID().toString(), majorSeId.toString());
        jdbc.update("INSERT INTO users VALUES (?, 'r-stu', 'Nguyen Van Luong', ?)",
                stuId, Timestamp.valueOf(LocalDateTime.of(2026, 9, 15, 9, 0)));
        jdbc.update("INSERT INTO users VALUES (?, 'r-adv', 'Nguyen Thi Thu Ha', ?)",
                advId, Timestamp.valueOf(LocalDateTime.of(2026, 9, 1, 9, 0)));
        jdbc.update("INSERT INTO students VALUES (?, ?)", stuId, majorSeId.toString());

        jdbc.update("""
                INSERT INTO advising_sessions (id, student_id, advisor_id, scheduled_at, ended_at, location, agenda, summary, consultation_summary, status)
                VALUES (?, ?, ?, ?, ?, 'Online', 'Roadmap check', 'Initial note', 'Summary 1', 'COMPLETED')
                """, session1Id.toString(), stuId, advId,
                Timestamp.valueOf(LocalDateTime.of(2026, 10, 10, 9, 0)),
                Timestamp.valueOf(LocalDateTime.of(2026, 10, 10, 9, 30)));
        jdbc.update("""
                INSERT INTO advising_sessions (id, student_id, advisor_id, scheduled_at, ended_at, location, agenda, summary, consultation_summary, status)
                VALUES (?, ?, ?, ?, ?, 'Room 201', 'Probation follow-up', NULL, NULL, 'NO_SHOW')
                """, session2Id.toString(), stuId, advId,
                Timestamp.valueOf(LocalDateTime.of(2026, 11, 20, 14, 0)),
                Timestamp.valueOf(LocalDateTime.of(2026, 11, 20, 14, 30)));
        jdbc.update("""
                INSERT INTO advising_sessions (id, student_id, advisor_id, scheduled_at, ended_at, location, agenda, summary, consultation_summary, status)
                VALUES (?, ?, ?, ?, ?, 'Online', 'OJT check', NULL, NULL, 'SCHEDULED')
                """, session3Id.toString(), stuId, advId,
                Timestamp.valueOf(LocalDateTime.of(2026, 12, 1, 10, 0)),
                Timestamp.valueOf(LocalDateTime.of(2026, 12, 1, 10, 30)));

        controller = new AdminOverviewController(jdbc);
    }

    @Test
    @DisplayName("UT-DSH-003 [B]: newStudents accepts single-month boundary (startMonth == endMonth) and filters by majorId")
    void newStudentsSingleMonthBoundary() {
        List<AdminOverviewController.MonthlyCount> counts = controller.newStudents("2026-09", "2026-09", majorSeId);
        assertEquals(1, counts.size());
        assertEquals("2026-09", counts.get(0).month());
        assertEquals(1L, counts.get(0).students());

        List<AdminOverviewController.MonthlyCount> otherMajor = controller.newStudents("2026-09", "2026-09", UUID.randomUUID());
        assertTrue(otherMajor.isEmpty());
    }

    @Test
    @DisplayName("UT-DSH-004 [B/A]: appointments supports pagination & status filtering and rejects invalid page/size/status")
    void appointmentsPaginationAndValidationBoundaries() {
        AdminOverviewController.Page<AdminOverviewController.Appointment> page0 = controller.appointments(null, null, 0, 2);
        assertEquals(3L, page0.totalElements());
        assertEquals(2L, page0.totalPages());
        assertEquals(2, page0.items().size());

        AdminOverviewController.Page<AdminOverviewController.Appointment> filtered = controller.appointments("COMPLETED", "Roadmap", 0, 10);
        assertEquals(1L, filtered.totalElements());
        assertEquals(session1Id.toString(), filtered.items().get(0).id());

        assertThrows(IllegalArgumentException.class, () -> controller.appointments(null, null, -1, 10));
        assertThrows(IllegalArgumentException.class, () -> controller.appointments(null, null, 0, 0));
        assertThrows(IllegalArgumentException.class, () -> controller.appointments(null, null, 0, 101));
        assertThrows(IllegalArgumentException.class, () -> controller.appointments("INVALID_STATE", null, 0, 10));
    }

    @Test
    @DisplayName("UT-DSH-005 [N/A]: appointment(UUID) returns detail for existing session and throws NotFound for unknown UUID")
    void appointmentFindByIdAndNotFound() {
        AdminOverviewController.Appointment found = controller.appointment(session1Id);
        assertEquals("Roadmap check", found.agenda());
        assertEquals("COMPLETED", found.status());

        assertThrows(RuntimeException.class, () -> controller.appointment(UUID.randomUUID()));
    }

    @Test
    @DisplayName("UT-DSH-006 [N/A]: updateAppointmentStatus transitions valid status with note and rejects null/invalid status")
    void updateAppointmentStatusValidAndInvalid() {
        AdminOverviewController.Appointment updated = controller.updateAppointmentStatus(
                session3Id, new AdminOverviewController.UpdateAppointmentStatus("completed", "Verified OJT eligibility"));
        assertEquals("COMPLETED", updated.status());
        // When consultation_summary is null on a COMPLETED session, AdminAppointmentQuery surfaces summary as consultationSummary
        assertEquals("Verified OJT eligibility", updated.consultationSummary());

        assertThrows(IllegalStateException.class, () -> controller.updateAppointmentStatus(
                session2Id, new AdminOverviewController.UpdateAppointmentStatus("cancelled", "Student rescheduled")));

        assertThrows(IllegalArgumentException.class, () -> controller.updateAppointmentStatus(session3Id, null));
        assertThrows(IllegalArgumentException.class, () -> controller.updateAppointmentStatus(
                session3Id, new AdminOverviewController.UpdateAppointmentStatus("PENDING", "Not allowed")));
        assertThrows(RuntimeException.class, () -> controller.updateAppointmentStatus(
                UUID.randomUUID(), new AdminOverviewController.UpdateAppointmentStatus("CANCELLED", "Missing ID")));
    }

    public static String dateFormat(Timestamp ts, String pattern) {
        if (ts == null) {
            return null;
        }
        LocalDateTime dt = ts.toLocalDateTime();
        return String.format("%04d-%02d", dt.getYear(), dt.getMonthValue());
    }

    @Test
    @DisplayName("UT-DSH-007 [N]: appointmentSummary returns accurate counts across all status buckets")
    void appointmentSummaryCountsByStatus() {
        Map<String, Long> summary = controller.appointmentSummary();
        assertEquals(3L, summary.get("total"));
        assertEquals(1L, summary.get("scheduled"));
        assertEquals(1L, summary.get("completed"));
        assertEquals(0L, summary.get("cancelled"));
        assertEquals(1L, summary.get("noShow"));
    }
}
