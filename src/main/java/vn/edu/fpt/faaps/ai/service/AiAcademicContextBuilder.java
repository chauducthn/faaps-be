package vn.edu.fpt.faaps.ai.service;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

/** Builds grounded live FPTU curriculum, transcript, strength/weakness, and data-gap context for AI chat. */
final class AiAcademicContextBuilder {

    /** Messages of the current chat replayed to the model, and the longest one, so long chats stay affordable. */
    private static final int MEMORY_MESSAGES = 24;
    private static final int MEMORY_MESSAGE_CHARS = 2500;

    private final JdbcTemplate jdbc;
    private final AiContextSupplementHelper supplements;
    private final AiStudentJourneyContext journey;
    private final AiKnowledgeStore knowledge;

    AiAcademicContextBuilder(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        this.supplements = new AiContextSupplementHelper(jdbc);
        this.journey = new AiStudentJourneyContext(jdbc);
        this.knowledge = new AiKnowledgeStore(jdbc);
    }

    /** The latest messages of this chat, oldest first, so the model follows the whole thread. */
    List<GeminiGateway.Turn> loadConversationMemory(UUID conversationId) {
        int limit = MEMORY_MESSAGES;
        try {
            return jdbc.query("""
                    SELECT sender, content FROM (
                        SELECT sender, content, created_at, id FROM ai_messages
                        WHERE conversation_id = ? AND is_fallback = FALSE
                        ORDER BY created_at DESC, id DESC LIMIT ?
                    ) t ORDER BY created_at ASC, id ASC
                    """, (rs, rowNum) -> new GeminiGateway.Turn(
                    "ASSISTANT".equalsIgnoreCase(rs.getString("sender")) ? "assistant" : "user",
                    clipMemory(rs.getString("content"))), conversationId.toString(), limit);
        } catch (Exception ex) {
            return List.of();
        }
    }

    String buildStudentContext(UUID studentId, UUID conversationId, String userQuestion) {
        StringBuilder sb = new StringBuilder("\n\n=== LIVE FAAPS ACADEMIC CONTEXT ===\n");
        sb.append(CONTEXT_RULES);
        appendCoreContext(sb, studentId);
        journey.appendEarlierChats(sb, studentId, conversationId);
        java.util.Set<String> mentionedCodes = mentionedCourseCodes(conversationId, userQuestion);
        supplements.appendMentionedCourses(sb, mentionedCodes);
        knowledge.appendContext(sb, studentId, relevantCourseCodes(studentId, mentionedCodes));
        sb.append("=== END OF CONTEXT ===\n");
        return sb.toString();
    }

    private static final String CONTEXT_RULES = """
            (Live data from FAAPS about the student you are advising, refreshed for every message. You already \
            know all of it: never ask the student for information listed here, refer to it directly, and keep \
            track of where they are now: current term, courses in progress, chosen roadmap and goals. \
            Course and combo names are given next to their codes: use them, and never guess what a code means; \
            if a name is not here, say you are not sure. Courses tagged [PE+FE] / ,PE+FE have both Practical and \
            Final exams; [PE only] / ,PE has PE only; [FE only] / ,FE has Final Exam only (no PE); [no PE/FE] / \
            ,noExam has neither PE nor FE (on-going assessment only) according to FLM — NEVER contradict these tags \
            or guess when untagged. Plan, Draft and mark changes go through the propose_ tools and are applied only \
            when the student confirms. Reply in concise Markdown.)
            """;

    private static final java.util.regex.Pattern COURSE_CODE =
            java.util.regex.Pattern.compile("\\b([A-Za-z]{2,4}\\d{2,3}[a-zA-Z]?)\\b");

    /** Course codes named in the current question or recent turns of the same conversation. */
    private java.util.Set<String> mentionedCourseCodes(UUID conversationId, String question) {
        java.util.Set<String> codes = new java.util.LinkedHashSet<>();
        extractCourseCodes(question, codes);
        if (conversationId != null && codes.size() < 4) {
            try {
                List<String> recent = jdbc.query("""
                        SELECT content FROM ai_messages
                        WHERE conversation_id = ? ORDER BY created_at DESC LIMIT 4
                        """, (rs, rowNum) -> rs.getString(1), conversationId.toString());
                for (String msg : recent) {
                    extractCourseCodes(msg, codes);
                    if (codes.size() >= 6) break;
                }
            } catch (Exception ignored) {
                // Optional.
            }
        }
        return codes;
    }

    private static void extractCourseCodes(String text, java.util.Set<String> out) {
        if (text == null || text.isBlank()) return;
        java.util.regex.Matcher m = COURSE_CODE.matcher(text);
        while (m.find() && out.size() < 6) {
            out.add(m.group(1).toUpperCase(java.util.Locale.ROOT));
        }
    }

    /** Course codes mentioned in the conversation plus courses in progress, for course-specific official facts. */
    private java.util.Set<String> relevantCourseCodes(UUID studentId, java.util.Set<String> mentionedCodes) {
        java.util.Set<String> codes = new java.util.HashSet<>(mentionedCodes);
        try {
            codes.addAll(jdbc.query("""
                    SELECT c.code FROM student_course_records r JOIN courses c ON c.id = r.course_id
                    WHERE r.student_id = ? AND r.status = 'IN_PROGRESS'
                    """, (rs, rowNum) -> rs.getString(1).toUpperCase(java.util.Locale.ROOT), studentId.toString()));
        } catch (Exception ignored) {
            // Optional.
        }
        return codes;
    }

    private static String clipMemory(String content) {
        if (content == null || content.length() <= MEMORY_MESSAGE_CHARS) {
            return content == null ? "" : content;
        }
        return content.substring(0, MEMORY_MESSAGE_CHARS) + " [...]";
    }

    String buildAdvisorStudentContext(UUID studentId) {
        StringBuilder sb = new StringBuilder();
        appendCoreContext(sb, studentId);
        return sb.toString();
    }

    private void appendCoreContext(StringBuilder sb, UUID studentId) {
        journey.appendCurrentPosition(sb);
        String cvId = appendStudentProfile(sb, studentId);
        journey.appendGoalsAndPreferences(sb, studentId);
        journey.appendInProgressCourses(sb, studentId);
        int transcriptCount = appendTranscriptAnalysis(sb, studentId);
        if (cvId != null) {
            journey.appendCurriculumProgress(sb, studentId, cvId);
            appendCurriculumOutline(sb, cvId);
        }
        journey.appendActiveRoadmap(sb, studentId);
        journey.appendCurrentStudyPlan(sb, studentId);
        journey.appendAdvising(sb, studentId);
        supplements.appendOpenWarnings(sb, studentId);
        appendDataCompleteness(sb, cvId, transcriptCount);
        supplements.appendActivePolicies(sb);
    }

    private String appendStudentProfile(StringBuilder sb, UUID studentId) {
        try {
            List<String[]> rows = jdbc.query("""
                    SELECT u.full_name, s.student_code, s.current_semester, s.current_gpa,
                           s.total_credits_earned, s.academic_status, s.curriculum_version_id,
                           m.code AS major_code, m.name AS major_name, cv.version AS cohort_version
                    FROM students s JOIN users u ON u.id = s.user_id
                    LEFT JOIN majors m ON m.id = s.major_id
                    LEFT JOIN curriculum_versions cv ON cv.id = s.curriculum_version_id
                    WHERE s.user_id = ?
                    """, (rs, rowNum) -> new String[] {
                    rs.getString("full_name"), rs.getString("student_code"),
                    String.valueOf(rs.getObject("current_semester")), String.valueOf(rs.getObject("current_gpa")),
                    String.valueOf(rs.getObject("total_credits_earned")), rs.getString("academic_status"),
                    rs.getString("curriculum_version_id"), rs.getString("major_code"),
                    rs.getString("major_name"), rs.getString("cohort_version")
            }, studentId.toString());
            if (rows.isEmpty()) {
                return null;
            }
            String[] r = rows.get(0);
            sb.append(String.format("Student: %s (%s) | Major: %s (%s) | Cohort: %s%n",
                    r[0], r[1], r[7] != null ? r[7] : "N/A",
                    r[8] != null ? r[8] : "Unassigned", r[9] != null ? r[9] : "N/A"));
            sb.append(String.format("Current Semester: %s | GPA: %s | Credits Earned: %s | Standing: %s%n",
                    r[2], r[3], r[4], r[5]));
            return r[6];
        } catch (Exception ex) {
            return null;
        }
    }

    private static final java.util.regex.Pattern PE_MARKER =
            java.util.regex.Pattern.compile("(?i)(practical\\s+exam|\\bpe\\b)");
    private static final java.util.regex.Pattern FE_MARKER =
            java.util.regex.Pattern.compile("(?i)(final\\s+exam|\\bfe\\b|\\bte\\b|theory\\s+exam)");

    static String examTag(String gradingStructure, boolean compact) {
        if (gradingStructure == null || gradingStructure.isBlank()) {
            return "";
        }
        boolean hasPe = PE_MARKER.matcher(gradingStructure).find();
        boolean hasFe = FE_MARKER.matcher(gradingStructure).find();
        if (compact) {
            if (hasPe && hasFe) return ",PE+FE";
            if (hasPe) return ",PE";
            if (hasFe) return ",FE";
            return ",noExam";
        }
        if (hasPe && hasFe) return " [PE+FE]";
        if (hasPe) return " [PE only]";
        if (hasFe) return " [FE only]";
        return " [no PE/FE]";
    }

    private void appendCurriculumOutline(StringBuilder sb, String curriculumVersionId) {
        try {
            List<String> lines;
            try {
                lines = jdbc.query("""
                        SELECT cc.semester_number, c.code, c.name, c.credits, cc.is_mandatory, c.grading_structure
                        FROM curriculum_courses cc JOIN courses c ON c.id = cc.course_id
                        WHERE cc.curriculum_version_id = ? ORDER BY cc.semester_number ASC, c.code ASC LIMIT 80
                        """, (rs, rowNum) -> String.format("T%d:%s(%s,%dcr%s%s)",
                        rs.getInt("semester_number"), rs.getString("code"), rs.getString("name"),
                        rs.getInt("credits"), rs.getBoolean("is_mandatory") ? "" : ",elec",
                        examTag(rs.getString("grading_structure"), true)), curriculumVersionId);
            } catch (Exception fullEx) {
                lines = jdbc.query("""
                        SELECT cc.semester_number, c.code, c.name, c.credits, cc.is_mandatory
                        FROM curriculum_courses cc JOIN courses c ON c.id = cc.course_id
                        WHERE cc.curriculum_version_id = ? ORDER BY cc.semester_number ASC, c.code ASC LIMIT 80
                        """, (rs, rowNum) -> String.format("T%d:%s(%s,%dcr%s)",
                        rs.getInt("semester_number"), rs.getString("code"), rs.getString("name"),
                        rs.getInt("credits"), rs.getBoolean("is_mandatory") ? "" : ",elec"), curriculumVersionId);
            }
            if (!lines.isEmpty()) {
                sb.append("Student Curriculum: ").append(String.join("; ", lines)).append("\n");
            }
        } catch (Exception ignored) {
            // Optional context.
        }
    }

    /** Every graded course grouped by term, then strong and weak subjects. Scores are on FPTU's 10-point scale. */
    private int appendTranscriptAnalysis(StringBuilder sb, UUID studentId) {
        try {
            java.util.Map<String, List<String>> byTerm = new java.util.LinkedHashMap<>();
            List<String> strong = new ArrayList<>();
            List<String> weak = new ArrayList<>();
            int[] count = new int[1];
            org.springframework.jdbc.core.RowCallbackHandler handler = rs -> {
                String code = rs.getString("code");
                String status = rs.getString("status");
                Object scoreObj = rs.getObject("final_score");
                Double score = scoreObj instanceof Number n ? n.doubleValue() : null;
                int attempt = rs.getInt("attempt_number");
                String grading = null;
                try {
                    grading = rs.getString("grading_structure");
                } catch (Exception ignored) {
                    // Minimal test schemas may omit grading_structure.
                }
                String tag = examTag(grading, false);
                String entry = code + " " + rs.getString("name") + " " + status + (score != null ? " " + score : "")
                        + (attempt > 1 ? " (attempt " + attempt + ")" : "") + tag;
                String term = rs.getString("term") != null ? rs.getString("term") : "Unknown term";
                byTerm.computeIfAbsent(term, k -> new ArrayList<>()).add(entry);
                count[0]++;
                if ("FAILED".equalsIgnoreCase(status) || (score != null && score < 6.0)) {
                    weak.add(code + (score != null ? " " + score : "")
                            + ("FAILED".equalsIgnoreCase(status) ? " FAILED" : "") + tag);
                } else if (score != null && score >= 8.0) {
                    strong.add(code + " " + score);
                }
            };
            try {
                jdbc.query("""
                        SELECT c.code, c.name, c.credits, c.grading_structure, r.status, r.final_score,
                               r.attempt_number, sem.code AS term
                        FROM student_course_records r JOIN courses c ON c.id = r.course_id
                        LEFT JOIN semesters sem ON sem.id = r.semester_id
                        WHERE r.student_id = ? AND r.status <> 'IN_PROGRESS'
                        ORDER BY sem.start_date ASC, c.code ASC LIMIT 150
                        """, handler, studentId.toString());
            } catch (Exception fullEx) {
                jdbc.query("""
                        SELECT c.code, c.name, c.credits, r.status, r.final_score, r.attempt_number, sem.code AS term
                        FROM student_course_records r JOIN courses c ON c.id = r.course_id
                        LEFT JOIN semesters sem ON sem.id = r.semester_id
                        WHERE r.student_id = ? AND r.status <> 'IN_PROGRESS'
                        ORDER BY sem.start_date ASC, c.code ASC LIMIT 150
                        """, handler, studentId.toString());
            }
            if (count[0] > 0) {
                sb.append("Transcript (").append(count[0]).append(" graded records, by term):\n");
                byTerm.forEach((term, entries) -> sb.append("  ").append(term).append(": ")
                        .append(String.join(", ", entries)).append('\n'));
            }
            if (!strong.isEmpty()) {
                sb.append("Strong subjects (>=8.0): ").append(String.join(", ", strong)).append('\n');
            }
            if (!weak.isEmpty()) {
                sb.append("Weak or failed subjects (<6.0 or FAILED): ").append(String.join(", ", weak)).append('\n');
            }
            return count[0] + countInProgress(studentId);
        } catch (Exception ignored) {
            return countInProgress(studentId);
        }
    }

    private int countInProgress(UUID studentId) {
        try {
            Integer n = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM student_course_records WHERE student_id = ? AND status = 'IN_PROGRESS'",
                    Integer.class, studentId.toString());
            return n == null ? 0 : n;
        } catch (Exception ignored) {
            return 0;
        }
    }

    private void appendDataCompleteness(StringBuilder sb, String curriculumVersionId, int transcriptCount) {
        List<String> missing = new ArrayList<>();
        if (curriculumVersionId == null || curriculumVersionId.isBlank()) {
            missing.add("Major & Curriculum not configured (direct student to /student/study-journey)");
        }
        if (transcriptCount == 0) {
            missing.add("No transcript/grades uploaded yet (suggest uploading at /student/transcript or sharing courses/scores in chat)");
        }
        if (!missing.isEmpty()) {
            sb.append("MISSING STUDENT DATA: ").append(String.join("; ", missing)).append("\n");
        }
    }
}
