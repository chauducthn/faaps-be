package vn.edu.fpt.faaps.ai.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import vn.edu.fpt.faaps.academic.service.StudentCourseGradeService;

/** The Draft and grade changes the advisor proposes: previewed with warnings, applied only on confirm. */
class AiStudentActionsTest {
    private static final String PRF192 = "Pass criteria: Min Avg Mark >= 5 / 10\n"
            + "• Assignment (on-going, 1 part): 40.0% | Criteria: >0\n"
            + "• Practical Exam (Final exam, 1 part): 60.0% | Criteria: 4";

    private static final String ECI = UUID.randomUUID().toString();
    private static final String DCD = UUID.randomUUID().toString();
    private static final String PRF = UUID.randomUUID().toString();

    private JdbcTemplate jdbc;
    private AiStudentActions actions;
    private UUID studentId;

    @BeforeEach
    void setUp() {
        jdbc = new JdbcTemplate(new DriverManagerDataSource(
                "jdbc:h2:mem:ai-actions-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", ""));
        jdbc.execute("CREATE TABLE courses (id VARCHAR(36) PRIMARY KEY, code VARCHAR(20), name VARCHAR(100), credits INT, grading_structure CLOB)");
        jdbc.execute("CREATE TABLE semesters (id VARCHAR(36) PRIMARY KEY, code VARCHAR(20), name VARCHAR(100), start_date DATE, end_date DATE, is_current BOOLEAN)");
        jdbc.execute("CREATE TABLE students (user_id VARCHAR(36) PRIMARY KEY, curriculum_version_id VARCHAR(36), current_gpa DECIMAL(4,2), total_credits_earned INT, updated_at TIMESTAMP)");
        jdbc.execute("CREATE TABLE curriculum_courses (curriculum_version_id VARCHAR(36), course_id VARCHAR(36))");
        jdbc.execute("CREATE TABLE student_course_records (id VARCHAR(36) PRIMARY KEY, student_id VARCHAR(36), course_id VARCHAR(36), semester_id VARCHAR(36), final_score DECIMAL(4,2), status VARCHAR(20), attempt_number INT, credits_earned INT, satisfied_via_course_id VARCHAR(36), updated_at TIMESTAMP)");
        jdbc.execute("CREATE TABLE semester_summaries (id VARCHAR(36) PRIMARY KEY, student_id VARCHAR(36), semester_id VARCHAR(36), total_credits_enrolled INT, total_credits_earned INT, semester_gpa DECIMAL(4,2), cumulative_gpa DECIMAL(4,2), updated_at TIMESTAMP)");
        jdbc.execute("CREATE TABLE course_prerequisites (id VARCHAR(36) PRIMARY KEY, course_id VARCHAR(36), prerequisite_course_id VARCHAR(36), group_no INT, type VARCHAR(20), minimum_score DECIMAL(4,2))");
        jdbc.execute("CREATE TABLE student_block_placements (student_id VARCHAR(36), course_code VARCHAR(64), semester_number INT, block_code VARCHAR(32), plan_mode VARCHAR(16), note VARCHAR(255), updated_at TIMESTAMP, PRIMARY KEY (student_id, course_code))");
        jdbc.execute("CREATE TABLE academic_blocks (code VARCHAR(32), block_type VARCHAR(24), is_active BOOLEAN, sort_order INT)");
        jdbc.update("INSERT INTO academic_blocks VALUES ('BLOCK_10W', 'MAIN', TRUE, 2)");

        studentId = UUID.randomUUID();
        jdbc.update("INSERT INTO students VALUES (?, 'cv', 0, 0, CURRENT_TIMESTAMP)", studentId.toString());
        jdbc.update("INSERT INTO semesters VALUES ('fa26', 'FA2026', 'Fall 2026', DATE '2026-09-01', DATE '2026-12-31', TRUE)");
        course(ECI, "ECI101", null);
        course(DCD, "DCD301", null);
        course(PRF, "PRF192", PRF192);
        jdbc.update("INSERT INTO course_prerequisites VALUES ('p1', ?, ?, 1, 'PREREQUISITE', NULL)", DCD, ECI);
        actions = new AiStudentActions(jdbc, new StudentCourseGradeService(jdbc));
    }

    private void course(String id, String code, String grading) {
        jdbc.update("INSERT INTO courses VALUES (?, ?, ?, 3, ?)", id, code, code + " name", grading);
        jdbc.update("INSERT INTO curriculum_courses VALUES ('cv', ?)", id);
    }

    @Test
    void draftAddWarnsAboutPrerequisitesAndSkipsUnknownCourses() {
        var preview = actions.previewDraft(studentId, List.of("eci101", "DCD301", "XYZ999"), List.of());
        assertEquals(List.of("ECI101", "DCD301"), preview.add());
        assertTrue(preview.warnings().stream().anyMatch(w -> w.contains("DCD301 needs ECI101")));
        assertTrue(preview.warnings().stream().anyMatch(w -> w.contains("XYZ999")));
        assertEquals(0, count(), "Previewing changes nothing");

        actions.applyDraft(studentId, preview.add(), preview.remove());
        assertEquals("DRAFT", jdbc.queryForObject(
                "SELECT plan_mode FROM student_block_placements WHERE course_code = 'ECI101'", String.class));
        assertEquals("BLOCK_10W", jdbc.queryForObject(
                "SELECT block_code FROM student_block_placements WHERE course_code = 'ECI101'", String.class));

        // Removing an added course deletes it; removing a default Draft course keeps it out of the Draft.
        actions.applyDraft(studentId, List.of(), List.of("ECI101", "PRF192"));
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM student_block_placements WHERE course_code = 'ECI101'", Integer.class));
        assertEquals("EXCLUDED", jdbc.queryForObject(
                "SELECT plan_mode FROM student_block_placements WHERE course_code = 'PRF192'", String.class));
    }

    @Test
    void draftSkipsPassedCourses() {
        jdbc.update("INSERT INTO student_course_records VALUES ('r', ?, ?, 'fa26', 8, 'PASSED', 1, 3, NULL, CURRENT_TIMESTAMP)",
                studentId.toString(), ECI);
        var preview = actions.previewDraft(studentId, List.of("ECI101"), List.of());
        assertTrue(preview.add().isEmpty());
        assertTrue(preview.warnings().get(0).contains("already passed"));
    }

    @Test
    void gradeUpdateMatchesColumnsByNameAndSavesOnApply() {
        Map<String, BigDecimal> named = new LinkedHashMap<>();
        named.put("Practical Exam (60%)", new BigDecimal("7.5"));
        named.put("Quiz", new BigDecimal("9"));
        var preview = actions.previewGrades(studentId, "prf192", named, null, null);
        assertNotNull(preview);
        assertEquals(Map.of("c2-1", new BigDecimal("7.50")), preview.scores());
        assertTrue(preview.changes().get(0).contains("Practical Exam: — -> 7.5"));
        assertTrue(preview.warnings().stream().anyMatch(w -> w.contains("\"Quiz\"")));
        assertTrue(preview.warnings().stream().anyMatch(w -> w.contains("still have no mark")));

        actions.applyGrades(studentId, preview.courseId(), preview.scores(), null, null);
        var second = actions.previewGrades(studentId, "PRF192", Map.of("Assignment", new BigDecimal("6")), null, null);
        var sheet = actions.applyGrades(studentId, second.courseId(), second.scores(), null, null);
        assertEquals("PASSED", sheet.status(), "Earlier marks are kept when new ones are added");
        assertEquals("PASSED", sheet.transcriptStatus());
    }

    @Test
    void anOverallMarkGoesStraightToTheTranscript() {
        var preview = actions.previewGrades(studentId, "ECI101", Map.of(), new BigDecimal("7.5"), null);
        assertTrue(preview.changes().get(0).endsWith("7.5 (PASSED)"));
        var sheet = actions.applyGrades(studentId, preview.courseId(), preview.scores(), preview.finalScore(),
                preview.passed());
        assertEquals("PASSED", sheet.transcriptStatus());
        assertEquals(0, new BigDecimal("7.5").compareTo(sheet.transcriptScore()));
    }

    @Test
    void anOverallMarkOverEnteredColumnsSaysWhichMarksItClears() {
        actions.applyGrades(studentId, PRF, Map.of("c1-1", new BigDecimal("10")), null, null);
        var preview = actions.previewGrades(studentId, "PRF192", Map.of(), new BigDecimal("8"), true);
        assertTrue(preview.warnings().get(0).contains("clears your current column marks: Assignment 10"),
                preview.warnings().toString());
        assertTrue(actions.gradeSheet(studentId, "PRF192").containsKey("note"));
    }

    @Test
    void coursesNamedInTheMessageComeWithTheirCurrentGradeSheet() {
        var tools = new AiAdvisorTools(jdbc, null, null, new StudentCourseGradeService(jdbc));
        String context = tools.gradeSheetContext(studentId, "Hình như tôi pass ECI có 8đ, còn PRF192 thì sao?");
        assertTrue(context.startsWith("CURRENT GRADE SHEETS"), context);
        assertTrue(context.contains("ECI101") && context.contains("PRF192"), context);
        assertTrue(context.contains("Practical Exam"), "PRF192 lists its columns");
        assertEquals("", tools.gradeSheetContext(studentId, "how do I study for the final?"));
        assertEquals("", tools.gradeSheetContext(studentId, "the eci course"), "lower-case words are not codes");
    }

    @Test
    void aClaimThatBreaksThePrerequisiteRuleIsRefusedWithoutACard() {
        jdbc.update("INSERT INTO student_course_records VALUES ('r', ?, ?, 'fa26', NULL, 'IN_PROGRESS', 1, 0, NULL, CURRENT_TIMESTAMP)",
                studentId.toString(), ECI);
        var preview = actions.previewGrades(studentId, "DCD301", Map.of(), new BigDecimal("8"), true, null, null);
        assertTrue(preview.refused());
        assertTrue(preview.changes().isEmpty());
        assertTrue(preview.warnings().get(0).contains("DCD301 needs ECI101"), preview.warnings().toString());
    }

    private int count() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM student_block_placements", Integer.class);
    }
}
