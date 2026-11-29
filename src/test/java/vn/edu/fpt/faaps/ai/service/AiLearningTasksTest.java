package vn.edu.fpt.faaps.ai.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import vn.edu.fpt.faaps.academic.service.CourseLearningPlanService;
import vn.edu.fpt.faaps.academic.service.StudentCourseGradeService;

/** The advisor adds learning tasks to a course plan on confirm; saving keeps ticked tasks ticked. */
class AiLearningTasksTest {
    private static final String DCD = UUID.randomUUID().toString();
    private JdbcTemplate jdbc;
    private AiStudentActions actions;
    private UUID studentId;

    @BeforeEach
    void setUp() {
        jdbc = new JdbcTemplate(new DriverManagerDataSource(
                "jdbc:h2:mem:ai-tasks-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", ""));
        jdbc.execute("CREATE TABLE courses (id VARCHAR(36) PRIMARY KEY, code VARCHAR(20), name VARCHAR(100), credits INT, status VARCHAR(20), grading_structure CLOB)");
        jdbc.execute("CREATE TABLE students (user_id VARCHAR(36) PRIMARY KEY, curriculum_version_id VARCHAR(36))");
        jdbc.execute("CREATE TABLE curriculum_courses (curriculum_version_id VARCHAR(36), course_id VARCHAR(36))");
        jdbc.execute("CREATE TABLE course_learning_plans (id VARCHAR(36) PRIMARY KEY, student_id VARCHAR(36), course_id VARCHAR(36), learning_goal CLOB, version INT, previous_plan_id VARCHAR(36), created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP)");
        jdbc.execute("CREATE TABLE course_learning_tasks (id VARCHAR(36) PRIMARY KEY, plan_id VARCHAR(36), title VARCHAR(255), description CLOB, due_date DATE, resource_url VARCHAR(1000), sort_order INT, completed BOOLEAN DEFAULT FALSE, completed_at TIMESTAMP)");
        studentId = UUID.randomUUID();
        jdbc.update("INSERT INTO students VALUES (?, 'cv')", studentId.toString());
        jdbc.update("INSERT INTO courses VALUES (?, 'DCD301', 'Digital Circuit Design', 3, 'ACTIVE', NULL)", DCD);
        jdbc.update("INSERT INTO curriculum_courses VALUES ('cv', ?)", DCD);
        actions = new AiStudentActions(jdbc, new StudentCourseGradeService(jdbc));
    }

    @Test
    void tasksAreAddedOnApplyDuplicatesSkippedAndTicksKept() {
        var first = actions.previewTasks(studentId, "dcd301", List.of(
                new AiStudentActions.TaskDraft("Install ModelSim", "Run a first testbench", "2027-01-20", "https://flm.fpt.edu.vn/x"),
                new AiStudentActions.TaskDraft("Design a 4-bit counter", null, "next week", "not a link")),
                List.of("Score 8+ on the final"));
        assertEquals(2, first.tasks().size());
        assertTrue(first.warnings().stream().anyMatch(w -> w.contains("not a date")));
        assertEquals(null, first.tasks().get(1).resourceUrl());
        assertEquals(0, count("course_learning_tasks"), "Previewing changes nothing");

        actions.applyTasks(studentId, first.courseId(), first.tasks(), first.goals());
        assertEquals(2, count("course_learning_tasks"));
        jdbc.update("UPDATE course_learning_tasks SET completed = TRUE, completed_at = CURRENT_TIMESTAMP WHERE title = 'Install ModelSim'");

        var second = actions.previewTasks(studentId, "DCD301", List.of(
                new AiStudentActions.TaskDraft("install modelsim", null, null, null),
                new AiStudentActions.TaskDraft("Write an FSM sequence detector", null, null, null)), List.of());
        assertEquals(1, second.tasks().size());
        assertTrue(second.warnings().get(0).contains("already in the plan"));
        var plan = actions.applyTasks(studentId, second.courseId(), second.tasks(), second.goals());
        assertEquals(3, plan.tasks().size());
        assertEquals(2, plan.header().version());
        assertTrue(plan.tasks().get(0).completed(), "the ticked task stays ticked in the new version");
        assertEquals("Score 8+ on the final", plan.header().learningGoal());
    }

    @Test
    void savingAPlanKeepsTickedTasks() {
        var service = new CourseLearningPlanService(jdbc);
        var plan = service.save(studentId, UUID.fromString(DCD), "", List.of(
                new vn.edu.fpt.faaps.academic.dto.StudentPlanDtos.TaskInput("A", null, null, null)));
        jdbc.update("UPDATE course_learning_tasks SET completed = TRUE, completed_at = CURRENT_TIMESTAMP");
        var next = service.save(studentId, UUID.fromString(DCD), "Goal", List.of(
                new vn.edu.fpt.faaps.academic.dto.StudentPlanDtos.TaskInput("A", null, null, null),
                new vn.edu.fpt.faaps.academic.dto.StudentPlanDtos.TaskInput("B", null, null, null)));
        assertTrue(next.tasks().get(0).completed());
        assertTrue(!next.tasks().get(1).completed());
        assertEquals(plan.header().id(), next.header().previousPlanId());
    }

    private int count(String table) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
    }
}
