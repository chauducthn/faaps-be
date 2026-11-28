package vn.edu.fpt.faaps.ai.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Tells the AI advisor where the student is right now and what they are working on: the current term, the courses
 * in progress, their Study Journey goals, the roadmap they chose, this term's study plan, their advisor and
 * appointments, and what they asked in earlier chats. Every section is optional and skipped when its data is missing.
 */
final class AiStudentJourneyContext {

    static final ZoneId CAMPUS_ZONE = ZoneId.of("Asia/Ho_Chi_Minh");
    private static final DateTimeFormatter DATE_TIME = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm");
    private static final ObjectMapper JSON = new ObjectMapper();

    private final JdbcTemplate jdbc;

    AiStudentJourneyContext(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    void appendCurrentPosition(StringBuilder sb) {
        sb.append("Today: ").append(LocalDate.now(CAMPUS_ZONE)).append('\n');
        try {
            List<String> terms = jdbc.query("""
                    SELECT code, name, start_date, end_date FROM semesters
                    WHERE is_current = TRUE OR (start_date <= CURRENT_DATE AND end_date >= CURRENT_DATE)
                    ORDER BY is_current DESC, start_date DESC LIMIT 1
                    """, (rs, rowNum) -> rs.getString("code") + " (" + rs.getString("name") + ", "
                    + rs.getDate("start_date") + " to " + rs.getDate("end_date") + ")");
            if (!terms.isEmpty()) {
                sb.append("Current FPTU term: ").append(terms.get(0)).append('\n');
            }
        } catch (Exception ignored) {
            // Optional context.
        }
    }

    void appendCurriculumProgress(StringBuilder sb, UUID studentId, String curriculumVersionId) {
        if (curriculumVersionId == null || curriculumVersionId.isBlank()) {
            return;
        }
        try {
            List<String> remaining = new ArrayList<>();
            int[] credits = new int[2];
            jdbc.query("""
                    SELECT cc.semester_number, cc.is_mandatory, c.code, c.name, c.credits,
                           (SELECT MAX(CASE WHEN r.status IN ('PASSED', 'EXEMPTED') THEN 2
                                            WHEN r.status = 'IN_PROGRESS' THEN 1 ELSE 0 END)
                            FROM student_course_records r
                            WHERE r.student_id = ? AND (r.course_id = c.id OR r.satisfied_via_course_id = c.id)) AS done
                    FROM curriculum_courses cc JOIN courses c ON c.id = cc.course_id
                    WHERE cc.curriculum_version_id = ? ORDER BY cc.semester_number, c.code
                    """, rs -> {
                int done = rs.getInt("done");
                credits[0] += rs.getInt("credits");
                if (done == 2) {
                    credits[1] += rs.getInt("credits");
                } else if (done == 0 && rs.getBoolean("is_mandatory") && remaining.size() < 40) {
                    remaining.add("T" + rs.getInt("semester_number") + ":" + rs.getString("code") + " "
                            + rs.getString("name"));
                }
            }, studentId.toString(), curriculumVersionId);
            if (credits[0] > 0) {
                sb.append("Curriculum progress: ").append(credits[1]).append('/').append(credits[0])
                        .append(" curriculum credits completed (").append(Math.round(credits[1] * 100.0 / credits[0]))
                        .append("%)\n");
            }
            if (!remaining.isEmpty()) {
                sb.append("Mandatory courses not taken yet (curriculum term:code name): ")
                        .append(String.join(", ", remaining)).append('\n');
            }
        } catch (Exception ignored) {
            // Optional context.
        }
    }

    void appendInProgressCourses(StringBuilder sb, UUID studentId) {
        try {
            java.util.Map<String, Object> absentByCourse = new java.util.HashMap<>();
            try {
                jdbc.query("SELECT course_id, absent_rate FROM student_course_attendance WHERE student_id = ?",
                        rs -> {
                            absentByCourse.put(rs.getString("course_id"), rs.getObject("absent_rate"));
                        }, studentId.toString());
            } catch (Exception ignored) {
                // Attendance is optional.
            }
            List<String> rows = jdbc.query("""
                    SELECT c.id, c.code, c.name, c.credits, sem.code AS term
                    FROM student_course_records r JOIN courses c ON c.id = r.course_id
                    LEFT JOIN semesters sem ON sem.id = r.semester_id
                    WHERE r.student_id = ? AND r.status = 'IN_PROGRESS' ORDER BY c.code
                    """, (rs, rowNum) -> {
                Object absent = absentByCourse.get(rs.getString("id"));
                return rs.getString("code") + " " + rs.getString("name") + " (" + rs.getInt("credits") + "cr"
                        + (rs.getString("term") != null ? ", " + rs.getString("term") : "")
                        + (absent != null ? ", absent " + absent + "%" : "") + ")";
            }, studentId.toString());
            if (!rows.isEmpty()) {
                sb.append("Studying now (IN_PROGRESS): ").append(String.join("; ", rows)).append('\n');
            }
        } catch (Exception ignored) {
            // Optional context.
        }
    }

    void appendGoalsAndPreferences(StringBuilder sb, UUID studentId) {
        try {
            jdbc.query("""
                    SELECT career_orientation, target_job_role, target_gpa, expected_graduation_term
                    FROM student_study_journey_goals WHERE student_id = ?
                    """, rs -> {
                sb.append("Study Journey goals: orientation=").append(orNone(rs.getString("career_orientation")))
                        .append(", target role=").append(orNone(rs.getString("target_job_role")))
                        .append(", target GPA=").append(rs.getObject("target_gpa") == null ? "none" : rs.getObject("target_gpa"))
                        .append(", target graduation=").append(orNone(rs.getString("expected_graduation_term")))
                        .append('\n');
            }, studentId.toString());
        } catch (Exception ignored) {
            // Optional context.
        }
        try {
            List<String[]> prefs = jdbc.query("""
                    SELECT combo_code, english_prep, musical_instrument, physical_education
                    FROM student_curriculum_preferences WHERE student_id = ?
                    """, (rs, rowNum) -> new String[] {rs.getString("combo_code"), rs.getString("english_prep"),
                    rs.getString("musical_instrument"), rs.getString("physical_education")}, studentId.toString());
            if (!prefs.isEmpty()) {
                String[] p = prefs.get(0);
                // Names, not just codes: a bare code like SE_COM11 made the model guess the specialization.
                sb.append("Specialization (narrow major, chosen combo): ").append(comboLabel(p[0])).append('\n');
                sb.append("Other curriculum choices: English prep=").append(courseLabel(p[1]))
                        .append(", instrument=").append(courseLabel(p[2]))
                        .append(", PE=").append(comboLabel(p[3])).append('\n');
            }
        } catch (Exception ignored) {
            // Optional context.
        }
    }

    /** "Topic on IC design (SE_COM11): ECI101 Introduction to ..., MIP201 ..." or the bare code when unknown. */
    private String comboLabel(String code) {
        if (code == null || code.isBlank()) {
            return "none";
        }
        try {
            List<String> names = jdbc.query("SELECT id, group_name FROM flm_subject_groups WHERE group_code = ? LIMIT 1",
                    (rs, rowNum) -> rs.getString("id") + "\u0000" + rs.getString("group_name"), code);
            if (names.isEmpty()) {
                return code;
            }
            String[] parts = names.get(0).split("\u0000", 2);
            List<String> courses = jdbc.query("""
                    SELECT course_code, course_name, term FROM flm_subject_group_courses
                    WHERE group_id = ? ORDER BY term, slot_order
                    """, (rs, rowNum) -> rs.getString("course_code") + " " + rs.getString("course_name")
                    + (rs.getObject("term") != null ? " (curriculum term " + rs.getObject("term") + ")" : ""), parts[0]);
            return parts[1] + " [" + code + "]" + (courses.isEmpty() ? "" : ": " + String.join("; ", courses));
        } catch (Exception ex) {
            return code;
        }
    }

    private String courseLabel(String code) {
        if (code == null || code.isBlank()) {
            return "none";
        }
        try {
            List<String> names = jdbc.query("SELECT name FROM courses WHERE code = ? LIMIT 1",
                    (rs, rowNum) -> rs.getString(1), code);
            return names.isEmpty() ? code : code + " " + names.get(0);
        } catch (Exception ex) {
            return code;
        }
    }

    void appendActiveRoadmap(StringBuilder sb, UUID studentId) {
        try {
            List<String[]> rows = jdbc.query("""
                    SELECT kind, payload FROM student_roadmap_versions
                    WHERE student_id = ? AND is_active = TRUE ORDER BY updated_at DESC LIMIT 1
                    """, (rs, rowNum) -> new String[] {rs.getString("kind"), rs.getString("payload")},
                    studentId.toString());
            if (rows.isEmpty() || rows.get(0)[1] == null) {
                return;
            }
            JsonNode roadmap = JSON.readTree(rows.get(0)[1]);
            sb.append("Chosen Study Journey roadmap (").append(rows.get(0)[0]).append(" version");
            if (roadmap.path("modelName").isTextual()) {
                sb.append(", by ").append(roadmap.path("modelName").asText());
            }
            sb.append("): ").append(clip(roadmap.path("summary").asText(""), 280)).append('\n');
            int shown = 0;
            for (JsonNode term : roadmap.path("semesters")) {
                if ("COMPLETED".equalsIgnoreCase(term.path("status").asText()) || shown >= 8) {
                    continue;
                }
                List<String> courses = new ArrayList<>();
                for (JsonNode course : term.path("courses")) {
                    courses.add(course.path("courseCode").asText() + " " + course.path("courseName").asText("")
                            + (course.path("retake").asBoolean() ? " (retake)" : ""));
                }
                sb.append("  Planned ").append(term.path("semesterCode").asText(term.path("title").asText()))
                        .append(" [").append(term.path("status").asText()).append("]: ")
                        .append(String.join(", ", courses)).append('\n');
                shown++;
            }
        } catch (Exception ignored) {
            // Optional context.
        }
    }

    void appendCurrentStudyPlan(StringBuilder sb, UUID studentId) {
        try {
            List<String[]> plans = jdbc.query("""
                    SELECT p.id, sem.code AS term, p.status, p.total_credits_planned, p.review_notes
                    FROM study_plans p LEFT JOIN semesters sem ON sem.id = p.semester_id
                    WHERE p.student_id = ? AND p.is_current = TRUE
                    ORDER BY sem.start_date DESC LIMIT 2
                    """, (rs, rowNum) -> new String[] {rs.getString("id"), rs.getString("term"), rs.getString("status"),
                    String.valueOf(rs.getObject("total_credits_planned")), rs.getString("review_notes")},
                    studentId.toString());
            for (String[] plan : plans) {
                List<String> codes = jdbc.query("""
                        SELECT c.code FROM study_plan_courses spc JOIN courses c ON c.id = spc.course_id
                        WHERE spc.study_plan_id = ? ORDER BY c.code
                        """, (rs, rowNum) -> rs.getString(1), plan[0]);
                sb.append("Term study plan ").append(orNone(plan[1])).append(" [").append(plan[2]).append(", ")
                        .append(plan[3]).append(" credits]: ").append(String.join(", ", codes));
                if (plan[4] != null && !plan[4].isBlank()) {
                    sb.append(" | advisor review: ").append(clip(plan[4], 200));
                }
                sb.append('\n');
            }
        } catch (Exception ignored) {
            // Optional context.
        }
    }

    void appendAdvising(StringBuilder sb, UUID studentId) {
        try {
            List<String> advisors = jdbc.query("""
                    SELECT u.full_name FROM student_advisor_assignments a JOIN users u ON u.id = a.advisor_id
                    WHERE a.student_id = ? AND (a.end_date IS NULL OR a.end_date >= CURRENT_DATE)
                    ORDER BY a.is_primary DESC, a.assigned_at DESC LIMIT 1
                    """, (rs, rowNum) -> rs.getString(1), studentId.toString());
            if (!advisors.isEmpty()) {
                sb.append("Human academic advisor: ").append(advisors.get(0))
                        .append(" (book at /student/appointments)\n");
            }
            jdbc.query("""
                    SELECT status, scheduled_at, session_type, agenda, summary, consultation_summary
                    FROM advising_sessions WHERE student_id = ?
                    ORDER BY scheduled_at DESC LIMIT 3
                    """, rs -> {
                String notes = firstNonBlank(rs.getString("consultation_summary"), rs.getString("summary"),
                        rs.getString("agenda"));
                sb.append("Advising session ").append(rs.getString("status")).append(' ')
                        .append(formatTime(rs.getTimestamp("scheduled_at")))
                        .append(rs.getString("session_type") != null ? " (" + rs.getString("session_type") + ")" : "")
                        .append(notes != null ? ": " + clip(notes, 220) : "").append('\n');
            }, studentId.toString());
        } catch (Exception ignored) {
            // Optional context.
        }
    }

    /** What the student asked in their other recent chats, so the advisor remembers them across conversations. */
    void appendEarlierChats(StringBuilder sb, UUID studentId, UUID currentConversationId) {
        try {
            List<String[]> chats = jdbc.query("""
                    SELECT id, title FROM ai_conversations WHERE user_id = ? AND id <> ?
                      AND (status IS NULL OR status <> 'DELETED')
                    ORDER BY COALESCE(last_message_at, created_at) DESC LIMIT 3
                    """, (rs, rowNum) -> new String[] {rs.getString("id"), rs.getString("title")},
                    studentId.toString(), currentConversationId == null ? "" : currentConversationId.toString());
            List<String> lines = new ArrayList<>();
            for (String[] chat : chats) {
                List<String> asked = jdbc.query("""
                        SELECT content FROM ai_messages WHERE conversation_id = ? AND sender = 'USER'
                        ORDER BY created_at DESC LIMIT 2
                        """, (rs, rowNum) -> clip(rs.getString(1), 160), chat[0]);
                if (!asked.isEmpty()) {
                    lines.add("- \"" + orNone(chat[1]) + "\": " + String.join(" / ", asked));
                }
            }
            if (!lines.isEmpty()) {
                sb.append("Earlier chats with this student (most recent first):\n")
                        .append(String.join("\n", lines)).append('\n');
            }
        } catch (Exception ignored) {
            // Optional context.
        }
    }

    static String formatTime(Timestamp ts) {
        return ts == null ? "unscheduled" : DATE_TIME.format(ts.toInstant().atZone(CAMPUS_ZONE));
    }

    static String clip(String text, int max) {
        if (text == null) {
            return "";
        }
        String compact = text.replaceAll("\\s+", " ").strip();
        return compact.length() > max ? compact.substring(0, max).strip() + "..." : compact;
    }

    private static String orNone(String value) {
        return value == null || value.isBlank() ? "none" : value.strip();
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) {
                return v;
            }
        }
        return null;
    }
}
