package vn.edu.fpt.faaps.academic.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import vn.edu.fpt.faaps.academic.service.GradingStructureParser.GradingScheme;
import vn.edu.fpt.faaps.academic.service.StudentCourseGradeService.GradeSheet;

class StudentCourseGradeServiceTest {

    private static final String ECI101 = "Pass criteria: Min Avg Mark >= 5 / 10\n"
            + "• Assignment / Lab (on-going, 3 parts): 30.0% | Criteria: >0 • Duration: 135'\n"
            + "• Exercises (on-going, 2 parts): 20.0% | Criteria: >0 • Duration: 40' - 60'\n"
            + "• Progress test (on-going, 2 parts): 20.0% | Criteria: >0 • Duration: 30' - 40'\n"
            + "• Final exam (Final exam, 1 part): 30.0% | Criteria: 4 • Duration: 60'";

    private JdbcTemplate jdbc;
    private StudentCourseGradeService service;
    private UUID studentId;
    private UUID courseId;
    private String oldTerm;
    private String currentTerm;

    @BeforeEach
    void setUp() {
        jdbc = new JdbcTemplate(new DriverManagerDataSource(
                "jdbc:h2:mem:grades-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", ""));
        jdbc.execute("CREATE TABLE courses (id VARCHAR(36) PRIMARY KEY, code VARCHAR(20), name VARCHAR(100), credits INT, grading_structure CLOB)");
        jdbc.execute("CREATE TABLE semesters (id VARCHAR(36) PRIMARY KEY, code VARCHAR(20), name VARCHAR(100), start_date DATE, end_date DATE, is_current BOOLEAN)");
        jdbc.execute("CREATE TABLE students (user_id VARCHAR(36) PRIMARY KEY, current_gpa DECIMAL(4,2), total_credits_earned INT, updated_at TIMESTAMP)");
        jdbc.execute("CREATE TABLE student_course_records (id VARCHAR(36) PRIMARY KEY, student_id VARCHAR(36), course_id VARCHAR(36), semester_id VARCHAR(36), final_score DECIMAL(4,2), status VARCHAR(20), attempt_number INT, credits_earned INT, satisfied_via_course_id VARCHAR(36), updated_at TIMESTAMP)");
        jdbc.execute("CREATE TABLE course_prerequisites (id VARCHAR(36) PRIMARY KEY, course_id VARCHAR(36), prerequisite_course_id VARCHAR(36), group_no INT, type VARCHAR(20), minimum_score DECIMAL(4,2))");
        jdbc.execute("CREATE TABLE semester_summaries (id VARCHAR(36) PRIMARY KEY, student_id VARCHAR(36), semester_id VARCHAR(36), total_credits_enrolled INT, total_credits_earned INT, semester_gpa DECIMAL(4,2), cumulative_gpa DECIMAL(4,2), updated_at TIMESTAMP)");
        studentId = UUID.randomUUID();
        courseId = UUID.randomUUID();
        oldTerm = UUID.randomUUID().toString();
        currentTerm = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO students VALUES (?, 0, 0, CURRENT_TIMESTAMP)", studentId.toString());
        jdbc.update("INSERT INTO courses VALUES (?, 'ECI101', 'Electronic Components', 3, ?)", courseId.toString(), ECI101);
        jdbc.update("INSERT INTO semesters VALUES (?, 'SU2025', 'Summer 2025', DATE '2025-05-01', DATE '2025-08-31', FALSE)", oldTerm);
        jdbc.update("INSERT INTO semesters VALUES (?, 'FA2026', 'Fall 2026', DATE '2026-09-01', DATE '2026-12-31', TRUE)", currentTerm);
        service = new StudentCourseGradeService(jdbc);
    }

    @Test
    void parsesEveryPartWithItsShareOfTheWeight() {
        GradingScheme scheme = GradingStructureParser.parse(ECI101);
        assertTrue(scheme.fromSyllabus());
        assertEquals(0, new BigDecimal("5").compareTo(scheme.passMark()));
        assertEquals(8, scheme.components().size());
        assertEquals("Assignment / Lab 1", scheme.components().get(0).name());
        assertEquals(0, new BigDecimal("10").compareTo(scheme.components().get(0).weight()));
        var fe = scheme.components().get(7);
        assertTrue(fe.finalExam());
        assertEquals(0, new BigDecimal("4").compareTo(fe.minScore()));
        assertTrue(scheme.components().get(0).mustBePositive());
    }

    @Test
    void namesWithBracketsAndMissingStructureFallBack() {
        var scheme = GradingStructureParser.parse("Pass criteria: Min Avg Mark >= 5 / 10\n• Kiểm tra nhỏ (small test) (on-going, 2 parts): 40.0% | Criteria: >0 • Duration: 35'\n• Thi cuối kỳ (Final exam, 1 part): 60.0% | Criteria: 4");
        assertEquals("Kiểm tra nhỏ (small test) 1", scheme.components().get(0).name());
        assertTrue(scheme.components().get(2).finalExam());
        var fallback = GradingStructureParser.parse(null);
        assertFalse(fallback.fromSyllabus());
        assertEquals("Final score", fallback.components().get(0).name());
    }

    @Test
    void tellsWhatTheFinalExamStillNeeds() {
        Map<String, BigDecimal> scores = allOnGoing("6");
        GradeSheet sheet = service.save(studentId, courseId, scores);
        assertEquals("IN_PROGRESS", sheet.status());
        assertFalse(sheet.complete());
        // 6 x 70 = 420 of 500 needed: 80 / 30 = 2.67, but the final exam itself needs 4.
        assertEquals(0, new BigDecimal("4").compareTo(sheet.neededOnFinal()));
        assertNull(sheet.transcriptStatus());
    }

    @Test
    void passesAndWritesANewAttemptToTheCurrentTerm() {
        Map<String, BigDecimal> scores = allOnGoing("7");
        scores.put("c4-1", new BigDecimal("6"));
        GradeSheet sheet = service.save(studentId, courseId, scores);
        assertEquals("PASSED", sheet.status());
        assertEquals(0, new BigDecimal("6.70").compareTo(sheet.average()));
        assertTrue(sheet.syncedToTranscript());
        assertEquals("PASSED", sheet.transcriptStatus());
        assertEquals(currentTerm, jdbc.queryForObject("SELECT semester_id FROM student_course_records WHERE student_id = ?", String.class, studentId.toString()));
        assertEquals(3, jdbc.queryForObject("SELECT credits_earned FROM student_course_records", Integer.class));
    }

    @Test
    void aFinalExamBelowItsMinimumFailsWhateverTheAverage() {
        Map<String, BigDecimal> scores = allOnGoing("10");
        scores.put("c4-1", new BigDecimal("3"));
        GradeSheet sheet = service.save(studentId, courseId, scores);
        assertEquals("FAILED", sheet.status());
        assertTrue(sheet.issues().get(0).contains("Final exam"));
    }

    @Test
    void retakeAfterAnOldFailAddsAnAttemptAndStudyingAttemptIsUpdated() {
        jdbc.update("INSERT INTO student_course_records VALUES ('r1', ?, ?, ?, 3.5, 'FAILED', 1, 0, NULL, CURRENT_TIMESTAMP)",
                studentId.toString(), courseId.toString(), oldTerm);
        Map<String, BigDecimal> scores = allOnGoing("8");
        scores.put("c4-1", new BigDecimal("8"));
        service.save(studentId, courseId, scores);
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM student_course_records", Integer.class));
        assertEquals(2, jdbc.queryForObject("SELECT attempt_number FROM student_course_records WHERE status = 'PASSED'", Integer.class));

        // Saving again updates the same attempt instead of adding another.
        scores.put("c4-1", new BigDecimal("9"));
        service.save(studentId, courseId, scores);
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM student_course_records", Integer.class));
    }

    @Test
    void anOverallMarkClearsColumnMarksThatNoLongerAddUp() {
        Map<String, BigDecimal> scores = allOnGoing("10");
        scores.put("c4-1", new BigDecimal("10"));
        service.save(studentId, courseId, scores);

        GradeSheet sheet = service.saveOverall(studentId, courseId, new BigDecimal("8"), true);
        assertTrue(sheet.columns().stream().allMatch(c -> c.score() == null));
        assertEquals("NOT_STARTED", sheet.status());
        assertEquals(0, new BigDecimal("8").compareTo(sheet.transcriptScore()));
        assertTrue(service.sheet(studentId, courseId).columns().stream().allMatch(c -> c.score() == null));
    }

    @Test
    void columnMarksSavedBeforeATranscriptChangeAreSuperseded() {
        Map<String, BigDecimal> scores = allOnGoing("10");
        scores.put("c4-1", new BigDecimal("10"));
        service.save(studentId, courseId, scores);
        // The transcript changes later (a new import, an overall mark recorded elsewhere).
        jdbc.update("UPDATE student_course_records SET final_score = 8, updated_at = DATEADD('MINUTE', 5, CURRENT_TIMESTAMP)");

        GradeSheet sheet = service.sheet(studentId, courseId);
        assertTrue(sheet.columns().stream().allMatch(c -> c.score() == null), "the stale 10s are not shown");
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM student_course_grade_sheets", Integer.class),
                "nothing is deleted");
    }

    @Test
    void rejectsMarksOutsideTheScale() {
        Map<String, BigDecimal> scores = new HashMap<>();
        scores.put("c1-1", new BigDecimal("11"));
        try {
            service.save(studentId, courseId, scores);
            throw new AssertionError("expected a rejection");
        } catch (org.springframework.web.server.ResponseStatusException expected) {
            assertEquals(400, expected.getStatusCode().value());
        }
    }

    private static Map<String, BigDecimal> allOnGoing(String mark) {
        Map<String, BigDecimal> scores = new HashMap<>();
        for (String key : new String[] {"c1-1", "c1-2", "c1-3", "c2-1", "c2-2", "c3-1", "c3-2"}) {
            scores.put(key, new BigDecimal(mark));
        }
        return scores;
    }
}
