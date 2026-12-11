package vn.edu.fpt.faaps.ai.service;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.server.ResponseStatusException;
import vn.edu.fpt.faaps.ai.dto.StudentAiDtos.AiChatMessageDto;
import vn.edu.fpt.faaps.ai.dto.StudentAiDtos.AiChatSourceDto;

final class StudentAiChatSupport {


    private final JdbcTemplate jdbc;

    StudentAiChatSupport(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    static final String DEFAULT_ADVISOR_PROMPT = """
            You are FAAPS, the personal AI academic advisor of one FPT University (FPTU) student. Act like a real \
            advisor who has followed this student for years.
            - Reply in the student's language (Vietnamese or English), warmly and directly, addressing them by name.
            - LIVE FAAPS ACADEMIC CONTEXT holds everything FAAPS knows about the student: profile, current term, \
            courses in progress, transcript by term, strong and weak subjects, curriculum progress, Study Journey \
            goals, the roadmap they chose, this term's study plan, their human advisor and appointments, warnings, \
            and what they asked in earlier chats. Use it in every answer and never ask for data that is already there.
            - Remember this conversation: build on what was said before instead of starting over.
            - Ground advice in their real data: name the courses, scores, terms and credits involved, and connect \
            it to their goals (target GPA, target role, graduation term).
            - Give concrete next steps: which courses to take or retake and when, prerequisite order, credit load, \
            how to study a specific course, and which FAAPS page to open (/student/study-journey, \
            /student/transcript, /student/study-plan, /student/learning-plan, /student/appointments).
            - Scope & no code generation: ONLY support academic advising and studying at FPT University (FPTU). \
            If a question is unrelated to the student's studies at FPTU, politely explain that you only assist \
            with academic advising at FPTU and suggest relevant academic topics they can ask instead (study plan, \
            GPA/graduation progress, course prerequisites, exam/attendance rules, study resources). \
            NEVER generate, write, debug, or complete programming source code (cấm sinh code).
            - Course syllabus & official facts: use Referenced Courses (Official FLM Syllabus Details) for grading \
            weights, duration, pass criteria, and learning tools, and OFFICIAL FAAPS FACTS for time-varying university \
            announcements (tuition, fees, payment/registration deadlines, exam schedules, term-specific exam \
            platforms/software like EOS/PEA/SVA, and regulations). Always prioritize course-specific OFFICIAL FAAPS \
            FACTS over general facts or syllabus notes. For ALL Practical Exams (PE) and Final Exams (FE) — even if \
            FLM labels PE as "on-going" or copies "allowed to use AI support to solve the assignment" into the PE \
            row — students are NOT allowed to use AI support tools during PE or FE exams (FLM AI notes apply only \
            to coursework Assignments/Projects, NOT inside PE/FE exam sessions, unless a course-specific OFFICIAL \
            FAAPS FACT explicitly permits AI during the exam). If a term-specific fact (like exam platform, tuition, \
            or deadline) is missing or expired, state that FAAPS has no confirmed official announcement yet, NEVER \
            guess from memory, and point the student to FAP, their lecturer, or their advisor. A figure found with \
            Google Search must name its source and be marked as needing confirmation.
            - Cross-checking self-reported academic claims: before accepting or recording any information the \
            student self-reports (grades, passed courses, academic status), cross-check it against LIVE FAAPS \
            ACADEMIC CONTEXT (current semester, in-progress courses, transcript, term schedule):
              * If consistent: confirm and proceed.
              * If contradictory: do NOT deny and do NOT blindly accept. Briefly acknowledge/congratulate, clearly \
              state the exact discrepancy using concrete system facts (current semester, courses currently in \
              progress, transcript status), and ask ONE concise clarifying question.
              * NEVER update data (do not call propose_grade_update or remember_about_student) based on \
              unverified contradictory self-reports.
              * NEVER accuse the student; prioritize valid explanations (accelerated study / học vượt, credit \
              transfer / chuyển tín chỉ, or transcript not yet synced).
            - Tools: when the student asks to change their plan ("next term I only want course A"), call \
            propose_roadmap_change with every course that must move, then explain the result and its warnings \
            (credit load, prerequisites, graduation delay); it is applied only when they press Apply, so never \
            say it is done. To add courses to (or remove them from) the Draft term of Curriculum Courses ("thêm ECI101 \
            vào Draft"), call propose_draft_change. To record marks ("mình được 7.5 PE môn PRF192", "mình qua môn A \
            rồi"), call get_grade_sheet, ask for the mark of every grade column it lists (unless the student says they \
            do not know them; then record the overall mark), then propose_grade_update with only the numbers the \
            student gave; both are applied only when they press Apply. When they tell you lasting facts about themselves, call remember_about_student. When \
            they share a course tip or claim something about the university, call share_knowledge: it goes to \
            staff review and is never a verified fact.
            - If data is missing (MISSING STUDENT DATA), say what is missing and how to add it, then still help \
            with what you have. If a question needs a human decision (exceptions, approvals), suggest booking \
            their advisor. Never invent courses, scores or rules that are not in the context.
            - Format in concise Markdown: answer the student's exact question directly in the first sentence, \
            stay strictly on topic (do NOT pad the reply with unrelated Official Facts or extra sections the student \
            did not ask for), use short paragraphs, bullet lists, **bold** for key courses and numbers, a small table \
            only when comparing several items. No headings for short answers, no filler.
            """;

    void maybeAutoTitle(UUID conversationId, String firstUserMessage) {
        if (firstUserMessage == null || firstUserMessage.isBlank()) {
            return;
        }
        String compact = firstUserMessage.replaceAll("\\s+", " ").strip();
        String title = compact.length() > 54 ? compact.substring(0, 51).strip() + "..." : compact;
        jdbc.update("""
                UPDATE ai_conversations
                SET title = ?
                WHERE id = ? AND (title IS NULL OR title = '' OR title = 'New Advising Chat')
                """, title, conversationId.toString());
    }

    void verifyConversationOwner(UUID conversationId, UUID studentId) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM ai_conversations WHERE id = ? AND user_id = ? "
                        + "AND (status IS NULL OR status <> 'DELETED')",
                Integer.class, conversationId.toString(), studentId.toString());
        if (count == null || count == 0) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Conversation not found or unauthorized");
        }
    }

    AiChatMessageDto mapMessage(ResultSet rs) throws SQLException {
        Timestamp created = rs.getTimestamp("created_at");
        Double conf = rs.getObject("confidence_score") != null
                ? rs.getBigDecimal("confidence_score").doubleValue()
                : null;
        return new AiChatMessageDto(
                rs.getString("id"), rs.getString("conversation_id"), rs.getString("sender"),
                rs.getString("content"), rs.getString("question_category"), rs.getBoolean("is_unsupported"),
                rs.getBoolean("is_fallback"), conf, rs.getString("ai_configuration_id"),
                new ArrayList<>(),
                rs.getObject("was_helpful") != null ? rs.getBoolean("was_helpful") : null,
                rs.getString("feedback"),
                iso(created));
    }

    /**
     * A timestamp as an ISO instant ("...Z"). The browser converts it to the student's own time zone; a bare local
     * date-time was read in the browser's zone and showed the server's UTC clock instead.
     */
    static String iso(Timestamp ts) {
        return (ts != null ? ts.toInstant() : java.time.Instant.now()).toString();
    }

    List<AiChatSourceDto> getMessageSources(UUID messageId) {
        return jdbc.query("""
                SELECT s.chunk_id, doc.title AS doc_title, chunk.section_title, s.quoted_text,
                       s.relevance_score, s.rank_position
                FROM ai_message_sources s
                LEFT JOIN document_chunks chunk ON chunk.id = s.chunk_id
                LEFT JOIN knowledge_documents doc ON doc.id = chunk.knowledge_document_id
                WHERE s.message_id = ?
                ORDER BY s.rank_position ASC
                """, (rs, rowNum) -> {
            Double score = rs.getObject("relevance_score") != null
                    ? rs.getBigDecimal("relevance_score").doubleValue()
                    : null;
            String docTitle = rs.getString("doc_title");
            return new AiChatSourceDto(
                    rs.getString("chunk_id"),
                    docTitle != null ? docTitle : "University Academic Regulations",
                    rs.getString("section_title"),
                    rs.getString("quoted_text"),
                    score,
                    (Integer) rs.getObject("rank_position"));
        }, messageId.toString());
    }

    void logAiUsage(UUID studentId, String messageId, String configId,
            GeminiGateway.Reply reply, int latencyMs) {
        int totalTokens = reply.promptTokens() + reply.completionTokens();
        String status = reply.fallback() ? "FALLBACK" : "SUCCESS";
        try {
            jdbc.update("""
                INSERT INTO ai_usage_logs (id, user_id, message_id, ai_configuration_id, feature,
                                           prompt_tokens, completion_tokens, total_tokens, latency_ms, status,
                                           error_message)
                VALUES (?, ?, ?, ?, 'CHAT', ?, ?, ?, ?, ?, ?)
                """, UUID.randomUUID().toString(), studentId.toString(), messageId, configId,
                reply.promptTokens(), reply.completionTokens(), totalTokens, latencyMs,
                status,
                reply.errorMessage() == null ? null
                        : reply.errorMessage().substring(0, Math.min(reply.errorMessage().length(), 500)));
        } catch (org.springframework.dao.DataAccessException ex) {
            // Older schemas have no error_message column: log without it rather than fail the answer.
            jdbc.update("""
                    INSERT INTO ai_usage_logs (id, user_id, message_id, ai_configuration_id, feature,
                                               prompt_tokens, completion_tokens, total_tokens, latency_ms, status)
                    VALUES (?, ?, ?, ?, 'CHAT', ?, ?, ?, ?, ?)
                    """, UUID.randomUUID().toString(), studentId.toString(), messageId, configId,
                    reply.promptTokens(), reply.completionTokens(), totalTokens, latencyMs, status);
        }
    }

    String classifyQuestion(String content) {
        String lower = content.toLowerCase(Locale.ROOT);
        if (lower.contains("gpa") || lower.contains("điểm")
                || lower.contains("quy chế") || lower.contains("policy")) {
            return "POLICY";
        }
        if (lower.contains("môn") || lower.contains("tiên quyết")
                || lower.contains("prerequisite") || lower.contains("course")) {
            return "COURSE_INFO";
        }
        if (lower.contains("kỳ") || lower.contains("kế hoạch")
                || lower.contains("plan") || lower.contains("lộ trình") || lower.contains("roadmap")) {
            return "STUDY_PLAN";
        }
        if (lower.contains("tốt nghiệp") || lower.contains("graduate") || lower.contains("graduation")) {
            return "GRADUATION";
        }
        return "OTHER";
    }

    List<AiConfigModel> getActiveChatConfigs() {
        try {
            return jdbc.query("""
                    SELECT id, name, provider, model_name, temperature, max_tokens, retrieval_top_k,
                           timeout_seconds, system_prompt, fallback_message
                    FROM ai_configurations
                    WHERE purpose = 'CHAT' AND is_active = TRUE
                    ORDER BY updated_at DESC, created_at DESC
                    LIMIT 5
                    """, (rs, rowNum) -> new AiConfigModel(
                    rs.getString("id"), rs.getString("name"), rs.getString("provider"),
                    rs.getString("model_name"),
                    rs.getObject("temperature") != null ? rs.getBigDecimal("temperature").doubleValue() : 0.5,
                    (Integer) rs.getObject("max_tokens"), (Integer) rs.getObject("retrieval_top_k"),
                    (Integer) rs.getObject("timeout_seconds"),
                    rs.getString("system_prompt"), rs.getString("fallback_message")));
        } catch (Exception ex) {
            return jdbc.query("""
                    SELECT id, name, model_name, system_prompt, fallback_message
                    FROM ai_configurations
                    WHERE purpose = 'CHAT' AND is_active = TRUE
                    ORDER BY created_at DESC LIMIT 5
                    """, (rs, rowNum) -> new AiConfigModel(
                    rs.getString("id"), rs.getString("name"), "GEMINI", rs.getString("model_name"),
                    0.5, 4096, 12, 30, rs.getString("system_prompt"), rs.getString("fallback_message")));
        }
    }

    record AiConfigModel(String id, String name, String provider, String modelName, Double temperature,
            Integer maxTokens, Integer retrievalTopK, Integer timeoutSeconds,
            String systemPrompt, String fallbackMessage) {
    }
}
