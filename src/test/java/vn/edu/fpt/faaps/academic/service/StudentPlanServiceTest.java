package vn.edu.fpt.faaps.academic.service;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import vn.edu.fpt.faaps.academic.dto.StudentPlanDtos.PlanCourse;
import vn.edu.fpt.faaps.academic.dto.StudentPlanDtos.RoadmapTermCourses;

class StudentPlanServiceTest {
    private JdbcTemplate jdbc;
    private StudentPlanService service;
    private UUID studentId;
    private UUID advisorId;
    private UUID c1;
    private UUID c2;
    private UUID c3;

    @BeforeEach
    void setup() {
        jdbc = new JdbcTemplate(new DriverManagerDataSource(
                "jdbc:h2:mem:student-plan-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", ""));
        jdbc.execute("CREATE TABLE users(id VARCHAR(36), full_name VARCHAR(255))");
        jdbc.execute("CREATE TABLE students(user_id VARCHAR(36), student_code VARCHAR(30), curriculum_version_id VARCHAR(36))");
        jdbc.execute("CREATE TABLE semesters(id VARCHAR(36), code VARCHAR(30), name VARCHAR(100), start_date DATE, end_date DATE)");
        jdbc.execute("CREATE TABLE courses(id VARCHAR(36), code VARCHAR(30), name VARCHAR(255), credits INT)");
        jdbc.execute("CREATE TABLE curriculum_courses(curriculum_version_id VARCHAR(36), course_id VARCHAR(36))");
        jdbc.execute("CREATE TABLE course_prerequisites(course_id VARCHAR(36), prerequisite_course_id VARCHAR(36), group_no INT, type VARCHAR(20), minimum_score DECIMAL(4,2))");
        jdbc.execute("CREATE TABLE student_course_records(student_id VARCHAR(36), course_id VARCHAR(36), status VARCHAR(20), final_score DECIMAL(4,2))");
        jdbc.execute("CREATE TABLE student_advisor_assignments(student_id VARCHAR(36), advisor_id VARCHAR(36), status VARCHAR(20), is_primary BOOLEAN, end_date DATE)");
        jdbc.execute("""
                CREATE TABLE study_plans(
                    id VARCHAR(36), student_id VARCHAR(36), semester_id VARCHAR(36), version INT,
                    is_current BOOLEAN, previous_plan_id VARCHAR(36), plan_type VARCHAR(20),
                    total_credits_planned INT, status VARCHAR(20), submitted_at TIMESTAMP,
                    reviewed_by_user_id VARCHAR(36), reviewed_at TIMESTAMP, review_notes CLOB,
                    student_notes CLOB, created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
                )
                """);
        jdbc.execute("CREATE TABLE study_plan_courses(id VARCHAR(36), study_plan_id VARCHAR(36), course_id VARCHAR(36), planned_credits INT, priority VARCHAR(20), notes CLOB)");
        jdbc.execute("CREATE TABLE notifications(id VARCHAR(36), recipient_user_id VARCHAR(36), notification_type VARCHAR(30), title VARCHAR(255), message VARCHAR(1000), action_url VARCHAR(255), is_read BOOLEAN)");

        studentId = UUID.randomUUID();
        advisorId = UUID.randomUUID();
        String currId = UUID.randomUUID().toString();
        c1 = UUID.randomUUID();
        c2 = UUID.randomUUID();
        c3 = UUID.randomUUID();

        jdbc.update("INSERT INTO users VALUES (?, 'Pham Minh Nhat')", studentId.toString());
        jdbc.update("INSERT INTO students VALUES (?, 'SE182965', ?)", studentId.toString(), currId);
        jdbc.update("INSERT INTO student_advisor_assignments VALUES (?, ?, 'ACTIVE', TRUE, NULL)",
                studentId.toString(), advisorId.toString());
        jdbc.update("INSERT INTO courses VALUES (?, 'EXE101', 'Experiential Entrepreneurship', 3)", c1.toString());
        jdbc.update("INSERT INTO courses VALUES (?, 'MLN111', 'Philosophy', 3)", c2.toString());
        jdbc.update("INSERT INTO courses VALUES (?, 'SWP391', 'Application Development', 3)", c3.toString());
        for (UUID cid : List.of(c1, c2, c3)) {
            jdbc.update("INSERT INTO curriculum_courses VALUES (?, ?)", currId, cid.toString());
        }

        service = new StudentPlanService(jdbc, mock(CourseLearningPlanService.class), null);
    }

    @Test
    void submitRoadmapSavesAllSemestersWithTagsAndStudentComment() {
        var terms = List.of(
                new RoadmapTermCourses("SP2027", List.of(c1, c2)),
                new RoadmapTermCourses("SU2027", List.of(c3)));

        var plan = service.submitRoadmap(
                studentId, null, "REGULAR", null, terms, "  Please check if SWP391 fits summer.  ");

        assertEquals("SUBMITTED", plan.header().status());
        assertEquals("SP2027", plan.header().semesterCode());
        assertEquals(9, plan.header().totalCredits());
        assertEquals("Please check if SWP391 fits summer.", plan.header().studentNotes());
        assertEquals(3, plan.courses().size());

        Map<String, String> notesByCode = plan.courses().stream()
                .collect(Collectors.toMap(PlanCourse::code, PlanCourse::notes));
        assertEquals("SP2027", notesByCode.get("EXE101"));
        assertEquals("SP2027", notesByCode.get("MLN111"));
        assertEquals("SU2027", notesByCode.get("SWP391"));

        Integer notifCount = jdbc.queryForObject(
                "SELECT COUNT(*) FROM notifications WHERE recipient_user_id = ?", Integer.class, advisorId.toString());
        assertEquals(1, notifCount);
    }

    @Test
    void membershipAcceptsAChosenElectiveButNoOtherOutsideCourse() {
        UUID chosen = UUID.randomUUID();
        jdbc.update("INSERT INTO courses VALUES (?, 'DBS401', 'Database Security', 3)", chosen.toString());
        String curriculum = jdbc.queryForObject("SELECT curriculum_version_id FROM students", String.class);
        var validator = new StudentPlanPrerequisiteValidator(jdbc,
                (student, course) -> student.equals(studentId) && course.equals(chosen));

        assertDoesNotThrow(() -> validator.validateCurriculumMembership(studentId, curriculum, List.of(c1, chosen)));
        assertThrows(IllegalArgumentException.class, () ->
                validator.validateCurriculumMembership(UUID.randomUUID(), curriculum, List.of(chosen)));
    }

    @Test
    void submitRoadmapAllowsFlmComboAndElectiveCoursesOutsideDirectCurriculumTable() {
        UUID mip201 = UUID.randomUUID();
        jdbc.update("INSERT INTO courses VALUES (?, 'MIP201', 'Traditional Musical Instrument', 3)", mip201.toString());

        var terms = List.of(
                new RoadmapTermCourses("SP2027", List.of(c1, mip201)),
                new RoadmapTermCourses("SU2027", List.of(c3)));

        var plan = service.submitRoadmap(studentId, null, "REGULAR", null, terms, "Includes FLM elective MIP201");
        assertEquals("SUBMITTED", plan.header().status());
        assertEquals(3, plan.courses().size());
        assertEquals(9, plan.header().totalCredits());
    }

    @Test
    void submitRoadmapRejectsEmptyTermsAndOversizedComment() {
        assertThrows(IllegalArgumentException.class,
                () -> service.submitRoadmap(studentId, null, "REGULAR", null, List.of(), "hi"));

        String tooLong = "x".repeat(2001);
        var terms = List.of(new RoadmapTermCourses("SP2027", List.of(c1)));
        assertThrows(IllegalArgumentException.class,
                () -> service.submitRoadmap(studentId, null, "REGULAR", null, terms, tooLong));
    }
}
