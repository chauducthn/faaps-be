package vn.edu.fpt.faaps.academic.service;

import static org.junit.jupiter.api.Assertions.*;

import java.math.BigDecimal;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * Report 5 Unit Tests — BR-19: AcademicWarningScheduler daily warning job (Normal, Boundary, Abnormal).
 */
class AcademicWarningSchedulerReport5Test {

    private JdbcTemplate jdbc;
    private AcademicWarningScheduler scheduler;
    private String semesterId;
    private String adminId;

    @BeforeEach
    void setUp() {
        jdbc = new JdbcTemplate(new DriverManagerDataSource(
                "jdbc:h2:mem:warn-r5-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", ""));
        jdbc.execute("""
                CREATE TABLE semesters (
                    id VARCHAR(36) PRIMARY KEY,
                    is_current BOOLEAN,
                    start_date DATE
                )
                """);
        jdbc.execute("""
                CREATE TABLE admin_account (
                    singleton_id INT PRIMARY KEY,
                    user_id VARCHAR(36)
                )
                """);
        jdbc.execute("""
                CREATE TABLE students (
                    user_id VARCHAR(36) PRIMARY KEY,
                    current_gpa DECIMAL(4,2),
                    academic_status VARCHAR(20)
                )
                """);
        jdbc.execute("""
                CREATE TABLE student_course_records (
                    id VARCHAR(36) PRIMARY KEY,
                    student_id VARCHAR(36),
                    course_id VARCHAR(36),
                    final_score DECIMAL(4,2),
                    status VARCHAR(20)
                )
                """);
        jdbc.execute("""
                CREATE TABLE student_course_attendance (
                    id VARCHAR(36) PRIMARY KEY,
                    student_id VARCHAR(36),
                    absent_sessions INT,
                    total_sessions INT,
                    absent_rate DECIMAL(5,2),
                    result VARCHAR(20)
                )
                """);
        jdbc.execute("""
                CREATE TABLE academic_warnings (
                    id VARCHAR(36) PRIMARY KEY,
                    student_id VARCHAR(36),
                    semester_id VARCHAR(36),
                    warning_type VARCHAR(30),
                    severity VARCHAR(30),
                    description VARCHAR(500),
                    action_required VARCHAR(500),
                    issued_by_user_id VARCHAR(36),
                    resolved_at TIMESTAMP NULL,
                    created_at TIMESTAMP,
                    updated_at TIMESTAMP
                )
                """);
        jdbc.execute("""
                CREATE TABLE notifications (
                    id VARCHAR(36) PRIMARY KEY,
                    recipient_user_id VARCHAR(36),
                    notification_type VARCHAR(30),
                    title VARCHAR(255),
                    message VARCHAR(500),
                    related_student_id VARCHAR(36),
                    is_read BOOLEAN,
                    created_at TIMESTAMP
                )
                """);

        semesterId = UUID.randomUUID().toString();
        adminId = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO semesters VALUES (?, TRUE, DATE '2026-09-01')", semesterId);
        jdbc.update("INSERT INTO admin_account VALUES (1, ?)", adminId);
        scheduler = new AcademicWarningScheduler(jdbc);
    }

    @Test
    @DisplayName("BR-19 [Normal]: issues LOW_GPA WARNING for GPA 4.50 and PROBATION for GPA 3.50, plus student notification")
    void issuesLowGpaWarningsWithCorrectSeverity() {
        UUID stuWarn = UUID.randomUUID();
        UUID stuProb = UUID.randomUUID();
        jdbc.update("INSERT INTO students VALUES (?, 4.50, 'ACTIVE')", stuWarn.toString());
        jdbc.update("INSERT INTO students VALUES (?, 3.50, 'ACTIVE')", stuProb.toString());

        assertEquals(1, scheduler.syncStudentWarnings(stuWarn));
        assertEquals(1, scheduler.syncStudentWarnings(stuProb));

        assertEquals("WARNING", jdbc.queryForObject(
                "SELECT severity FROM academic_warnings WHERE student_id = ? AND warning_type = 'LOW_GPA'",
                String.class, stuWarn.toString()));
        assertEquals("PROBATION", jdbc.queryForObject(
                "SELECT severity FROM academic_warnings WHERE student_id = ? AND warning_type = 'LOW_GPA'",
                String.class, stuProb.toString()));
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM notifications WHERE notification_type = 'WARNING'", Integer.class));
    }

    @Test
    @DisplayName("BR-19 [Boundary]: GPA exactly 5.00 and recovered failed courses produce 0 warnings")
    void safeGpaBoundaryAndRecoveredCoursesProduceZeroWarnings() {
        UUID stu = UUID.randomUUID();
        String courseId = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO students VALUES (?, 5.00, 'ACTIVE')", stu.toString());
        jdbc.update("INSERT INTO student_course_records VALUES (?, ?, ?, 3.00, 'FAILED')",
                UUID.randomUUID().toString(), stu.toString(), courseId);
        jdbc.update("INSERT INTO student_course_records VALUES (?, ?, ?, 7.00, 'PASSED')",
                UUID.randomUUID().toString(), stu.toString(), courseId);

        assertEquals(0, scheduler.syncStudentWarnings(stu));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM academic_warnings", Integer.class));
    }

    @Test
    @DisplayName("BR-19 [Boundary]: unrecovered failed course counts map 1->WARNING, 2->PROBATION, 3->FINAL_WARNING")
    void failedCourseSeverityEscalation() {
        UUID s1 = UUID.randomUUID();
        UUID s2 = UUID.randomUUID();
        UUID s3 = UUID.randomUUID();
        jdbc.update("INSERT INTO students VALUES (?, 7.00, 'ACTIVE')", s1.toString());
        jdbc.update("INSERT INTO students VALUES (?, 7.00, 'ACTIVE')", s2.toString());
        jdbc.update("INSERT INTO students VALUES (?, 7.00, 'ACTIVE')", s3.toString());

        insertFailed(s1, 1);
        insertFailed(s2, 2);
        insertFailed(s3, 3);

        assertEquals(3, scheduler.syncAllStudentWarnings());
        assertEquals("WARNING", severityFor(s1, "FAILED_COURSES"));
        assertEquals("PROBATION", severityFor(s2, "FAILED_COURSES"));
        assertEquals("FINAL_WARNING", severityFor(s3, "FAILED_COURSES"));
    }

    @Test
    @DisplayName("BR-19 [Normal]: attendance WARNING and FAIL create ATTENDANCE warnings with matching severity")
    void attendanceWarningAndFailSeverity() {
        UUID sWarn = UUID.randomUUID();
        UUID sFail = UUID.randomUUID();
        jdbc.update("INSERT INTO students VALUES (?, 8.00, 'ACTIVE')", sWarn.toString());
        jdbc.update("INSERT INTO students VALUES (?, 8.00, 'ACTIVE')", sFail.toString());
        jdbc.update("INSERT INTO student_course_attendance VALUES (?, ?, 2, 20, 10.00, 'WARNING')",
                UUID.randomUUID().toString(), sWarn.toString());
        jdbc.update("INSERT INTO student_course_attendance VALUES (?, ?, 5, 20, 25.00, 'FAIL')",
                UUID.randomUUID().toString(), sFail.toString());

        assertEquals(2, scheduler.syncAllStudentWarnings());
        assertEquals("WARNING", severityFor(sWarn, "ATTENDANCE"));
        assertEquals("PROBATION", severityFor(sFail, "ATTENDANCE"));
    }

    @Test
    @DisplayName("BR-19 [Boundary]: re-running daily warning job is idempotent and does not duplicate unresolved warnings")
    void dailyJobIsIdempotent() {
        UUID stu = UUID.randomUUID();
        jdbc.update("INSERT INTO students VALUES (?, 4.20, 'ACTIVE')", stu.toString());
        insertFailed(stu, 1);

        assertEquals(2, scheduler.syncAllStudentWarnings());
        assertEquals(0, scheduler.syncAllStudentWarnings());
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM academic_warnings", Integer.class));
    }

    @Test
    @DisplayName("BR-19 [Abnormal]: returns 0 safely when no semester exists or student UUID is unknown")
    void handlesMissingSemesterAndUnknownStudentSafely() {
        assertEquals(0, scheduler.syncStudentWarnings(UUID.randomUUID()));

        jdbc.update("DELETE FROM semesters");
        UUID stu = UUID.randomUUID();
        jdbc.update("INSERT INTO students VALUES (?, 3.00, 'ACTIVE')", stu.toString());
        assertEquals(0, scheduler.syncStudentWarnings(stu));
        assertDoesNotThrow(() -> scheduler.runDailyWarningCheck());
    }

    private void insertFailed(UUID studentId, int count) {
        for (int i = 0; i < count; i++) {
            jdbc.update("INSERT INTO student_course_records VALUES (?, ?, ?, 2.50, 'FAILED')",
                    UUID.randomUUID().toString(), studentId.toString(), UUID.randomUUID().toString());
        }
    }

    private String severityFor(UUID studentId, String type) {
        return jdbc.queryForObject(
                "SELECT severity FROM academic_warnings WHERE student_id = ? AND warning_type = ?",
                String.class, studentId.toString(), type);
    }
}
