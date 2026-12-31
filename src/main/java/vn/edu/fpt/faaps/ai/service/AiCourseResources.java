package vn.edu.fpt.faaps.ai.service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.JdbcTemplate;
import vn.edu.fpt.faaps.ai.dto.StudentAiDtos.AiChatAttachmentDto;

/**
 * Finds real study resources for the courses a student asks about (FLM syllabus, resources in their own learning
 * plan, uploaded documents with a link, FAAPS pages), hands them to the model as the only links it may cite, and
 * stores them as attachments of the answer so the chat shows them as cards.
 */
final class AiCourseResources {

    static final String SYLLABUS = "SYLLABUS";
    static final String LEARNING_PLAN = "LEARNING_PLAN";
    static final String DOCUMENT = "DOCUMENT";
    static final String PAGE = "PAGE";
    static final String WEB = "WEB";
    static final String SEARCH = "SEARCH";

    private static final Pattern COURSE_CODE_RE = Pattern.compile("\\b([A-Za-z]{2,4}\\d{2,3}[a-zA-Z]?)\\b");
    private static final Pattern RESOURCE_WORDS = Pattern.compile(
            "tài liệu|tai lieu|giáo trình|giao trinh|syllabus|đề cương|de cuong|link|tham khảo|tham khao|học liệu|"
                    + "nguồn|nguon|học ở đâu|hoc o dau|kênh học|kenh hoc|youtube|tutorial|"
                    + "resource|material|document|slide|ebook|sách|sach|bài giảng|khóa học online",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    private static final int MAX_COURSES = 4;
    private static final int MAX_ATTACHMENTS = 12;

    private final JdbcTemplate jdbc;
    private volatile boolean tableReady;

    AiCourseResources(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        try {
            // Created up front: DDL inside the chat transaction would commit it early on MySQL.
            ensureTable();
        } catch (Exception ignored) {
            // Retried lazily on first use.
        }
    }

    /**
     * Resources for the course codes in the question. When the student asks for materials without naming a course,
     * the courses they are studying now are used instead.
     */
    List<AiChatAttachmentDto> find(UUID studentId, String question) {
        if (question == null || question.isBlank()) {
            return List.of();
        }
        Map<String, String[]> courses = coursesIn(question);
        boolean asksForResources = RESOURCE_WORDS.matcher(question).find();
        if (courses.isEmpty() && asksForResources) {
            courses = inProgressCourses(studentId);
        }
        if (courses.isEmpty()) {
            return List.of();
        }
        List<AiChatAttachmentDto> out = new ArrayList<>();
        for (Map.Entry<String, String[]> course : courses.entrySet()) {
            String code = course.getKey();
            String id = course.getValue()[0];
            String name = course.getValue()[1];
            String link = course.getValue()[2];
            if (isWebLink(link)) {
                out.add(new AiChatAttachmentDto(SYLLABUS, code + " - " + name + " (FLM syllabus)", link.strip(),
                        "Official FPTU syllabus: learning outcomes, materials, schedule and assessment.", code));
            }
            out.addAll(learningPlanResources(studentId, id, code));
            out.addAll(documents(code, name));
            if (asksForResources) {
                out.add(new AiChatAttachmentDto(PAGE, "Learning plan for " + code, "/student/learning-plan",
                        "Save these resources as tasks in your FAAPS learning plan.", code));
            }
        }
        return out.size() > MAX_ATTACHMENTS ? out.subList(0, MAX_ATTACHMENTS) : out;
    }

    /** True when the student asks for materials, so the answer may search the web for external ones. */
    static boolean asksForResources(String question) {
        return question != null && RESOURCE_WORDS.matcher(question).find();
    }

    /** External pages Google Search grounding found, then a Google search link for each query it ran. */
    static List<AiChatAttachmentDto> fromWeb(GeminiGateway.WebSources web) {
        List<AiChatAttachmentDto> out = new ArrayList<>();
        for (GeminiGateway.WebSource page : web.pages()) {
            out.add(new AiChatAttachmentDto(WEB, clip(page.title(), 255), page.url(), "Found with Google Search", null));
        }
        for (String query : web.queries()) {
            out.add(new AiChatAttachmentDto(SEARCH, "Search: " + clip(query, 200),
                    "https://www.google.com/search?q=" + java.net.URLEncoder.encode(query,
                            java.nio.charset.StandardCharsets.UTF_8), "Open this search on Google", null));
        }
        return out;
    }

    /** The block the model reads: the only links it may put in its answer. */
    static String toContext(List<AiChatAttachmentDto> resources) {
        if (resources.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder("FAAPS RESOURCES YOU CAN SHARE (verified links; cite them as Markdown ")
                .append("links when relevant, they are also shown to the student as attachments). Never invent or ")
                .append("guess URLs from memory: only include a link if it is in this verified list or came directly ")
                .append("from a live web search tool/plugin result in this turn:\n");
        for (AiChatAttachmentDto r : resources) {
            sb.append("- [").append(r.kind()).append("] ").append(r.title()).append(": ").append(r.url());
            if (r.description() != null && !r.description().isBlank()) {
                sb.append(" (").append(r.description()).append(')');
            }
            sb.append('\n');
        }
        return sb.toString();
    }

    void save(String messageId, List<AiChatAttachmentDto> attachments) {
        if (attachments.isEmpty()) {
            return;
        }
        try {
            ensureTable();
            int order = 0;
            for (AiChatAttachmentDto a : attachments) {
                jdbc.update("""
                        INSERT INTO ai_message_attachments (id, message_id, kind, title, url, description, course_code,
                                                            sort_order)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                        """, UUID.randomUUID().toString(), messageId, a.kind(), clip(a.title(), 255),
                        clip(a.url(), 1000), clip(a.description(), 500), a.courseCode(), order++);
            }
        } catch (Exception ignored) {
            // Attachments are a bonus: never fail the answer because of them.
        }
    }

    Map<String, List<AiChatAttachmentDto>> loadFor(String conversationId) {
        Map<String, List<AiChatAttachmentDto>> byMessage = new HashMap<>();
        try {
            ensureTable();
            jdbc.query("""
                    SELECT a.message_id, a.kind, a.title, a.url, a.description, a.course_code
                    FROM ai_message_attachments a JOIN ai_messages m ON m.id = a.message_id
                    WHERE m.conversation_id = ? ORDER BY a.message_id, a.sort_order
                    """, rs -> {
                byMessage.computeIfAbsent(rs.getString("message_id"), k -> new ArrayList<>())
                        .add(new AiChatAttachmentDto(rs.getString("kind"), rs.getString("title"), rs.getString("url"),
                                rs.getString("description"), rs.getString("course_code")));
            }, conversationId);
        } catch (Exception ignored) {
            // No attachments table yet: messages simply have none.
        }
        return byMessage;
    }

    private Map<String, String[]> coursesIn(String question) {
        Set<String> codes = new LinkedHashSet<>();
        Matcher matcher = COURSE_CODE_RE.matcher(question);
        while (matcher.find() && codes.size() < MAX_COURSES * 2) {
            codes.add(matcher.group(1).toUpperCase(Locale.ROOT));
        }
        Map<String, String[]> found = new LinkedHashMap<>();
        for (String code : codes) {
            if (found.size() >= MAX_COURSES) {
                break;
            }
            try {
                jdbc.query("SELECT id, code, name, material_link FROM courses WHERE UPPER(code) = ? LIMIT 1",
                        rs -> {
                            found.put(rs.getString("code").toUpperCase(Locale.ROOT), new String[] {
                                    rs.getString("id"), rs.getString("name"), rs.getString("material_link")});
                        }, code);
            } catch (Exception ignored) {
                // Unknown code or no material_link column.
            }
        }
        return found;
    }

    private Map<String, String[]> inProgressCourses(UUID studentId) {
        Map<String, String[]> found = new LinkedHashMap<>();
        try {
            jdbc.query("""
                    SELECT c.id, c.code, c.name, c.material_link FROM student_course_records r
                    JOIN courses c ON c.id = r.course_id
                    WHERE r.student_id = ? AND r.status = 'IN_PROGRESS' ORDER BY c.code
                    """, rs -> {
                if (found.size() < MAX_COURSES) {
                    found.put(rs.getString("code").toUpperCase(Locale.ROOT), new String[] {
                            rs.getString("id"), rs.getString("name"), rs.getString("material_link")});
                }
            }, studentId.toString());
        } catch (Exception ignored) {
            // Optional.
        }
        return found;
    }

    private List<AiChatAttachmentDto> learningPlanResources(UUID studentId, String courseId, String code) {
        try {
            return jdbc.query("""
                    SELECT t.title, t.resource_url, t.description FROM course_learning_tasks t
                    JOIN course_learning_plans p ON p.id = t.plan_id
                    WHERE p.student_id = ? AND p.course_id = ? AND t.resource_url IS NOT NULL
                    ORDER BY p.version DESC, t.sort_order LIMIT 4
                    """, (rs, rowNum) -> new AiChatAttachmentDto(LEARNING_PLAN, rs.getString("title"),
                    rs.getString("resource_url"), clip(rs.getString("description"), 160), code),
                    studentId.toString(), courseId).stream().filter(a -> isWebLink(a.url())).toList();
        } catch (Exception ignored) {
            return List.of();
        }
    }

    private List<AiChatAttachmentDto> documents(String code, String name) {
        try {
            return jdbc.query("""
                    SELECT title, file_path, description FROM knowledge_documents
                    WHERE (UPPER(title) LIKE ? OR UPPER(COALESCE(description, '')) LIKE ?)
                      AND (status IS NULL OR UPPER(status) NOT IN ('ARCHIVED', 'DELETED', 'INACTIVE'))
                    ORDER BY updated_at DESC LIMIT 3
                    """, (rs, rowNum) -> new AiChatAttachmentDto(DOCUMENT, rs.getString("title"),
                    rs.getString("file_path"), clip(rs.getString("description"), 160), code),
                    "%" + code + "%", "%" + code + "%").stream().filter(a -> isWebLink(a.url())).toList();
        } catch (Exception ignored) {
            return List.of();
        }
    }

    private void ensureTable() {
        if (tableReady) {
            return;
        }
        synchronized (this) {
            if (tableReady) {
                return;
            }
            jdbc.execute("""
                    CREATE TABLE IF NOT EXISTS ai_message_attachments (
                        id CHAR(36) PRIMARY KEY,
                        message_id CHAR(36) NOT NULL,
                        kind VARCHAR(30) NOT NULL,
                        title VARCHAR(255) NOT NULL,
                        url VARCHAR(1000) NOT NULL,
                        description VARCHAR(500) NULL,
                        course_code VARCHAR(20) NULL,
                        sort_order INT NOT NULL DEFAULT 0,
                        created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
                    )
                    """);
            tableReady = true;
        }
    }

    static boolean isWebLink(String url) {
        if (url == null) {
            return false;
        }
        String u = url.strip().toLowerCase(Locale.ROOT);
        return u.startsWith("https://") || u.startsWith("http://");
    }

    private static String clip(String value, int max) {
        if (value == null) {
            return null;
        }
        return value.length() > max ? value.substring(0, max) : value;
    }
}
