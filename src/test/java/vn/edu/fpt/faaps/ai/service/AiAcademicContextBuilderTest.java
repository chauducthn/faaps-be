package vn.edu.fpt.faaps.ai.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

class AiAcademicContextBuilderTest {

    private final JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(
            "jdbc:h2:mem:ai-context-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", ""));
    private final UUID studentId = UUID.randomUUID();

    private void seed() {
        jdbc.execute("CREATE TABLE users (id VARCHAR(36) PRIMARY KEY, full_name VARCHAR(255))");
        jdbc.execute("CREATE TABLE students (user_id VARCHAR(36) PRIMARY KEY, student_code VARCHAR(20), "
                + "current_semester INT, current_gpa DECIMAL(4,2), total_credits_earned INT, academic_status VARCHAR(20), "
                + "curriculum_version_id VARCHAR(36), major_id VARCHAR(36))");
        jdbc.execute("CREATE TABLE majors (id VARCHAR(36) PRIMARY KEY, code VARCHAR(20), name VARCHAR(100))");
        jdbc.execute("CREATE TABLE curriculum_versions (id VARCHAR(36) PRIMARY KEY, version VARCHAR(20))");
        jdbc.execute("CREATE TABLE semesters (id VARCHAR(36) PRIMARY KEY, code VARCHAR(20), name VARCHAR(50), "
                + "start_date DATE, end_date DATE, is_current BOOLEAN)");
        jdbc.execute("CREATE TABLE courses (id VARCHAR(36) PRIMARY KEY, code VARCHAR(20), name VARCHAR(100), credits INT)");
        jdbc.execute("CREATE TABLE student_course_records (id VARCHAR(36) PRIMARY KEY, student_id VARCHAR(36), "
                + "course_id VARCHAR(36), semester_id VARCHAR(36), final_score DECIMAL(4,2), status VARCHAR(20), "
                + "attempt_number INT, satisfied_via_course_id VARCHAR(36))");
        jdbc.execute("CREATE TABLE student_study_journey_goals (student_id VARCHAR(36) PRIMARY KEY, "
                + "career_orientation VARCHAR(50), target_job_role VARCHAR(100), target_gpa DECIMAL(4,2), "
                + "expected_graduation_term VARCHAR(20))");
        jdbc.execute("CREATE TABLE ai_conversations (id VARCHAR(36) PRIMARY KEY, user_id VARCHAR(36), title VARCHAR(255), "
                + "last_message_at TIMESTAMP, created_at TIMESTAMP, status VARCHAR(20))");
        jdbc.execute("CREATE TABLE ai_messages (id VARCHAR(36) PRIMARY KEY, conversation_id VARCHAR(36), "
                + "sender VARCHAR(20), content TEXT, is_fallback BOOLEAN, created_at TIMESTAMP)");

        jdbc.execute("CREATE TABLE student_curriculum_preferences (student_id VARCHAR(36), combo_code VARCHAR(30), "
                + "english_prep VARCHAR(30), musical_instrument VARCHAR(30), physical_education VARCHAR(30))");
        jdbc.execute("CREATE TABLE flm_subject_groups (id VARCHAR(36), group_code VARCHAR(30), group_name VARCHAR(200))");
        jdbc.execute("CREATE TABLE flm_subject_group_courses (id VARCHAR(36), group_id VARCHAR(36), "
                + "course_code VARCHAR(20), course_name VARCHAR(200), term INT, slot_order INT)");
        jdbc.update("INSERT INTO student_curriculum_preferences VALUES (?, 'SE_COM11', NULL, NULL, NULL)",
                studentId.toString());
        jdbc.update("INSERT INTO flm_subject_groups VALUES ('g1', 'SE_COM11', 'Topic on IC design')");
        jdbc.update("INSERT INTO flm_subject_group_courses VALUES ('x1', 'g1', 'DCD301', 'Digital Circuit Design', 7, 1)");
        jdbc.update("INSERT INTO users VALUES (?, 'Nguyen Van A')", studentId.toString());
        jdbc.update("INSERT INTO students VALUES (?, 'SE180001', 4, 7.10, 60, 'ACTIVE', NULL, NULL)", studentId.toString());
        jdbc.update("INSERT INTO semesters VALUES ('s1', 'FA2025', 'Fall 2025', DATE '2025-09-01', DATE '2025-12-31', FALSE)");
        jdbc.update("INSERT INTO semesters VALUES ('s2', 'SP2026', 'Spring 2026', DATE '2026-01-01', DATE '2026-04-30', FALSE)");
        jdbc.update("INSERT INTO courses VALUES ('c1', 'PRF192', 'Programming Fundamentals', 3)");
        jdbc.update("INSERT INTO courses VALUES ('c2', 'MAE101', 'Mathematics for Engineering', 3)");
        jdbc.update("INSERT INTO courses VALUES ('c3', 'PRO192', 'Object-Oriented Programming', 3)");
        jdbc.update("INSERT INTO student_course_records VALUES ('r1', ?, 'c1', 's1', 8.50, 'PASSED', 1, NULL)", studentId.toString());
        jdbc.update("INSERT INTO student_course_records VALUES ('r2', ?, 'c2', 's1', 4.00, 'FAILED', 1, NULL)", studentId.toString());
        jdbc.update("INSERT INTO student_course_records VALUES ('r3', ?, 'c3', 's2', NULL, 'IN_PROGRESS', 1, NULL)", studentId.toString());
        jdbc.update("INSERT INTO student_study_journey_goals VALUES (?, 'INDUSTRY', 'Backend Developer', 7.50, 'FA2027')",
                studentId.toString());
    }

    @Test
    void contextCarriesTranscriptCurrentCoursesAndGoals() {
        seed();
        String context = new AiAcademicContextBuilder(jdbc).buildStudentContext(studentId, UUID.randomUUID(), "help");

        assertTrue(context.contains(
                "FA2025: MAE101 Mathematics for Engineering FAILED 4.0, PRF192 Programming Fundamentals PASSED 8.5"),
                context);
        assertTrue(context.contains("Strong subjects (>=8.0): PRF192 8.5"), context);
        assertTrue(context.contains("Weak or failed subjects (<6.0 or FAILED): MAE101 4.0 FAILED"), context);
        assertTrue(context.contains("Studying now (IN_PROGRESS): PRO192 Object-Oriented Programming (3cr, SP2026)"), context);
        assertTrue(context.contains("target role=Backend Developer"), context);
        assertTrue(context.contains("Specialization (narrow major, chosen combo): Topic on IC design [SE_COM11]: "
                + "DCD301 Digital Circuit Design (curriculum term 7)"), context);
        assertFalse(context.contains("No transcript/grades uploaded yet"), context);
    }

    @Test
    void contextRemembersEarlierChatsAndMemoryKeepsTheThreadInOrder() {
        seed();
        UUID current = UUID.randomUUID();
        Timestamp t0 = Timestamp.valueOf(LocalDateTime.of(2026, 11, 1, 9, 0));
        jdbc.update("INSERT INTO ai_conversations VALUES ('old', ?, 'Retake MAE101', ?, ?, 'ACTIVE')", studentId.toString(), t0,
                t0);
        jdbc.update("INSERT INTO ai_messages VALUES ('m0', 'old', 'USER', 'How do I pass MAE101 next time?', FALSE, ?)", t0);
        jdbc.update("INSERT INTO ai_conversations VALUES (?, ?, 'Now', ?, ?, 'ACTIVE')", current.toString(), studentId.toString(),
                t0, t0);
        for (int i = 0; i < 4; i++) {
            jdbc.update("INSERT INTO ai_messages VALUES (?, ?, ?, ?, FALSE, ?)", "m" + (i + 1), current.toString(),
                    i % 2 == 0 ? "USER" : "ASSISTANT", "turn " + i, Timestamp.valueOf(LocalDateTime.of(2026, 11, 2, 9, i)));
        }

        var builder = new AiAcademicContextBuilder(jdbc);
        String context = builder.buildStudentContext(studentId, current, "and now?");
        var memory = builder.loadConversationMemory(current);

        assertTrue(context.contains("\"Retake MAE101\": How do I pass MAE101 next time?"), context);
        assertEquals(4, memory.size());
        assertEquals("user", memory.get(0).role());
        assertEquals("turn 0", memory.get(0).content());
        assertEquals("assistant", memory.get(3).role());
    }
}
