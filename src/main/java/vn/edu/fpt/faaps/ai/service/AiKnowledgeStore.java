package vn.edu.fpt.faaps.ai.service;

import java.sql.Date;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import vn.edu.fpt.faaps.ai.dto.AiKnowledgeDtos.KnowledgeCandidateDto;
import vn.edu.fpt.faaps.ai.dto.AiKnowledgeDtos.OfficialFactDto;
import vn.edu.fpt.faaps.ai.dto.AiKnowledgeDtos.ReviewCandidateDto;
import vn.edu.fpt.faaps.ai.dto.AiKnowledgeDtos.SaveOfficialFactDto;

/**
 * What the AI advisor knows beyond the student's records, in three trust levels:
 * <ol>
 *   <li><b>Official facts</b> verified by staff (tuition, deadlines, rules, approved course tips). The only source
 *       the advisor may quote numbers from.</li>
 *   <li><b>Candidates</b>: tips and claims students shared. Never shown to other students; staff see how many
 *       distinct students said something on the topic and approve (it becomes an official fact) or reject it.</li>
 *   <li><b>Student memories</b>: what one student told the advisor about themselves, used only for that student.</li>
 * </ol>
 */
@Component
public class AiKnowledgeStore {

    static final Set<String> CATEGORIES = Set.of("TUITION", "DEADLINE", "REGULATION", "SCHEDULE", "COURSE_TIP",
            "OTHER");
    static final Set<String> CANDIDATE_KINDS = Set.of("COURSE_TIP", "FACT_CLAIM");
    private static final int MAX_MEMORIES = 40;

    private final JdbcTemplate jdbc;
    private volatile boolean ready;

    public AiKnowledgeStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        try {
            ensureTables();
        } catch (Exception ignored) {
            // Retried on first use.
        }
    }

    // ---- Official facts ---------------------------------------------------------------------------------------

    public List<OfficialFactDto> listFacts() {
        ensureTables();
        LocalDate today = LocalDate.now(AiStudentJourneyContext.CAMPUS_ZONE);
        return jdbc.query("""
                SELECT id, category, title, content, course_code, source_url, effective_from, valid_until,
                       is_active, updated_at
                FROM ai_official_facts ORDER BY category, title
                """, (rs, rowNum) -> {
            Date until = rs.getDate("valid_until");
            Date from = rs.getDate("effective_from");
            Timestamp updated = rs.getTimestamp("updated_at");
            return new OfficialFactDto(rs.getString("id"), rs.getString("category"), rs.getString("title"),
                    rs.getString("content"), rs.getString("course_code"), rs.getString("source_url"),
                    from == null ? null : from.toLocalDate(), until == null ? null : until.toLocalDate(),
                    rs.getBoolean("is_active"), until != null && until.toLocalDate().isBefore(today),
                    StudentAiChatSupport.iso(updated));
        });
    }

    public OfficialFactDto saveFact(String id, SaveOfficialFactDto dto, UUID actorId) {
        ensureTables();
        String category = normalizeCategory(dto.category());
        if (dto.validUntil() != null && dto.effectiveFrom() != null && dto.validUntil().isBefore(dto.effectiveFrom())) {
            throw new IllegalArgumentException("Valid until must be after the effective date.");
        }
        String sourceUrl = blankToNull(dto.sourceUrl());
        if (sourceUrl != null && !AiCourseResources.isWebLink(sourceUrl)) {
            throw new IllegalArgumentException("The source must be an http(s) link.");
        }
        String courseCode = blankToNull(dto.courseCode());
        Object[] values = {category, dto.title().strip(), dto.content().strip(),
                courseCode == null ? null : courseCode.toUpperCase(Locale.ROOT), sourceUrl,
                dto.effectiveFrom() == null ? null : Date.valueOf(dto.effectiveFrom()),
                dto.validUntil() == null ? null : Date.valueOf(dto.validUntil()),
                dto.isActive() == null || dto.isActive(), actorId == null ? null : actorId.toString()};
        String factId = id;
        if (factId == null) {
            factId = UUID.randomUUID().toString();
            jdbc.update("""
                    INSERT INTO ai_official_facts (category, title, content, course_code, source_url, effective_from,
                                                   valid_until, is_active, updated_by_user_id, id)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """, append(values, factId));
        } else {
            int rows = jdbc.update("""
                    UPDATE ai_official_facts SET category = ?, title = ?, content = ?, course_code = ?, source_url = ?,
                           effective_from = ?, valid_until = ?, is_active = ?, updated_by_user_id = ?,
                           updated_at = CURRENT_TIMESTAMP
                    WHERE id = ?
                    """, append(values, factId));
            if (rows == 0) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Fact not found");
            }
        }
        String saved = factId;
        return listFacts().stream().filter(f -> f.id().equals(saved)).findFirst().orElseThrow();
    }

    @Transactional
    public List<OfficialFactDto> saveFactsBatch(List<SaveOfficialFactDto> items, UUID actorId) {
        ensureTables();
        List<OfficialFactDto> saved = new ArrayList<>(items.size());
        for (SaveOfficialFactDto dto : items) {
            saved.add(saveFact(null, dto, actorId));
        }
        return saved;
    }

    public void deleteFact(String id) {
        ensureTables();
        if (jdbc.update("DELETE FROM ai_official_facts WHERE id = ?", id) == 0) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Fact not found");
        }
    }

    // ---- Candidates shared by students ----------------------------------------------------------------------

    public List<KnowledgeCandidateDto> listCandidates(String status) {
        ensureTables();
        String wanted = status == null || status.isBlank() ? "PENDING" : status.strip().toUpperCase(Locale.ROOT);
        Map<String, Integer> studentsByTopic = new HashMap<>();
        jdbc.query("""
                SELECT kind, COALESCE(course_code, '') AS course_code, COUNT(DISTINCT student_id) AS students
                FROM ai_knowledge_candidates GROUP BY kind, COALESCE(course_code, '')
                """, rs -> {
            studentsByTopic.put(rs.getString("kind") + "|" + rs.getString("course_code"), rs.getInt("students"));
        });
        return jdbc.query("""
                SELECT id, kind, course_code, claim, status, created_at FROM ai_knowledge_candidates
                WHERE status = ? ORDER BY created_at DESC LIMIT 200
                """, (rs, rowNum) -> new KnowledgeCandidateDto(rs.getString("id"), rs.getString("kind"),
                rs.getString("course_code"), rs.getString("claim"),
                studentsByTopic.getOrDefault(rs.getString("kind") + "|"
                        + (rs.getString("course_code") == null ? "" : rs.getString("course_code")), 1),
                rs.getString("status"), StudentAiChatSupport.iso(rs.getTimestamp("created_at"))), wanted);
    }

    /** Approve (it becomes an official fact, optionally reworded) or reject a student's claim. */
    public OfficialFactDto reviewCandidate(String id, ReviewCandidateDto review, UUID actorId) {
        ensureTables();
        List<String[]> rows = jdbc.query(
                "SELECT kind, course_code, claim FROM ai_knowledge_candidates WHERE id = ? AND status = 'PENDING'",
                (rs, rowNum) -> new String[] {rs.getString("kind"), rs.getString("course_code"), rs.getString("claim")},
                id);
        if (rows.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Pending claim not found");
        }
        String action = review.action() == null ? "" : review.action().strip().toUpperCase(Locale.ROOT);
        if ("REJECT".equals(action)) {
            jdbc.update("UPDATE ai_knowledge_candidates SET status = 'REJECTED', reviewed_by_user_id = ?, "
                    + "reviewed_at = CURRENT_TIMESTAMP WHERE id = ?", actorId == null ? null : actorId.toString(), id);
            return null;
        }
        if (!"APPROVE".equals(action)) {
            throw new IllegalArgumentException("Action must be APPROVE or REJECT.");
        }
        String[] c = rows.get(0);
        String category = blankToNull(review.category()) != null ? review.category()
                : ("COURSE_TIP".equals(c[0]) ? "COURSE_TIP" : "OTHER");
        String title = blankToNull(review.title()) != null ? review.title()
                : (c[1] != null ? c[1] + " - " : "") + ("COURSE_TIP".equals(c[0]) ? "Student tip" : "Student report");
        String content = blankToNull(review.content()) != null ? review.content() : c[2];
        OfficialFactDto fact = saveFact(null, new SaveOfficialFactDto(category, title, content, c[1],
                review.sourceUrl(), null, review.validUntil(), true), actorId);
        jdbc.update("UPDATE ai_knowledge_candidates SET status = 'APPROVED', fact_id = ?, reviewed_by_user_id = ?, "
                + "reviewed_at = CURRENT_TIMESTAMP WHERE id = ?", fact.id(), actorId == null ? null : actorId.toString(), id);
        return fact;
    }

    /** Queued for staff review; the same student repeating the same claim is stored once. */
    void addCandidate(UUID studentId, String kind, String courseCode, String claim, UUID conversationId) {
        ensureTables();
        String k = kind == null ? "" : kind.strip().toUpperCase(Locale.ROOT);
        String text = claim == null ? "" : claim.strip();
        if (!CANDIDATE_KINDS.contains(k) || text.length() < 8) {
            throw new IllegalArgumentException("Unsupported knowledge kind or empty claim");
        }
        String code = blankToNull(courseCode) == null ? null : courseCode.strip().toUpperCase(Locale.ROOT);
        Integer dup = jdbc.queryForObject("""
                SELECT COUNT(*) FROM ai_knowledge_candidates WHERE student_id = ? AND kind = ? AND claim = ?
                """, Integer.class, studentId.toString(), k, clip(text, 1000));
        if (dup != null && dup > 0) {
            return;
        }
        jdbc.update("""
                INSERT INTO ai_knowledge_candidates (id, student_id, kind, course_code, claim, conversation_id, status)
                VALUES (?, ?, ?, ?, ?, ?, 'PENDING')
                """, UUID.randomUUID().toString(), studentId.toString(), k, code, clip(text, 1000),
                conversationId == null ? null : conversationId.toString());
    }

    // ---- Student memories -------------------------------------------------------------------------------------

    void remember(UUID studentId, String fact) {
        ensureTables();
        String text = fact == null ? "" : fact.strip();
        if (text.length() < 4) {
            return;
        }
        Integer dup = jdbc.queryForObject("SELECT COUNT(*) FROM ai_student_memories WHERE student_id = ? AND fact = ?",
                Integer.class, studentId.toString(), clip(text, 500));
        if (dup != null && dup > 0) {
            return;
        }
        jdbc.update("INSERT INTO ai_student_memories (id, student_id, fact, created_at) VALUES (?, ?, ?, ?)",
                UUID.randomUUID().toString(), studentId.toString(), clip(text, 500),
                Timestamp.valueOf(java.time.LocalDateTime.now().withNano(0)));
        List<String> old = jdbc.query("""
                SELECT id FROM ai_student_memories WHERE student_id = ? ORDER BY created_at DESC, id DESC
                """, (rs, rowNum) -> rs.getString(1), studentId.toString());
        for (String stale : old.subList(Math.min(old.size(), MAX_MEMORIES), old.size())) {
            jdbc.update("DELETE FROM ai_student_memories WHERE id = ?", stale);
        }
    }

    // ---- Context for the model --------------------------------------------------------------------------------

    /** Official facts (general ones and those of the given courses), outdated ones by title, and the memories. */
    void appendContext(StringBuilder sb, UUID studentId, Collection<String> courseCodes) {
        try {
            ensureTables();
            LocalDate today = LocalDate.now(AiStudentJourneyContext.CAMPUS_ZONE);
            List<String> current = new ArrayList<>();
            List<String> outdated = new ArrayList<>();
            Set<String> codes = new java.util.HashSet<>();
            courseCodes.forEach(code -> codes.add(code.toUpperCase(Locale.ROOT)));
            for (OfficialFactDto f : listFacts()) {
                if (!f.isActive() || (f.courseCode() != null && !codes.contains(f.courseCode()))
                        || (f.effectiveFrom() != null && f.effectiveFrom().isAfter(today.plusMonths(6)))) {
                    continue;
                }
                if (f.expired()) {
                    outdated.add(f.title() + " (expired " + f.validUntil() + ")");
                    continue;
                }
                if (current.size() >= 40) {
                    continue;
                }
                current.add("- [" + f.category() + (f.courseCode() != null ? " " + f.courseCode() : "") + "] "
                        + f.title() + ": " + AiStudentJourneyContext.clip(f.content(), 600)
                        + " (" + (f.sourceUrl() != null ? "source " + f.sourceUrl() + "; " : "")
                        + (f.effectiveFrom() != null ? "from " + f.effectiveFrom() + "; " : "")
                        + (f.validUntil() != null ? "valid until " + f.validUntil() + "; " : "")
                        + "updated " + f.updatedAt().substring(0, 10) + ")");
            }
            sb.append("OFFICIAL FAAPS FACTS (verified by staff; authoritative for tuition, fees, deadlines, ")
                    .append("schedules, term-specific exam platforms/software like EOS/PEA/SVA, and regulations; ")
                    .append("for course-specific assessment structure, tools, and AI/material policies also check ")
                    .append("Referenced Courses FLM Syllabus Details above; ONLY cite facts that directly answer the ")
                    .append("student's exact question — NEVER volunteer unrelated facts; when term-specific data ")
                    .append("like exam platform/tuition/deadlines is missing from both syllabus and facts below, say ")
                    .append("FAAPS has no confirmed official announcement yet and never guess from memory):\n");
            sb.append(current.isEmpty() ? "- none recorded yet\n" : String.join("\n", current) + "\n");
            if (!outdated.isEmpty()) {
                sb.append("OUTDATED FACTS (expired, never quote their figures): ")
                        .append(String.join("; ", outdated)).append('\n');
            }
            List<String> memories = jdbc.query("""
                    SELECT fact FROM ai_student_memories WHERE student_id = ? ORDER BY created_at DESC LIMIT 25
                    """, (rs, rowNum) -> "- " + rs.getString(1), studentId.toString());
            if (!memories.isEmpty()) {
                sb.append("WHAT THIS STUDENT TOLD YOU EARLIER (their own words, about themselves):\n")
                        .append(String.join("\n", memories)).append('\n');
            }
        } catch (Exception ignored) {
            // Optional context.
        }
    }

    private void ensureTables() {
        if (ready) {
            return;
        }
        synchronized (this) {
            if (ready) {
                return;
            }
            jdbc.execute("""
                    CREATE TABLE IF NOT EXISTS ai_official_facts (
                        id CHAR(36) PRIMARY KEY,
                        category VARCHAR(30) NOT NULL,
                        title VARCHAR(200) NOT NULL,
                        content TEXT NOT NULL,
                        course_code VARCHAR(20) NULL,
                        source_url VARCHAR(1000) NULL,
                        effective_from DATE NULL,
                        valid_until DATE NULL,
                        is_active BOOLEAN NOT NULL DEFAULT TRUE,
                        updated_by_user_id CHAR(36) NULL,
                        created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
                        updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
                    )
                    """);
            jdbc.execute("""
                    CREATE TABLE IF NOT EXISTS ai_knowledge_candidates (
                        id CHAR(36) PRIMARY KEY,
                        student_id CHAR(36) NOT NULL,
                        kind VARCHAR(20) NOT NULL,
                        course_code VARCHAR(20) NULL,
                        claim VARCHAR(1000) NOT NULL,
                        conversation_id CHAR(36) NULL,
                        status VARCHAR(20) NOT NULL DEFAULT 'PENDING',
                        fact_id CHAR(36) NULL,
                        reviewed_by_user_id CHAR(36) NULL,
                        reviewed_at TIMESTAMP NULL,
                        created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
                    )
                    """);
            jdbc.execute("""
                    CREATE TABLE IF NOT EXISTS ai_student_memories (
                        id CHAR(36) PRIMARY KEY,
                        student_id CHAR(36) NOT NULL,
                        fact VARCHAR(500) NOT NULL,
                        created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
                    )
                    """);
            ready = true;
        }
    }

    private static String normalizeCategory(String category) {
        String c = category == null ? "" : category.strip().toUpperCase(Locale.ROOT);
        if (!CATEGORIES.contains(c)) {
            throw new IllegalArgumentException("Unknown category: " + category);
        }
        return c;
    }

    private static Object[] append(Object[] values, Object last) {
        Object[] out = java.util.Arrays.copyOf(values, values.length + 1);
        out[values.length] = last;
        return out;
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.strip();
    }

    private static String clip(String s, int max) {
        return s.length() > max ? s.substring(0, max) : s;
    }
}
