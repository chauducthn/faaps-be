package vn.edu.fpt.faaps.academic.service;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.math.BigDecimal;
import java.sql.Date;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import vn.edu.fpt.faaps.academic.dto.TranscriptDtos.ImportRow;

class TranscriptScoreRecalculatorTest {

    private JdbcTemplate jdbc;
    private UUID studentId;
    private String cvId;
    private String semId;

    @BeforeEach
    void setUp() {
        jdbc = new JdbcTemplate(new DriverManagerDataSource(
                "jdbc:h2:mem:transcript-sem-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", ""));
        jdbc.execute("""
                CREATE TABLE students (
                    user_id VARCHAR(36) PRIMARY KEY,
                    curriculum_version_id VARCHAR(36),
                    current_semester INT,
                    current_gpa DECIMAL(4,2),
                    total_credits_earned INT,
                    updated_at TIMESTAMP
                )""");
        jdbc.execute("CREATE TABLE courses (id VARCHAR(36) PRIMARY KEY, code VARCHAR(50), credits INT)");
        jdbc.execute("""
                CREATE TABLE curriculum_courses (
                    id VARCHAR(36) PRIMARY KEY,
                    curriculum_version_id VARCHAR(36),
                    course_id VARCHAR(36),
                    semester_number INT
                )""");
        jdbc.execute("CREATE TABLE semesters (id VARCHAR(36) PRIMARY KEY, code VARCHAR(20), start_date DATE)");
        jdbc.execute("""
                CREATE TABLE student_course_records (
                    id VARCHAR(36) PRIMARY KEY,
                    student_id VARCHAR(36),
                    course_id VARCHAR(36),
                    semester_id VARCHAR(36),
                    final_score DECIMAL(4,2),
                    status VARCHAR(20),
                    attempt_number INT,
                    credits_earned INT,
                    updated_at TIMESTAMP
                )""");
        jdbc.execute("""
                CREATE TABLE semester_summaries (
                    id VARCHAR(36) PRIMARY KEY,
                    student_id VARCHAR(36),
                    semester_id VARCHAR(36),
                    total_credits_enrolled INT,
                    total_credits_earned INT,
                    semester_gpa DECIMAL(4,2),
                    cumulative_gpa DECIMAL(4,2),
                    updated_at TIMESTAMP
                )""");

        studentId = UUID.randomUUID();
        cvId = UUID.randomUUID().toString();
        semId = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO semesters VALUES (?, 'FA2026', ?)", semId, Date.valueOf("2026-09-01"));
        jdbc.update("INSERT INTO students VALUES (?, ?, 1, 0, 0, CURRENT_TIMESTAMP)", studentId.toString(), cvId);

        addCurriculumCourse("c0", "VOV114", 2, 0);
        addCurriculumCourse("c1", "PRF192", 3, 1);
        addCurriculumCourse("c2", "PRO192", 3, 2);
        addCurriculumCourse("c3", "CSD201", 3, 3);
        addCurriculumCourse("c8", "PRM392", 3, 8);
        addCurriculumCourse("c9a", "VNR202", 2, 9);
        addCurriculumCourse("c9b", "SEP490", 10, 9);
    }

    @Test
    void advancesNewStudentFromSemester1ToSemester9OnTranscriptImport() {
        List<ImportRow> rows = List.of(
                row("c1", "PRF192", "8.0", "PASSED"),
                row("c2", "PRO192", "8.1", "PASSED"),
                row("c8", "PRM392", "8.6", "PASSED"),
                row("c9a", "VNR202", "7.9", "PASSED"),
                row("c9b", "SEP490", null, "IN_PROGRESS"));

        TranscriptScoreRecalculator.applyRowsAndRecalculate(jdbc, studentId, rows, false);

        assertEquals(9, currentSemester());
    }

    @Test
    void advancesToNextSemesterWhenHighestCompletedTermHasAllCoursesPassed() {
        List<ImportRow> rows = List.of(
                row("c1", "PRF192", "8.0", "PASSED"),
                row("c2", "PRO192", "8.1", "PASSED"));

        TranscriptScoreRecalculator.applyRowsAndRecalculate(jdbc, studentId, rows, false);

        assertEquals(3, currentSemester());
    }

    @Test
    void capsAtMaxCurriculumSemesterWhenAllSemestersPassed() {
        List<ImportRow> rows = List.of(
                row("c9a", "VNR202", "7.9", "PASSED"),
                row("c9b", "SEP490", "8.5", "PASSED"));

        TranscriptScoreRecalculator.applyRowsAndRecalculate(jdbc, studentId, rows, false);

        assertEquals(9, currentSemester());
    }

    @Test
    void replaceAllRecalculatesDownwardWhileIncrementalDoesNotRegress() {
        jdbc.update("UPDATE students SET current_semester = 6 WHERE user_id = ?", studentId.toString());

        TranscriptScoreRecalculator.applyRowsAndRecalculate(
                jdbc, studentId, List.of(row("c1", "PRF192", "7.5", "PASSED")), false);
        assertEquals(6, currentSemester());

        TranscriptScoreRecalculator.applyRowsAndRecalculate(
                jdbc, studentId, List.of(row("c1", "PRF192", "7.5", "PASSED")), true);
        assertEquals(2, currentSemester());
    }

    @Test
    void prepOnlyTranscriptKeepsSemester1() {
        TranscriptScoreRecalculator.applyRowsAndRecalculate(
                jdbc, studentId, List.of(row("c0", "VOV114", "6.0", "PASSED")), false);

        assertEquals(1, currentSemester());
    }

    private void addCurriculumCourse(String id, String code, int credits, int semesterNumber) {
        jdbc.update("INSERT INTO courses VALUES (?, ?, ?)", id, code, credits);
        jdbc.update("INSERT INTO curriculum_courses VALUES (?, ?, ?, ?)",
                UUID.randomUUID().toString(), cvId, id, semesterNumber);
    }

    private ImportRow row(String courseId, String code, String score, String status) {
        return new ImportRow(1, code, "FA2026", score == null ? null : new BigDecimal(score), status, 1,
                courseId, semId, null);
    }

    private Integer currentSemester() {
        return jdbc.queryForObject("SELECT current_semester FROM students WHERE user_id = ?",
                Integer.class, studentId.toString());
    }
}
