package vn.edu.fpt.faaps.academic.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.web.server.ResponseStatusException;

/** The academic rules every recorded result must follow, whoever records it. */
class CourseCompletionRulesTest {
    private static final String ECI = UUID.randomUUID().toString();
    private static final String DCD = UUID.randomUUID().toString();
    private static final String SEP = UUID.randomUUID().toString();
    private static final String PMG = UUID.randomUUID().toString();
    private static final String SWP = UUID.randomUUID().toString();
    private static final String SLOT = UUID.randomUUID().toString();

    private JdbcTemplate jdbc;
    private CourseCompletionRules rules;
    private StudentCourseGradeService grades;
    private UUID studentId;

    @BeforeEach
    void setUp() {
        jdbc = new JdbcTemplate(new DriverManagerDataSource(
                "jdbc:h2:mem:rules-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", ""));
        jdbc.execute("CREATE TABLE courses (id VARCHAR(36) PRIMARY KEY, code VARCHAR(20), name VARCHAR(100), credits INT, grading_structure CLOB)");
        jdbc.execute("CREATE TABLE semesters (id VARCHAR(36) PRIMARY KEY, code VARCHAR(20), name VARCHAR(100), start_date DATE, end_date DATE, is_current BOOLEAN)");
        jdbc.execute("CREATE TABLE students (user_id VARCHAR(36) PRIMARY KEY, enrollment_semester_id VARCHAR(36), current_gpa DECIMAL(4,2), total_credits_earned INT, updated_at TIMESTAMP)");
        jdbc.execute("CREATE TABLE student_course_records (id VARCHAR(36) PRIMARY KEY, student_id VARCHAR(36), course_id VARCHAR(36), semester_id VARCHAR(36), final_score DECIMAL(4,2), status VARCHAR(20), attempt_number INT, credits_earned INT, satisfied_via_course_id VARCHAR(36), updated_at TIMESTAMP)");
        jdbc.execute("CREATE TABLE semester_summaries (id VARCHAR(36) PRIMARY KEY, student_id VARCHAR(36), semester_id VARCHAR(36), total_credits_enrolled INT, total_credits_earned INT, semester_gpa DECIMAL(4,2), cumulative_gpa DECIMAL(4,2), updated_at TIMESTAMP)");
        jdbc.execute("CREATE TABLE course_prerequisites (id VARCHAR(36) PRIMARY KEY, course_id VARCHAR(36), prerequisite_course_id VARCHAR(36), group_no INT, type VARCHAR(20), minimum_score DECIMAL(4,2))");
        jdbc.execute("CREATE TABLE academic_blocks (code VARCHAR(32), block_type VARCHAR(24))");
        jdbc.update("INSERT INTO academic_blocks VALUES ('BLOCK_10W', 'MAIN'), ('BLOCK_3W', 'INTENSIVE')");
        studentId = UUID.randomUUID();
        jdbc.update("INSERT INTO semesters VALUES ('su25', 'SU2025', 'Summer 2025', DATE '2025-05-01', DATE '2025-08-31', FALSE)");
        jdbc.update("INSERT INTO semesters VALUES ('fa26', 'FA2026', 'Fall 2026', DATE '2026-09-01', DATE '2026-12-31', TRUE)");
        jdbc.update("INSERT INTO semesters VALUES ('sp30', 'SP2030', 'Spring 2030', DATE '2030-01-01', DATE '2030-04-30', FALSE)");
        jdbc.update("INSERT INTO students VALUES (?, 'su25', 0, 0, CURRENT_TIMESTAMP)", studentId.toString());
        course(ECI, "ECI101");
        course(DCD, "DCD301");
        course(SEP, "SEP490");
        course(PMG, "PMG201c");
        course(SWP, "SWP391");
        course(SLOT, "SE_GRA_ELE");
        prereq(DCD, ECI, 1);
        prereq(SEP, PMG, 1);
        prereq(SEP, SWP, 2);
        rules = new CourseCompletionRules(jdbc);
        grades = new StudentCourseGradeService(jdbc);
    }

    private void course(String id, String code) {
        jdbc.update("INSERT INTO courses VALUES (?, ?, ?, 3, NULL)", id, code, code);
    }

    private void prereq(String course, String required, int group) {
        jdbc.update("INSERT INTO course_prerequisites VALUES (?, ?, ?, ?, 'PREREQUISITE', NULL)",
                UUID.randomUUID().toString(), course, required, group);
    }

    private void record(String course, String term, String status, int attempt) {
        jdbc.update("INSERT INTO student_course_records VALUES (?, ?, ?, ?, 7, ?, ?, 0, NULL, CURRENT_TIMESTAMP)",
                UUID.randomUUID().toString(), studentId.toString(), course, term, status, attempt);
    }

    @Test
    void aCourseNeedsItsPrerequisitePassedInAnEarlierTerm() {
        record(ECI, "su25", "PASSED", 1);
        assertTrue(rules.check(studentId, DCD, "fa26", null).isEmpty());
    }

    @Test
    void prerequisiteStillBeingStudiedMeansTheCourseCannotBePassed() {
        record(ECI, "fa26", "IN_PROGRESS", 1);
        var broken = rules.check(studentId, DCD, "fa26", null);
        assertEquals("PREREQUISITE", broken.get(0).rule());
        assertTrue(broken.get(0).message().contains("DCD301 needs ECI101 passed before FA2026"), broken.toString());
    }

    @Test
    void sameTermOnlyWhenTheCourseRanInTheThreeWeekBlockAfter() {
        record(ECI, "su25", "FAILED", 1);
        record(ECI, "fa26", "PASSED", 2);
        var broken = rules.check(studentId, DCD, "fa26", null);
        assertEquals("PREREQUISITE_SAME_TERM", broken.get(0).rule());
        assertTrue(broken.get(0).message().contains("3-week block"));
        assertTrue(rules.check(studentId, DCD, "fa26", "BLOCK_10W").size() == 1);
        assertTrue(rules.check(studentId, DCD, "fa26", "BLOCK_3W").isEmpty());
    }

    @Test
    void theCapstoneNeedsEveryPrerequisiteGroupAndASlotIsNotACourse() {
        record(SWP, "su25", "PASSED", 1);
        var broken = rules.check(studentId, SEP, "fa26", null);
        assertEquals(1, broken.size());
        assertTrue(broken.get(0).message().contains("SEP490 needs PMG201c"), broken.toString());
        assertEquals("ELECTIVE_SLOT", rules.check(studentId, SLOT, "fa26", null).get(0).rule());
    }

    @Test
    void aTermMustHaveStartedAndNotBeBeforeTheFirstTerm() {
        record(ECI, "su25", "PASSED", 1);
        assertEquals("TERM", rules.check(studentId, DCD, "sp30", null).get(0).rule());
    }

    @Test
    void recordingAResultIsRefusedWithTheReasonAndNothingIsWritten() {
        record(ECI, "fa26", "IN_PROGRESS", 1);
        try {
            grades.saveOverall(studentId, UUID.fromString(DCD), new BigDecimal("8"), true);
            throw new AssertionError("expected a refusal");
        } catch (ResponseStatusException expected) {
            assertEquals(422, expected.getStatusCode().value());
            assertTrue(expected.getReason().contains("ECI101"));
        }
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM student_course_records WHERE course_id = ?",
                Integer.class, DCD));
    }

    @Test
    void aStatedTermAndBlockAreUsedAndTheBlockIsRemembered() {
        record(ECI, "su25", "FAILED", 1);
        record(ECI, "fa26", "PASSED", 2);
        var sheet = grades.saveOverall(studentId, UUID.fromString(DCD), new BigDecimal("8"), true,
                new StudentCourseGradeService.RecordOptions("FA2026", "BLOCK_3W"));
        assertEquals("PASSED", sheet.transcriptStatus());
        assertTrue(sheet.transcriptIssues().isEmpty(), "the 3W block makes it valid");
        assertTrue(grades.checkResult(studentId, UUID.fromString(DCD), StudentCourseGradeService.RecordOptions.NONE).isEmpty(),
                "the remembered block still applies to later edits");
        assertEquals(List.of("fa26"), jdbc.queryForList("SELECT semester_id FROM student_course_records WHERE course_id = ?",
                String.class, DCD));
    }

    @Test
    void aResultAlreadyBreakingARuleIsReported() {
        record(ECI, "fa26", "PASSED", 1);
        record(DCD, "fa26", "PASSED", 1);
        var sheet = grades.sheet(studentId, UUID.fromString(DCD));
        assertTrue(sheet.transcriptIssues().get(0).contains("3-week block"), sheet.transcriptIssues().toString());
    }
}
