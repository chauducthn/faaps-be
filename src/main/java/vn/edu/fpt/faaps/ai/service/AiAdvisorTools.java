package vn.edu.fpt.faaps.ai.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.server.ResponseStatusException;
import vn.edu.fpt.faaps.ai.dto.StudentAiDtos.AiPlanProposalDto;
import vn.edu.fpt.faaps.ai.dto.StudentAiDtos.AiProposalTermDto;
import vn.edu.fpt.faaps.ai.dto.StudentAiDtos.RoadmapCourseDto;
import vn.edu.fpt.faaps.ai.dto.StudentAiDtos.RoadmapSemesterDto;
import vn.edu.fpt.faaps.ai.dto.StudentAiDtos.SaveCustomRoadmapDto;

/**
 * The actions the AI advisor can take in a chat. None of them changes the student's plan directly:
 * <ul>
 *   <li>{@code propose_roadmap_change} prepares a change of the roadmap the student follows; it is shown as a card
 *       and applied only when the student presses Apply (then saved as their custom version, which they can undo
 *       by switching versions).</li>
 *   <li>{@code remember_about_student} keeps something the student said about themselves for later chats.</li>
 *   <li>{@code share_knowledge} queues a course tip or a claimed fact for staff review; it never reaches other
 *       students until staff approve it.</li>
 * </ul>
 */
final class AiAdvisorTools {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final JdbcTemplate jdbc;
    private final StudentRoadmapService roadmaps;
    private final AiKnowledgeStore knowledge;
    private volatile boolean ready;

    AiAdvisorTools(JdbcTemplate jdbc, StudentRoadmapService roadmaps, AiKnowledgeStore knowledge) {
        this.jdbc = jdbc;
        this.roadmaps = roadmaps;
        this.knowledge = knowledge;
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
                                List.of("kind", "claim"))));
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

        private void save(AiPlanProposalDto dto, SaveCustomRoadmapDto request) {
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
        StringBuilder sb = new StringBuilder("ROADMAP CHANGES YOU PROPOSED (a change is in effect ONLY when it is ")
                .append("APPLIED here; otherwise never say you changed, updated or scheduled the roadmap: call ")
                .append("propose_roadmap_change and ask the student to press Apply):\n");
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

    /** Applies a pending proposal as the student's custom roadmap (the version they follow from now on). */
    AiPlanProposalDto apply(UUID studentId, String proposalId) {
        String[] row = pending(studentId, proposalId);
        try {
            roadmaps.saveCustom(studentId, JSON.readValue(row[0], SaveCustomRoadmapDto.class));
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
            AiPlanProposalDto dto = JSON.readValue(json, AiPlanProposalDto.class);
            return new AiPlanProposalDto(dto.id(), status, dto.summary(), dto.changes(), dto.warnings(), dto.terms(),
                    dto.projectedGraduationTerm());
        } catch (Exception ex) {
            return null;
        }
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
