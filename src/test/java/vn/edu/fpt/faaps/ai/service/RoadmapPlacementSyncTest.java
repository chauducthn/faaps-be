package vn.edu.fpt.faaps.ai.service;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import vn.edu.fpt.faaps.ai.dto.StudentAiDtos.RoadmapCourseDto;
import vn.edu.fpt.faaps.ai.dto.StudentAiDtos.RoadmapSemesterDto;
import vn.edu.fpt.faaps.ai.dto.StudentAiDtos.StudyRoadmapDto;

/** The roadmap the student follows becomes their Draft and plan terms. */
class RoadmapPlacementSyncTest {
    private JdbcTemplate jdbc;
    private UUID studentId;
    private RoadmapPlacementSync sync;

    @BeforeEach
    void setUp() {
        jdbc = new JdbcTemplate(new DriverManagerDataSource(
                "jdbc:h2:mem:sync-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", ""));
        jdbc.execute("CREATE TABLE courses (id VARCHAR(36) PRIMARY KEY, code VARCHAR(20))");
        jdbc.execute("CREATE TABLE semesters (id VARCHAR(36) PRIMARY KEY, code VARCHAR(20), start_date DATE)");
        jdbc.execute("CREATE TABLE students (user_id VARCHAR(36) PRIMARY KEY, curriculum_version_id VARCHAR(36), current_semester INT)");
        jdbc.execute("CREATE TABLE curriculum_courses (curriculum_version_id VARCHAR(36), course_id VARCHAR(36), semester_number INT)");
        jdbc.execute("CREATE TABLE student_course_records (id VARCHAR(36) PRIMARY KEY, student_id VARCHAR(36), course_id VARCHAR(36), semester_id VARCHAR(36), status VARCHAR(20), attempt_number INT, satisfied_via_course_id VARCHAR(36))");
        jdbc.execute("CREATE TABLE student_block_placements (student_id VARCHAR(36), course_code VARCHAR(64), semester_number INT, block_code VARCHAR(32), plan_mode VARCHAR(16), note VARCHAR(255), updated_at TIMESTAMP, PRIMARY KEY (student_id, course_code))");
        jdbc.execute("CREATE TABLE academic_blocks (code VARCHAR(32), block_type VARCHAR(24), is_active BOOLEAN, sort_order INT)");
        jdbc.update("INSERT INTO academic_blocks VALUES ('BLOCK_10W', 'MAIN', TRUE, 1)");
        studentId = UUID.randomUUID();
        jdbc.update("INSERT INTO students VALUES (?, 'cv', 6)", studentId.toString());
        jdbc.update("INSERT INTO semesters VALUES ('fa26', 'FA2026', DATE '2026-09-01')");
        // Sem 6 done; sem 7: PMG201c, SWD392; sem 8: MLN111; sem 9: SEP490. ECI101 is being studied now.
        for (Object[] c : new Object[][] {{"OJT202", 6}, {"PMG201c", 7}, {"SWD392", 7}, {"MLN111", 8}, {"SEP490", 9},
                {"ECI101", 5}}) {
            String id = UUID.randomUUID().toString();
            jdbc.update("INSERT INTO courses VALUES (?, ?)", id, c[0]);
            jdbc.update("INSERT INTO curriculum_courses VALUES ('cv', ?, ?)", id, c[1]);
            if ("OJT202".equals(c[0])) {
                jdbc.update("INSERT INTO student_course_records VALUES (?, ?, ?, 'fa26', 'PASSED', 1, NULL)",
                        UUID.randomUUID().toString(), studentId.toString(), id);
            }
            if ("ECI101".equals(c[0])) {
                jdbc.update("INSERT INTO student_course_records VALUES (?, ?, ?, 'fa26', 'IN_PROGRESS', 1, NULL)",
                        UUID.randomUUID().toString(), studentId.toString(), id);
            }
        }
        // An old "removed from the Draft" marker that kept PMG201c in the Course Pool.
        jdbc.update("INSERT INTO student_block_placements VALUES (?, 'PMG201C', 99, 'NONE', 'EXCLUDED', NULL, CURRENT_TIMESTAMP)",
                studentId.toString());
        sync = new RoadmapPlacementSync(jdbc, null, () -> java.time.LocalDate.of(2026, 12, 29));
    }

    private static RoadmapCourseDto course(String code) {
        return new RoadmapCourseDto(code, code, code, 3, null, true, "HIGH", "PLANNED", null, List.of());
    }

    /** The transcript stops at FA2026 but it is already October 2027: the Draft is SP2028, not the past SP2027. */
    @Test
    void aTranscriptThatIsBehindStillFillsTheDraft() {
        sync = new RoadmapPlacementSync(jdbc, null, () -> java.time.LocalDate.of(2027, 10, 10));
        var roadmap = new StudyRoadmapDto("r", studentId.toString(), "t", "s", "now", "m", null, 2, 6, List.of(
                new RoadmapSemesterDto(1, "SP2028", "SP2028", 3, "PLANNED", List.of(course("PMG201c")), null),
                new RoadmapSemesterDto(2, "SU2028", "SU2028", 3, "PLANNED", List.of(course("SWD392")), null)));
        assertEquals(List.of(new RoadmapPlacementSync.Placement("PMG201C", 99, "SP2028"),
                new RoadmapPlacementSync.Placement("SWD392", 8, "SU2028")), sync.plan(studentId, roadmap));
    }

    @Test
    void theFollowedRoadmapBecomesTheDraftAndThePlanTerms() {
        var roadmap = new StudyRoadmapDto("r", studentId.toString(), "t", "s", "now", "m", null, 3, 12, List.of(
                new RoadmapSemesterDto(1, "SP2027", "SP2027", 6, "PLANNED", List.of(course("PMG201c"), course("ECI101")), null),
                new RoadmapSemesterDto(2, "SU2027", "SU2027", 6, "PLANNED", List.of(course("SWD392"), course("MLN111")), null),
                new RoadmapSemesterDto(3, "SU2028", "SU2028", 10, "PLANNED", List.of(course("SEP490")), null)));
        var written = sync.apply(studentId, roadmap);
        Map<String, Integer> sem = new java.util.HashMap<>();
        Map<String, String> mode = new java.util.HashMap<>();
        jdbc.query("SELECT course_code, semester_number, plan_mode FROM student_block_placements", rs -> {
            sem.put(rs.getString(1), rs.getInt(2));
            mode.put(rs.getString(1), rs.getString(3));
        });
        assertEquals(4, written.size(), "ECI101 is being studied, so it is not placed");
        assertEquals(99, sem.get("PMG201C"));
        assertEquals("DRAFT", mode.get("PMG201C"), "the old exclusion is replaced");
        // Current semester is 7 (sem 6 is complete): SU2027 is Plan Sem 8, SU2028 (four terms after the Draft) Plan Sem 11.
        assertEquals(8, sem.get("SWD392"));
        assertEquals(8, sem.get("MLN111"));
        assertEquals(11, sem.get("SEP490"));
        assertEquals(7, sync.effectiveCurrentSemester(studentId));
    }
}
