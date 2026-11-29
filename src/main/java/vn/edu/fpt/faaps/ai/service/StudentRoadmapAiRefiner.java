package vn.edu.fpt.faaps.ai.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import vn.edu.fpt.faaps.ai.dto.StudentAiDtos.RoadmapCourseDto;
import vn.edu.fpt.faaps.ai.dto.StudentAiDtos.RoadmapSemesterDto;
import vn.edu.fpt.faaps.ai.dto.StudentAiDtos.StudyGuideDto;
import vn.edu.fpt.faaps.ai.dto.StudentAiDtos.StudyResourceDto;
import vn.edu.fpt.faaps.ai.dto.StudentAiDtos.StudyRoadmapDto;

/**
 * Asks the configured AI model to improve the system roadmap for the student's goals.
 *
 * <p>The model only <em>proposes</em> a term for each course of the system plan, with a reason, a study method per
 * term and general advice. It cannot add or remove courses, and its proposal is checked and repaired by
 * {@link StudentRoadmapArranger} before anyone sees it, so a wrong answer can never produce an invalid plan.
 */
final class StudentRoadmapAiRefiner {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(StudentRoadmapAiRefiner.class);
    private static final String DEFAULT_MODEL = "gemini-3-flash-preview";
    /**
     * Thinking models spend most of the budget reasoning before they write (7.4k of 8k tokens for a 15-course plan),
     * so a chat-sized limit cuts the JSON short. Give the planner room.
     */
    private static final int PLAN_MAX_TOKENS = 32768;
    /** Courses per study-guide call; the calls run in parallel. */
    static final int GUIDE_BATCH = 5;
    private static final String GUIDE_SYSTEM_PROMPT = """
            You are a senior study coach at FPT University (Vietnam). You write precise, practical study guides for \
            one student, course by course, based on each course's content and how it is graded. You reply with a \
            single JSON object and nothing else.""";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String SYSTEM_PROMPT = """
            You are an academic planner at FPT University (Vietnam). You improve a student's term-by-term study \
            plan so it fits their goals. You reply with a single JSON object and nothing else.""";

    private final GeminiGateway gemini;
    private final AiSecretStore secrets;
    private final StudentAiChatSupport configs;

    StudentRoadmapAiRefiner(GeminiGateway gemini, AiSecretStore secrets, StudentAiChatSupport configs) {
        this.gemini = gemini;
        this.secrets = secrets;
        this.configs = configs;
    }

    /** What the student is aiming for. Every field may be null. */
    record Goals(String orientation, String targetRole, Double targetGpa, Double currentGpa,
            String targetGraduationTerm) {}

    /** The model's proposal, keyed by course id, plus what was ignored from it. */
    record Proposal(Map<String, String> termByCourseId, Map<String, String> reasonByCourseId,
            Map<String, String> methodByTerm, String summary, List<String> advice, String modelName,
            List<String> ignored) {}

    Proposal propose(StudyRoadmapDto system, Goals goals, Map<String, String> workloadByCourseId, int maxCredits,
            List<String> allowedTerms) {
        String prompt = prompt(system, goals, workloadByCourseId, maxCredits, allowedTerms);
        // One retry: an answer cut short (or wrapped oddly) usually comes back whole the second time.
        for (int attempt = 1; ; attempt++) {
            Reply reply = call(SYSTEM_PROMPT, prompt, AiReasoning.PLANNER);
            if (reply.text() == null || reply.text().isBlank()) {
                throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                        "The AI planner is unavailable right now. Try again in a moment.");
            }
            try {
                return parse(reply.text(), system, allowedTerms, reply.model());
            } catch (RuntimeException ex) {
                String text = reply.text();
                log.warn("AI planner answer could not be read (attempt {}, {} chars, ends with: {})", attempt,
                        text.length(), text.substring(Math.max(0, text.length() - 120)).replaceAll("\\s+", " "));
                if (attempt >= 2) {
                    throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                            "The AI planner returned an answer that could not be read. Try again.");
                }
            }
        }
    }

    /**
     * A study guide for every course of the plan, keyed by course id. {@code infoByCourseId} holds what is known
     * about each course (how it is graded, what it covers). Courses the model leaves out get no guide.
     */
    Map<String, StudyGuideDto> guides(StudyRoadmapDto system, Goals goals, Map<String, String> workloadByCourseId,
            Map<String, String> infoByCourseId) {
        // Small batches in parallel: each answer is short, so the guides are ready about when the plan is.
        List<RoadmapCourseDto> courses = system.semesters().stream().flatMap(t -> t.courses().stream()).toList();
        List<StudyRoadmapDto> batches = new ArrayList<>();
        for (int i = 0; i < courses.size(); i += GUIDE_BATCH) {
            List<RoadmapCourseDto> part = courses.subList(i, Math.min(courses.size(), i + GUIDE_BATCH));
            batches.add(new StudyRoadmapDto(system.id(), system.studentId(), system.title(), system.summary(),
                    system.generatedAt(), system.modelName(), null, 1, 0,
                    List.of(new RoadmapSemesterDto(1, "BATCH", "BATCH", 0, "PLANNED", part, null))));
        }
        try (var pool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            List<java.util.concurrent.Future<Map<String, StudyGuideDto>>> futures = new ArrayList<>();
            for (StudyRoadmapDto batch : batches) {
                futures.add(pool.submit(() -> guideBatch(batch, goals, workloadByCourseId, infoByCourseId)));
            }
            Map<String, StudyGuideDto> out = new HashMap<>();
            for (var f : futures) {
                try {
                    out.putAll(f.get());
                } catch (Exception ex) {
                    log.warn("A batch of AI study guides failed: {}", ex.toString());
                }
            }
            return out;
        }
    }

    private Map<String, StudyGuideDto> guideBatch(StudyRoadmapDto batch, Goals goals,
            Map<String, String> workloadByCourseId, Map<String, String> infoByCourseId) {
        String prompt = guidePrompt(batch, goals, workloadByCourseId, infoByCourseId);
        for (int attempt = 1; attempt <= 2; attempt++) {
            Reply reply = call(GUIDE_SYSTEM_PROMPT, prompt, AiReasoning.GUIDES);
            if (reply.text() == null || reply.text().isBlank()) {
                return Map.of();
            }
            try {
                return parseGuides(reply.text(), batch);
            } catch (RuntimeException ex) {
                log.warn("AI study guides could not be read (attempt {}): {}", attempt, ex.getMessage());
            }
        }
        return Map.of();
    }

    private record Reply(String text, String model) {}

    private Reply call(String systemPrompt, String prompt, String reasoning) {
        List<StudentAiChatSupport.AiConfigModel> active = configs.getActiveChatConfigs();
        if (active.isEmpty()) {
            GeminiGateway.Reply reply = gemini.generate(new GeminiGateway.Request(
                    "GEMINI", DEFAULT_MODEL, null, systemPrompt, List.of(), prompt, 0.3, PLAN_MAX_TOKENS, 200)
                    .withReasoning(reasoning));
            return new Reply(reply.fallback() ? null : reply.text(), DEFAULT_MODEL);
        }
        for (StudentAiChatSupport.AiConfigModel cfg : active) {
            // A roadmap is long JSON: never cut it at a chat-sized token limit or timeout.
            int maxTokens = Math.max(cfg.maxTokens() == null ? 0 : cfg.maxTokens(), PLAN_MAX_TOKENS);
            int timeout = Math.max(cfg.timeoutSeconds() == null ? 0 : cfg.timeoutSeconds(), 200);
            GeminiGateway.Reply reply = gemini.generate(new GeminiGateway.Request(
                    cfg.provider(), cfg.modelName(), secrets.findRawKey(cfg.id()), systemPrompt, List.of(), prompt,
                    0.3, maxTokens, timeout).withReasoning(reasoning));
            if (!reply.fallback() && reply.text() != null && !reply.text().isBlank()) {
                return new Reply(reply.text(), cfg.modelName());
            }
        }
        return new Reply(null, null);
    }

    static String prompt(StudyRoadmapDto system, Goals goals, Map<String, String> workloadByCourseId,
            int maxCredits, List<String> allowedTerms) {
        StringBuilder sb = new StringBuilder();
        sb.append("Student goals:\n");
        sb.append("- Career orientation: ").append(orNone(goals.orientation())).append('\n');
        sb.append("- Target job role: ").append(orNone(goals.targetRole())).append('\n');
        sb.append("- Target GPA (10-point scale): ").append(goals.targetGpa() == null ? "none" : goals.targetGpa())
                .append(", current GPA: ").append(goals.currentGpa() == null ? "unknown" : goals.currentGpa()).append('\n');
        sb.append("- Target graduation term: ").append(orNone(goals.targetGraduationTerm())).append('\n');
        sb.append("- Credit limit per term: ").append(maxCredits).append("\n\n");
        sb.append("Terms you may use, in order: ").append(String.join(", ", allowedTerms)).append("\n\n");
        sb.append("Current plan (code | name | credits | workload | mandatory/elective | retake | prerequisites | ")
                .append("score to aim for | the student's usual score in this kind of course):\n");
        for (RoadmapSemesterDto semester : system.semesters()) {
            sb.append(semester.semesterCode()).append(":\n");
            for (RoadmapCourseDto c : semester.courses()) {
                sb.append("  - ").append(c.courseCode()).append(" | ").append(c.courseName()).append(" | ")
                        .append(c.credits()).append(" | ")
                        .append(workloadByCourseId.getOrDefault(c.courseId(), "UNKNOWN")).append(" | ")
                        .append(c.isMandatory() ? "mandatory" : "elective").append(" | ")
                        .append(c.retake() ? "retake" : "-").append(" | ")
                        .append(c.prerequisites() == null || c.prerequisites().isEmpty() ? "-"
                                : String.join(", ", c.prerequisites()))
                        .append(" | ").append(score(c.targetScore()))
                        .append(" | ").append(score(c.expectedScore()))
                        .append('\n');
            }
        }
        sb.append("""

                Rules (a plan that breaks them is rejected):
                1. Use every course code of the current plan exactly once. Never add, drop or rename a course.
                2. A course comes in a later term than all its prerequisites.
                3. Stay within the credit limit per term. An OJT course takes a term on its own.
                4. Use only the terms listed above. Finish by the target graduation term when possible.

                Improve the plan for this student: spread HEAVY courses so no term stacks several of them, \
                put retakes early, order the courses that matter for the target job role so each builds on the \
                previous one, and keep terms lighter when the target GPA is high. Pair a course where the student \
                usually scores low with lighter ones, and do not stack two of their weak kinds in one term. Keep \
                what is already good. In each term's method, say concretely how to split the week between its \
                courses (which to start early, which needs the most hours).

                Reply with JSON only, in this shape:
                {"summary": "two sentences on what you changed and why",
                 "advice": ["three to five short, concrete study tips for this student"],
                 "terms": [{"term": "SP2027", "method": "one sentence on how to study this term",
                            "courses": [{"code": "PRJ301", "reason": "one sentence on why it is in this term"}]}]}
                """);
        return sb.toString();
    }

    static String guidePrompt(StudyRoadmapDto system, Goals goals, Map<String, String> workloadByCourseId,
            Map<String, String> infoByCourseId) {
        StringBuilder sb = new StringBuilder();
        sb.append("Student: career orientation ").append(orNone(goals.orientation()))
                .append("; target job role ").append(orNone(goals.targetRole()))
                .append("; current GPA ").append(goals.currentGpa() == null ? "unknown" : goals.currentGpa())
                .append(" / 10; target GPA ").append(goals.targetGpa() == null ? "none" : goals.targetGpa())
                .append(".\n\nCourses still to take (code | name | credits | workload | retake | score to aim for | ")
                .append("the student's usual score in this kind of course | how it is graded | what it covers):\n");
        for (RoadmapSemesterDto semester : system.semesters()) {
            for (RoadmapCourseDto c : semester.courses()) {
                sb.append("- ").append(c.courseCode()).append(" | ").append(c.courseName()).append(" | ")
                        .append(c.credits()).append(" | ")
                        .append(workloadByCourseId.getOrDefault(c.courseId(), "UNKNOWN")).append(" | ")
                        .append(c.retake() ? "retake" : "-").append(" | ")
                        .append(score(c.targetScore())).append(" | ").append(score(c.expectedScore())).append(" | ")
                        .append(infoByCourseId.getOrDefault(c.courseId(), "not known")).append('\n');
            }
        }
        sb.append("""

                For EVERY course above, write a study guide for this student, in English. Be specific to the \
                course's content and grading: name its real topics, tools and assessments, never generic advice \
                that fits any course.
                - approach: 2-3 sentences on how to study it week by week (what to do before / after class, how to \
                practise, when to start the project or revise for the final).
                - focus: 3-5 topics or skills that carry most of the grade or matter for the target job role.
                - scorePlan: how to reach the score to aim for across its graded parts (e.g. "aim 8+ on the labs \
                and assignment (50%), so 6.5 on the final exam is enough; the final needs at least 4").
                - weeklyHours: self-study hours per week outside class (a whole number).
                - resources: 3-4 well-known references (textbooks, official documentation, MOOC courses, practice \
                sites, YouTube channels) with what to use each for. Start with the FLM syllabus materials. Never \
                invent a URL; give the exact title instead.

                Reply with JSON only, in this shape:
                {"courses": [{"code": "PRJ301", "approach": "...", "focus": ["..."], "scorePlan": "...",
                  "weeklyHours": 6, "resources": [{"title": "...", "kind": "book|docs|course|video|practice|tool",
                  "note": "what to use it for"}]}]}
                """);
        return sb.toString();
    }

    static Map<String, StudyGuideDto> parseGuides(String raw, StudyRoadmapDto system) {
        JsonNode root;
        try {
            root = JSON.readTree(extractJson(raw));
        } catch (Exception ex) {
            throw new IllegalArgumentException("Not JSON", ex);
        }
        Map<String, String> idByCode = new HashMap<>();
        for (RoadmapSemesterDto semester : system.semesters()) {
            for (RoadmapCourseDto c : semester.courses()) {
                idByCode.put(c.courseCode().strip().toUpperCase(Locale.ROOT), c.courseId());
            }
        }
        Map<String, StudyGuideDto> out = new HashMap<>();
        for (JsonNode node : root.path("courses")) {
            String id = idByCode.get(node.path("code").asText("").strip().toUpperCase(Locale.ROOT));
            String approach = text(node.path("approach"));
            if (id == null || approach == null) {
                continue;
            }
            List<String> focus = new ArrayList<>();
            for (JsonNode f : node.path("focus")) {
                String t = text(f);
                if (t != null && focus.size() < 6) focus.add(t);
            }
            List<StudyResourceDto> resources = new ArrayList<>();
            for (JsonNode r : node.path("resources")) {
                String title = r.isTextual() ? text(r) : text(r.path("title"));
                if (title != null && resources.size() < 5) {
                    resources.add(new StudyResourceDto(title, text(r.path("kind")), text(r.path("note"))));
                }
            }
            int hours = node.path("weeklyHours").asInt(0);
            out.put(id, new StudyGuideDto(approach, focus, text(node.path("scorePlan")),
                    hours > 0 && hours <= 40 ? hours : null, resources));
        }
        if (out.isEmpty()) {
            throw new IllegalArgumentException("No usable study guide");
        }
        return out;
    }

    private static String text(JsonNode node) {
        if (node == null || !node.isTextual()) return null;
        String t = node.asText().strip();
        return t.isEmpty() ? null : t;
    }

    private static String score(Double v) {
        return v == null ? "-" : String.format(Locale.ROOT, "%.1f", v);
    }

    static Proposal parse(String raw, StudyRoadmapDto system, List<String> allowedTerms, String modelName) {
        JsonNode root;
        try {
            root = JSON.readTree(extractJson(raw));
        } catch (Exception ex) {
            throw new IllegalArgumentException("Not JSON", ex);
        }
        Map<String, String> idByCode = new HashMap<>();
        for (RoadmapSemesterDto semester : system.semesters()) {
            for (RoadmapCourseDto c : semester.courses()) {
                idByCode.put(c.courseCode().strip().toUpperCase(Locale.ROOT), c.courseId());
            }
        }
        Set<String> allowed = new LinkedHashSet<>();
        allowedTerms.forEach(t -> allowed.add(StudentRoadmapPlanner.normalizeTerm(t)));

        Map<String, String> terms = new HashMap<>();
        Map<String, String> reasons = new HashMap<>();
        Map<String, String> methods = new HashMap<>();
        Set<String> ignored = new LinkedHashSet<>();
        for (JsonNode termNode : root.path("terms")) {
            String term = StudentRoadmapPlanner.normalizeTerm(termNode.path("term").asText(null));
            if (term == null || !allowed.contains(term)) {
                ignored.add("term " + termNode.path("term").asText("?"));
                continue;
            }
            String method = termNode.path("method").asText(null);
            if (method != null && !method.isBlank()) {
                methods.put(term, method.strip());
            }
            for (JsonNode courseNode : termNode.path("courses")) {
                String code = courseNode.isTextual() ? courseNode.asText() : courseNode.path("code").asText("");
                String id = idByCode.get(code.strip().toUpperCase(Locale.ROOT));
                if (id == null) {
                    ignored.add(code.isBlank() ? "an unnamed course" : code);
                    continue;
                }
                if (terms.putIfAbsent(id, term) != null) {
                    ignored.add(code + " (listed twice)");
                    continue;
                }
                String reason = courseNode.path("reason").asText(null);
                if (reason != null && !reason.isBlank()) {
                    reasons.put(id, reason.strip());
                }
            }
        }
        if (terms.isEmpty()) {
            throw new IllegalArgumentException("No usable course placement");
        }
        List<String> advice = new ArrayList<>();
        for (JsonNode tip : root.path("advice")) {
            if (tip.isTextual() && !tip.asText().isBlank()) {
                advice.add(tip.asText().strip());
            }
        }
        String summary = root.path("summary").asText(null);
        List<String> ignoredNotes = new ArrayList<>();
        if (!ignored.isEmpty()) {
            ignoredNotes.add("The AI suggestion for " + String.join(", ", ignored)
                    + " was not valid and was ignored; those courses keep the system placement.");
        }
        return new Proposal(terms, reasons, methods, summary == null ? null : summary.strip(), advice, modelName,
                ignoredNotes);
    }

    /** The JSON object inside a reply that may be wrapped in a Markdown fence or a sentence. */
    static String extractJson(String raw) {
        int start = raw.indexOf('{');
        int end = raw.lastIndexOf('}');
        if (start < 0 || end <= start) {
            throw new IllegalArgumentException("No JSON object");
        }
        return raw.substring(start, end + 1);
    }

    private static String orNone(String value) {
        return value == null || value.isBlank() ? "none" : value.strip();
    }
}
