package vn.edu.fpt.faaps.ai.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.server.ResponseStatusException;
import vn.edu.fpt.faaps.academic.service.StudentCourseGradeService;
import vn.edu.fpt.faaps.ai.dto.StudentAiDtos.AiPlanProposalDto;
import vn.edu.fpt.faaps.ai.dto.StudentAiDtos.AiProposalTermDto;
import vn.edu.fpt.faaps.ai.dto.StudentAiDtos.RoadmapCourseDto;
import vn.edu.fpt.faaps.ai.dto.StudentAiDtos.RoadmapSemesterDto;
import vn.edu.fpt.faaps.ai.dto.StudentAiDtos.SaveCustomRoadmapDto;

/**
 * The actions the AI advisor can take in a chat. None of them changes the student's data directly:
 * <ul>
 *   <li>{@code propose_roadmap_change} prepares a change of the roadmap the student follows; it is shown as a card
 *       and applied only when the student presses Apply (then saved as their custom version, which they can undo
 *       by switching versions).</li>
 *   <li>{@code propose_draft_change} prepares adding courses to (or removing them from) the Draft term of
 *       Curriculum Courses; {@code propose_grade_update} prepares recording marks for a course (column marks, or
 *       only the final mark). Both are cards too, applied only on Apply.</li>
 *   <li>{@code get_grade_sheet} reads a course's grade columns and the marks entered so far.</li>
 *   <li>{@code remember_about_student} keeps something the student said about themselves for later chats.</li>
 *   <li>{@code share_knowledge} queues a course tip or a claimed fact for staff review; it never reaches other
 *       students until staff approve it.</li>
 * </ul>
 */
final class AiAdvisorTools {

    private static final ObjectMapper JSON = new ObjectMapper();

    /**
     * Sent with every message (also when an admin wrote their own system prompt): what the advisor can do for the
     * student, so it prepares the change instead of sending them to another page.
     */
    static final String ACTIONS_NOTE = """
            ACTIONS YOU CAN TAKE FOR THE STUDENT (prepare them yourself with a tool; never tell the student to do \
            these on another page, and never say they are done before the student presses the button on the card):
            - Add courses to, or remove them from, the Draft (the next term being planned in Curriculum Courses, \
            shown as "Draft · <term>", e.g. "SP27 draft" = Draft · SP2027): call propose_draft_change.
            - Marks change on the Grades page at any time: never rely on earlier messages or cards for a course's \
            current marks. Use CURRENT GRADE SHEETS below when the course is listed there (it is read fresh for \
            this message); otherwise call get_grade_sheet first. Answer from that (mark per column, average, \
            transcript result).
            - Record marks: after get_grade_sheet, if the course has more than one column and the student only gave \
            an overall mark ("I passed JPD123 with 7"), do not propose yet. Ask whether they remember each column's \
            mark, listing the columns (name and weight). If some columns already have marks, say so and that \
            recording only the overall mark will clear them, e.g. "If you don't remember them, I'll set ECI101 to \
            8.0 and clear your current column marks (Assignment 10, ...)." Then wait for their answer. Propose column \
            marks in scores (the average and pass/fail are then computed). Use final_score (with passed) only after \
            the student confirms they do not know the column marks, or when the course has a single column. If \
            they give no number, ask for it.
            - Results must follow the academic rules, which FAAPS checks for you: a course needs its prerequisites \
            passed in an EARLIER term (the same term only if it ran in the 3-week block after them), an elective \
            slot (codes like SE_GRA_ELE) is not a course, and a term cannot be in the future. When the student \
            says they passed a course, ask in which term unless it is clear (pass it as term), and for a course \
            that would share a term with its prerequisite, which block it ran in. If propose_grade_update comes \
            back refused_by_academic_rules, explain the reasons; do not offer the change or say it is recorded.
            - Learning tasks and goals of a course (its Course Learning Plan): when the student asks you to make, \
            add or "update" tasks for a course, call propose_learning_tasks with the tasks themselves (never tell \
            them to add tasks by hand). Each task: a short action title (under 80 characters), a one-line \
            description of what "done" means, a due date inside the term when you know it, and a resource URL only \
            when it is a real link from the context (e.g. the FLM syllabus). 5-15 tasks, in study order.
            - Move courses between later terms of the roadmap: call propose_roadmap_change.
            """;

    private final JdbcTemplate jdbc;
    private final StudentRoadmapService roadmaps;
    private final AiKnowledgeStore knowledge;
    private final AiStudentActions actions;
    private volatile boolean ready;

    AiAdvisorTools(JdbcTemplate jdbc, StudentRoadmapService roadmaps, AiKnowledgeStore knowledge,
            StudentCourseGradeService grades) {
        this(jdbc, roadmaps, knowledge, grades, null);
    }

    /** {@code effectiveCurriculum}: the student's curriculum codes as the portal shows them (combo included). */
    AiAdvisorTools(JdbcTemplate jdbc, StudentRoadmapService roadmaps, AiKnowledgeStore knowledge,
            StudentCourseGradeService grades, java.util.function.Function<UUID, Set<String>> effectiveCurriculum) {
        this.jdbc = jdbc;
        this.roadmaps = roadmaps;
        this.knowledge = knowledge;
        this.actions = new AiStudentActions(jdbc, grades, effectiveCurriculum);
        try {
            ensureTable();
        } catch (Exception ignored) {
            // Retried on first use.
        }
    }

    static List<GeminiGateway.ToolSpec> specs() {
        return List.of(
                new GeminiGateway.ToolSpec("propose_roadmap_change",
                        "Prepare a change to the roadmap the student follows: move remaining courses to other terms "
                                + "(for example keep only one course next term and push the others later). The "
                                + "student sees the result with warnings and decides whether to apply it; nothing "
                                + "changes before that. Use course codes and term codes (SP2027, SU2027, FA2027) from "
                                + "the context. Give every course that must move.",
                        object(Map.of(
                                "moves", Map.of("type", "ARRAY", "description", "Courses to move",
                                        "items", object(Map.of(
                                                "course_code", Map.of("type", "STRING"),
                                                "term", Map.of("type", "STRING",
                                                        "description", "Target term code, e.g. SU2027")),
                                                List.of("course_code", "term"))),
                                "summary", Map.of("type", "STRING",
                                        "description", "One sentence in the student's language: what this change does")),
                                List.of("moves", "summary"))),
                new GeminiGateway.ToolSpec("remember_about_student",
                        "Remember a lasting fact the student told you about themselves (experience, job, "
                                + "constraints, preferences, plans), so you know it in later chats. Not for things "
                                + "already in the FAAPS context and not for facts about the university.",
                        object(Map.of("fact", Map.of("type", "STRING",
                                "description", "Short third-person sentence, e.g. 'Finished an internship at AWS "
                                        + "in 2026; works part-time on weekends.'")), List.of("fact"))),
                new GeminiGateway.ToolSpec("share_knowledge",
                        "Send something the student said that could help other students (a tip about a course) or "
                                + "that they claim about the university (a fee, a rule, a deadline) to staff for "
                                + "review. It is NOT a verified fact: never present it as one.",
                        object(Map.of(
                                "kind", Map.of("type", "STRING", "enum", List.of("COURSE_TIP", "FACT_CLAIM")),
                                "course_code", Map.of("type", "STRING", "description", "Course code, if any"),
                                "claim", Map.of("type", "STRING", "description", "The tip or claim, one or two "
                                        + "sentences, as the student said it")),
                                List.of("kind", "claim"))),
                new GeminiGateway.ToolSpec("get_grade_sheet",
                        "Read the grade columns of a course (name, weight, criteria), the marks the student entered "
                                + "so far, the average, pass/fail status and the mark still needed on the final "
                                + "exam. Use it before proposing marks when you do not know the column names.",
                        object(Map.of("course_code", Map.of("type", "STRING", "description", "e.g. PRF192")),
                                List.of("course_code"))),
                new GeminiGateway.ToolSpec("propose_draft_change",
                        "Prepare adding courses to, or removing them from, the Draft: the next term the student is "
                                + "planning in Curriculum Courses (\"Draft · <term>\"). For terms after the Draft "
                                + "use propose_roadmap_change instead. Passed or in-progress courses and courses "
                                + "outside the curriculum are skipped; missing prerequisites come back as warnings. "
                                + "Nothing changes until the student presses Apply.",
                        object(Map.of(
                                "add", Map.of("type", "ARRAY", "items", Map.of("type", "STRING"),
                                        "description", "Course codes to put into the Draft"),
                                "remove", Map.of("type", "ARRAY", "items", Map.of("type", "STRING"),
                                        "description", "Course codes to take out of the Draft (back to Course Pool)"),
                                "summary", Map.of("type", "STRING",
                                        "description", "One sentence in the student's language: what this change does")),
                                List.of("summary"))),
                new GeminiGateway.ToolSpec("propose_grade_update",
                        "Prepare recording the student's marks for a course: marks per grade column (names from "
                                + "get_grade_sheet; ask for every column before proposing), or only the overall "
                                + "final mark when the student says they do not know the column marks. Only use "
                                + "numbers the student gave you. The marks are saved (and the transcript updated "
                                + "once every column has a mark) only when the student presses Apply.",
                        object(Map.of(
                                "course_code", Map.of("type", "STRING"),
                                "scores", Map.of("type", "ARRAY", "description", "Marks per grade column, 0-10",
                                        "items", object(Map.of(
                                                "component", Map.of("type", "STRING",
                                                        "description", "Column name or key from get_grade_sheet"),
                                                "score", Map.of("type", "NUMBER")),
                                                List.of("component", "score"))),
                                "final_score", Map.of("type", "NUMBER",
                                        "description", "Overall final mark 0-10, when no column marks are given"),
                                "passed", Map.of("type", "BOOLEAN",
                                        "description", "Only with final_score, when the student said pass or fail"),
                                "term", Map.of("type", "STRING",
                                        "description", "Term the course was taken in (e.g. SU2026), when the "
                                                + "student said it; empty = the attempt being studied / this term"),
                                "block", Map.of("type", "STRING",
                                        "description", "Block it ran in (BLOCK_10W, BLOCK_5W, BLOCK_3W), only when "
                                                + "the student said it"),
                                "summary", Map.of("type", "STRING",
                                        "description", "One sentence in the student's language: what this records")),
                                List.of("course_code", "summary"))),
                new GeminiGateway.ToolSpec("propose_learning_tasks",
                        "Prepare adding learning tasks (and optionally goals) to a course's learning plan, shown "
                                + "on the Course Learning Plan page. Tasks already in the plan are skipped. Nothing "
                                + "changes until the student presses the button on the card.",
                        object(Map.of(
                                "course_code", Map.of("type", "STRING"),
                                "tasks", Map.of("type", "ARRAY", "description", "Tasks in study order",
                                        "items", object(Map.of(
                                                "title", Map.of("type", "STRING",
                                                        "description", "Short action, under 80 characters"),
                                                "description", Map.of("type", "STRING",
                                                        "description", "One line: what done means"),
                                                "due_date", Map.of("type", "STRING",
                                                        "description", "YYYY-MM-DD, only when known"),
                                                "resource_url", Map.of("type", "STRING",
                                                        "description", "A real link from the context, or empty")),
                                                List.of("title"))),
                                "goals", Map.of("type", "ARRAY", "items", Map.of("type", "STRING"),
                                        "description", "Optional goals for the course, one sentence each"),
                                "summary", Map.of("type", "STRING",
                                        "description", "One sentence in the student's language: what this adds")),
                                List.of("course_code", "tasks", "summary"))));
    }

    /** One chat answer: runs the tools for this student and remembers the proposal it made, if any. */
    final class Session implements GeminiGateway.ToolHandler {
        private final UUID studentId;
        private final UUID conversationId;
        private final String messageId;
        private AiPlanProposalDto proposal;

        Session(UUID studentId, UUID conversationId, String messageId) {
            this.studentId = studentId;
            this.conversationId = conversationId;
            this.messageId = messageId;
        }

        AiPlanProposalDto proposal() {
            return proposal;
        }

        @Override
        public Map<String, Object> call(String name, JsonNode args) {
            try {
                return switch (name) {
                    case "propose_roadmap_change" -> propose(args);
                    case "get_grade_sheet" -> actions.gradeSheet(studentId, args.path("course_code").asText(""));
                    case "propose_draft_change" -> proposeDraft(args);
                    case "propose_grade_update" -> proposeGrades(args);
                    case "propose_learning_tasks" -> proposeTasks(args);
                    case "remember_about_student" -> {
                        knowledge.remember(studentId, args.path("fact").asText(""));
                        yield Map.of("saved", true);
                    }
                    case "share_knowledge" -> {
                        knowledge.addCandidate(studentId, args.path("kind").asText(""),
                                args.path("course_code").asText(null), args.path("claim").asText(""), conversationId);
                        yield Map.of("queued_for_staff_review", true, "note", "Not verified yet: do not present it "
                                + "as a fact. You may tell the student it was sent to staff.");
                    }
                    default -> Map.of("error", "Unknown tool " + name);
                };
            } catch (RuntimeException ex) {
                return Map.of("error", ex.getMessage() == null ? ex.toString() : ex.getMessage());
            }
        }

        private Map<String, Object> propose(JsonNode args) {
            Map<String, String> moves = new LinkedHashMap<>();
            for (JsonNode move : args.path("moves")) {
                moves.put(move.path("course_code").asText(""), move.path("term").asText(""));
            }
            StudentRoadmapService.MovePreview preview = roadmaps.previewMoves(studentId, moves);
            if (preview.changes().isEmpty()) {
                return Map.of("ok", false, "message", "Nothing would change.", "ignored", preview.ignored());
            }
            List<AiProposalTermDto> terms = new ArrayList<>();
            for (RoadmapSemesterDto semester : preview.semesters()) {
                List<String> courses = new ArrayList<>();
                for (RoadmapCourseDto c : semester.courses()) {
                    courses.add(c.courseCode() + " " + c.courseName());
                }
                terms.add(new AiProposalTermDto(semester.semesterCode(), semester.totalCredits(), courses));
            }
            String projected = preview.goalCheck() == null ? null : preview.goalCheck().projectedGraduationTerm();
            String id = UUID.randomUUID().toString();
            AiPlanProposalDto dto = new AiPlanProposalDto(id, "PENDING", args.path("summary").asText(""),
                    preview.changes(), preview.warnings(), terms, projected);
            save(dto, preview.request());
            proposal = dto;
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("proposal_id", id);
            result.put("changes", preview.changes());
            result.put("warnings", preview.warnings());
            result.put("ignored", preview.ignored());
            result.put("terms", terms.stream().limit(4).map(t -> t.semesterCode() + " (" + t.totalCredits() + " cr): "
                    + String.join(", ", t.courses())).toList());
            result.put("projected_graduation_term", projected == null ? "unknown" : projected);
            result.put("note", "Not applied yet. The student sees this as a card with Apply and Dismiss buttons: "
                    + "explain the change and every warning, then ask them to review and press Apply.");
            return result;
        }

        private Map<String, Object> proposeDraft(JsonNode args) {
            AiStudentActions.DraftPreview preview = actions.previewDraft(studentId, strings(args.path("add")),
                    strings(args.path("remove")));
            if (preview.changes().isEmpty()) {
                return Map.of("ok", false, "message", "Nothing would change.", "warnings", preview.warnings());
            }
            String id = UUID.randomUUID().toString();
            AiPlanProposalDto dto = new AiPlanProposalDto(id, "PENDING", args.path("summary").asText(""),
                    preview.changes(), preview.warnings(), List.of(), null, "DRAFT");
            Map<String, Object> request = new LinkedHashMap<>();
            request.put("kind", "DRAFT");
            request.put("add", preview.add());
            request.put("remove", preview.remove());
            save(dto, request);
            proposal = dto;
            return pendingResult(id, preview.changes(), preview.warnings());
        }

        private Map<String, Object> proposeGrades(JsonNode args) {
            Map<String, BigDecimal> named = new LinkedHashMap<>();
            for (JsonNode s : args.path("scores")) {
                if (s.path("score").isNumber()) {
                    named.put(s.path("component").asText(""), s.path("score").decimalValue());
                }
            }
            BigDecimal finalScore = args.path("final_score").isNumber() ? args.path("final_score").decimalValue() : null;
            Boolean passed = args.path("passed").isBoolean() ? args.path("passed").asBoolean() : null;
            String code = args.path("course_code").asText("");
            AiStudentActions.GradePreview preview = actions.previewGrades(studentId, code, named, finalScore, passed,
                    args.path("term").asText(null), args.path("block").asText(null));
            if (preview == null) {
                return Map.of("ok", false, "message", code + " is not a course in FAAPS.");
            }
            if (preview.refused()) {
                return Map.of("ok", false, "refused_by_academic_rules", preview.warnings(),
                        "note", "Not recorded and no card was shown. Explain these reasons to the student plainly. "
                                + "Offer it again only if they give facts that change them (another term, the block "
                                + "the course ran in, the real course code for an elective slot); never just repeat it.");
            }
            if (preview.changes().isEmpty()) {
                return Map.of("ok", false, "message", "No mark to record: ask the student for the marks first.",
                        "warnings", preview.warnings(), "columns", actions.gradeSheet(studentId, code));
            }
            String id = UUID.randomUUID().toString();
            AiPlanProposalDto dto = new AiPlanProposalDto(id, "PENDING", args.path("summary").asText(""),
                    preview.changes(), preview.warnings(), List.of(), null, "GRADES");
            Map<String, Object> request = new LinkedHashMap<>();
            request.put("kind", "GRADES");
            request.put("courseId", preview.courseId());
            request.put("scores", preview.scores());
            request.put("finalScore", preview.finalScore());
            request.put("passed", preview.passed());
            request.put("term", preview.term());
            request.put("block", preview.block());
            save(dto, request);
            proposal = dto;
            return pendingResult(id, preview.changes(), preview.warnings());
        }

        private Map<String, Object> proposeTasks(JsonNode args) {
            List<AiStudentActions.TaskDraft> drafts = new ArrayList<>();
            for (JsonNode t : args.path("tasks")) {
                drafts.add(new AiStudentActions.TaskDraft(t.path("title").asText(""), t.path("description").asText(null),
                        t.path("due_date").asText(null), t.path("resource_url").asText(null)));
            }
            String code = args.path("course_code").asText("");
            AiStudentActions.TaskPreview preview = actions.previewTasks(studentId, code, drafts,
                    strings(args.path("goals")));
            if (preview == null) {
                return Map.of("ok", false, "message", code + " is not a course in FAAPS.");
            }
            if (preview.changes().isEmpty()) {
                return Map.of("ok", false, "message", "Nothing would be added.", "warnings", preview.warnings());
            }
            String id = UUID.randomUUID().toString();
            AiPlanProposalDto dto = new AiPlanProposalDto(id, "PENDING", args.path("summary").asText(""),
                    preview.changes(), preview.warnings(), List.of(), null, "TASKS");
            Map<String, Object> request = new LinkedHashMap<>();
            request.put("kind", "TASKS");
            request.put("courseId", preview.courseId());
            request.put("tasks", preview.tasks());
            request.put("goals", preview.goals());
            save(dto, request);
            proposal = dto;
            return pendingResult(id, preview.changes(), preview.warnings());
        }

        private Map<String, Object> pendingResult(String id, List<String> changes, List<String> warnings) {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("proposal_id", id);
            result.put("changes", changes);
            result.put("warnings", warnings);
            result.put("note", "Not applied yet. The student sees this as a card with Apply and Dismiss buttons: "
                    + "explain the change and every warning, then ask them to review and press Apply.");
            return result;
        }

        private void save(AiPlanProposalDto dto, Object request) {
            ensureTable();
            try {
                jdbc.update("""
                        INSERT INTO ai_plan_proposals (id, student_id, message_id, request_json, view_json, status,
                                                       created_at)
                        VALUES (?, ?, ?, ?, ?, 'PENDING', ?)
                        """, dto.id(), studentId.toString(), messageId, JSON.writeValueAsString(request),
                        JSON.writeValueAsString(dto), Timestamp.valueOf(LocalDateTime.now().withNano(0)));
            } catch (com.fasterxml.jackson.core.JsonProcessingException ex) {
                throw new IllegalStateException("Could not store the proposal", ex);
            }
        }
    }

    /**
     * The student's recent roadmap proposals and what happened to them, so the advisor never claims a change it
     * only proposed (or that failed) was made.
     */
    String proposalStatusContext(UUID studentId) {
        StringBuilder sb = new StringBuilder(ACTIONS_NOTE).append("CHANGES YOU PROPOSED (roadmap, Draft or marks; a change is in effect ")
                .append("ONLY when it is APPLIED here; otherwise never say you changed, updated, scheduled or saved ")
                .append("anything: call the matching propose_ tool and ask the student to press Apply):\n");
        try {
            ensureTable();
            List<String> rows = jdbc.query("""
                    SELECT status, view_json FROM ai_plan_proposals WHERE student_id = ?
                    ORDER BY created_at DESC LIMIT 5
                    """, (rs, rowNum) -> {
                AiPlanProposalDto dto = read(rs.getString("view_json"), rs.getString("status"));
                return dto == null ? null : "- " + dto.status() + ": " + String.join("; ", dto.changes());
            }, studentId.toString());
            rows.removeIf(java.util.Objects::isNull);
            sb.append(rows.isEmpty() ? "- none\n" : String.join("\n", rows) + "\n");
        } catch (Exception ignored) {
            sb.append("- unknown\n");
        }
        return sb.toString();
    }

    private static final java.util.regex.Pattern FULL_CODE =
            java.util.regex.Pattern.compile("(?<![\\p{L}\\p{N}])(\\p{L}{2,4}\\d{3}\\p{L}{0,2})(?![\\p{L}\\p{N}])");
    private static final java.util.regex.Pattern SHORT_CODE =
            java.util.regex.Pattern.compile("(?<![\\p{L}\\p{N}])(\\p{L}{3})(?![\\p{L}\\p{N}])");

    /**
     * The grade sheets of the courses named in the student's message (at most three), read now: the advisor
     * answers about marks from them without a get_grade_sheet round trip. "ECI101" names a course; a bare prefix
     * such as "ECI" or "JPD" does too when exactly one course of the student's curriculum starts with it.
     */
    String gradeSheetContext(UUID studentId, String message) {
        if (message == null || message.isBlank()) return "";
        Set<String> codes = new java.util.LinkedHashSet<>();
        var full = FULL_CODE.matcher(message);
        while (full.find()) codes.add(full.group(1).toUpperCase(java.util.Locale.ROOT));
        Set<String> curriculum = null;
        var shortCode = SHORT_CODE.matcher(message);
        while (shortCode.find()) {
            String prefix = shortCode.group(1).toUpperCase(java.util.Locale.ROOT);
            if (!prefix.equals(shortCode.group(1))) continue; // only upper-case abbreviations, not words
            if (curriculum == null) curriculum = actions.curriculumCodes(studentId);
            List<String> matches = curriculum.stream().filter(c -> c.startsWith(prefix)).toList();
            if (matches.size() == 1) codes.add(matches.get(0));
        }
        StringBuilder sb = new StringBuilder();
        int n = 0;
        for (String code : codes) {
            if (n >= 3) break;
            Map<String, Object> sheet = actions.gradeSheet(studentId, code);
            if (sheet.containsKey("error")) continue;
            try {
                sb.append("- ").append(JSON.writeValueAsString(sheet)).append('\n');
                n++;
            } catch (Exception ignored) {
                // A sheet that cannot be written is simply left out.
            }
        }
        return n == 0 ? "" : "CURRENT GRADE SHEETS (read just now for the courses in this message):\n" + sb;
    }

    Session session(UUID studentId, UUID conversationId, String messageId) {
        return new Session(studentId, conversationId, messageId);
    }

    /** The latest proposal of each assistant message of a conversation. */
    Map<String, AiPlanProposalDto> loadFor(String conversationId) {
        Map<String, AiPlanProposalDto> out = new HashMap<>();
        try {
            ensureTable();
            jdbc.query("""
                    SELECT p.message_id, p.view_json, p.status FROM ai_plan_proposals p
                    JOIN ai_messages m ON m.id = p.message_id
                    WHERE m.conversation_id = ? ORDER BY p.created_at
                    """, rs -> {
                AiPlanProposalDto dto = read(rs.getString("view_json"), rs.getString("status"));
                if (dto != null) {
                    out.put(rs.getString("message_id"), dto);
                }
            }, conversationId);
        } catch (Exception ignored) {
            // No proposals table yet.
        }
        return out;
    }

    /**
     * Applies a pending proposal: a roadmap change becomes the student's custom roadmap (the version they follow
     * from now on), a Draft change updates their Draft placements, a grade update saves their marks.
     */
    AiPlanProposalDto apply(UUID studentId, String proposalId) {
        String[] row = pending(studentId, proposalId);
        try {
            JsonNode request = JSON.readTree(row[0]);
            switch (request.path("kind").asText("ROADMAP")) {
                case "DRAFT" -> actions.applyDraft(studentId, strings(request.path("add")),
                        strings(request.path("remove")));
                case "GRADES" -> {
                    Map<String, BigDecimal> scores = new LinkedHashMap<>();
                    request.path("scores").fields().forEachRemaining(e -> scores.put(e.getKey(), e.getValue().decimalValue()));
                    actions.applyGrades(studentId, request.path("courseId").asText(), scores,
                            request.path("finalScore").isNumber() ? request.path("finalScore").decimalValue() : null,
                            request.path("passed").isBoolean() ? request.path("passed").asBoolean() : null,
                            request.path("term").isTextual() ? request.path("term").asText() : null,
                            request.path("block").isTextual() ? request.path("block").asText() : null);
                }
                case "TASKS" -> {
                    List<AiStudentActions.TaskDraft> tasks = new ArrayList<>();
                    for (JsonNode t : request.path("tasks")) {
                        tasks.add(new AiStudentActions.TaskDraft(t.path("title").asText(""),
                                t.path("description").isTextual() ? t.path("description").asText() : null,
                                t.path("dueDate").isTextual() ? t.path("dueDate").asText() : null,
                                t.path("resourceUrl").isTextual() ? t.path("resourceUrl").asText() : null));
                    }
                    actions.applyTasks(studentId, request.path("courseId").asText(), tasks,
                            strings(request.path("goals")));
                }
                default -> roadmaps.saveCustom(studentId, JSON.treeToValue(request, SaveCustomRoadmapDto.class));
            }
        } catch (com.fasterxml.jackson.core.JsonProcessingException ex) {
            throw new IllegalStateException("The stored proposal could not be read", ex);
        }
        decide(proposalId, "APPLIED");
        return read(row[1], "APPLIED");
    }

    AiPlanProposalDto dismiss(UUID studentId, String proposalId) {
        String[] row = pending(studentId, proposalId);
        decide(proposalId, "DISMISSED");
        return read(row[1], "DISMISSED");
    }

    private String[] pending(UUID studentId, String proposalId) {
        ensureTable();
        List<String[]> rows = jdbc.query("""
                SELECT request_json, view_json, status FROM ai_plan_proposals WHERE id = ? AND student_id = ?
                """, (rs, rowNum) -> new String[] {rs.getString(1), rs.getString(2), rs.getString(3)},
                proposalId, studentId.toString());
        if (rows.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Proposal not found");
        }
        if (!"PENDING".equals(rows.get(0)[2])) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "This proposal was already "
                    + rows.get(0)[2].toLowerCase(java.util.Locale.ROOT) + ".");
        }
        return rows.get(0);
    }

    private void decide(String proposalId, String status) {
        jdbc.update("UPDATE ai_plan_proposals SET status = ?, decided_at = ? WHERE id = ?", status,
                Timestamp.valueOf(LocalDateTime.now().withNano(0)), proposalId);
    }

    private static AiPlanProposalDto read(String json, String status) {
        try {
            return JSON.readValue(json, AiPlanProposalDto.class).withStatus(status);
        } catch (Exception ex) {
            return null;
        }
    }

    private static List<String> strings(JsonNode array) {
        List<String> out = new ArrayList<>();
        for (JsonNode n : array) {
            if (n.isTextual() && !n.asText().isBlank()) {
                out.add(n.asText().strip());
            }
        }
        return out;
    }

    private static Map<String, Object> object(Map<String, Object> properties, List<String> required) {
        return Map.of("type", "OBJECT", "properties", properties, "required", required);
    }

    private void ensureTable() {
        if (ready) {
            return;
        }
        synchronized (this) {
            if (ready) {
                return;
            }
            jdbc.execute("""
                    CREATE TABLE IF NOT EXISTS ai_plan_proposals (
                        id CHAR(36) PRIMARY KEY,
                        student_id CHAR(36) NOT NULL,
                        message_id CHAR(36) NOT NULL,
                        request_json LONGTEXT NOT NULL,
                        view_json LONGTEXT NOT NULL,
                        status VARCHAR(20) NOT NULL DEFAULT 'PENDING',
                        created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
                        decided_at TIMESTAMP NULL
                    )
                    """);
            ready = true;
        }
    }
}
