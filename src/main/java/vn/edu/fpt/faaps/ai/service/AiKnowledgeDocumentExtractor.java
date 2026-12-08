package vn.edu.fpt.faaps.ai.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.multipart.MultipartFile;
import vn.edu.fpt.faaps.ai.dto.AiKnowledgeDtos.ExtractedFactsPreviewDto;
import vn.edu.fpt.faaps.ai.dto.AiKnowledgeDtos.SaveOfficialFactDto;

/**
 * Extracts structured Official Facts from an uploaded university announcement (PDF or image, e.g. FAP exam platform
 * lists, PE/FE rules, tuition schedules, academic deadlines) using Gemini multimodal vision.
 *
 * <p>Returned items are only a preview: nothing is persisted until an Admin reviews, optionally edits, and approves
 * them via {@code POST /api/admin/ai-knowledge/facts/batch}.
 */
@Component
public class AiKnowledgeDocumentExtractor {

    static final long MAX_BYTES = 10L * 1024 * 1024; // 10 MB
    static final int MAX_FACTS = 100;

    private static final String EXTRACTION_PROMPT = """
            You are extracting structured official university facts from an FPT University (FPTU / FAP) announcement \
            document (PDF or image) for the FAAPS academic advising knowledge base.

            Return ONLY a valid JSON array (no markdown fences, no commentary) where each element has:
            {
              "category": "REGULATION" | "SCHEDULE" | "DEADLINE" | "TUITION" | "COURSE_TIP" | "OTHER",
              "courseCode": "uppercase course code like MMA301 or SWT301, or null if the fact applies generally",
              "title": "concise factual title (<= 180 chars)",
              "content": "clear, self-contained factual statement preserving exact exam platform (e.g. PEA, EOS, \
            ExamClient, Offline/Lab), allowed materials/AI rules, dates, or figures from the document (<= 1800 chars)",
              "effectiveFrom": "YYYY-MM-DD or null if not stated",
              "validUntil": "YYYY-MM-DD or null if not stated"
            }

            Rules:
            1. If the document contains a table mapping courses to exam platforms (PE/FE), exam tools, allowed \
            materials, or AI usage policies, create ONE fact per course row with its exact courseCode so the advisor \
            can look up each course accurately.
            2. Also extract any general rules (e.g. "EOS is only used for multiple-choice FE exams", general exam \
            room rules, deadlines) as separate facts with courseCode = null.
            3. Copy facts faithfully from the document; NEVER invent platforms, rules, or dates not present in the \
            file. Preserve the document's language (Vietnamese or English).
            4. If the document has no extractable official facts, return [].
            """;

    private final GeminiVisionClient vision;
    private final JdbcTemplate jdbc;
    private final AiSecretStore secretStore;
    private final ObjectMapper json;

    @Autowired
    public AiKnowledgeDocumentExtractor(GeminiVisionClient vision, JdbcTemplate jdbc, AiSecretStore secretStore) {
        this(vision, jdbc, secretStore, new ObjectMapper());
    }

    AiKnowledgeDocumentExtractor(GeminiVisionClient vision, JdbcTemplate jdbc, AiSecretStore secretStore,
            ObjectMapper json) {
        this.vision = vision;
        this.jdbc = jdbc;
        this.secretStore = secretStore;
        this.json = json;
    }

    public ExtractedFactsPreviewDto extract(MultipartFile file, String sourceUrl, LocalDate defaultEffectiveFrom,
            LocalDate defaultValidUntil, String defaultCategory) {
        if (file == null || file.isEmpty()) {
            throw new IllegalArgumentException("Please choose a PDF or image file to extract.");
        }
        if (file.getSize() > MAX_BYTES) {
            throw new IllegalArgumentException("File exceeds the 10 MB limit.");
        }
        String fileName = file.getOriginalFilename() == null ? "announcement" : file.getOriginalFilename().strip();
        String mimeType = resolveMimeType(file.getContentType(), fileName);
        String cleanSource = normalizeSourceUrl(sourceUrl);
        if (defaultEffectiveFrom != null && defaultValidUntil != null && defaultValidUntil.isBefore(defaultEffectiveFrom)) {
            throw new IllegalArgumentException("Valid until must be after the effective date.");
        }
        byte[] bytes;
        try {
            bytes = file.getBytes();
        } catch (IOException ex) {
            throw new IllegalArgumentException("Could not read the uploaded file.");
        }

        ModelAndKey mk = resolveGeminiModelAndKey();
        String raw = vision.extractText(mk.apiKey(), mk.model(), EXTRACTION_PROMPT, bytes, mimeType);
        return parseExtractedJson(fileName, raw, cleanSource, defaultEffectiveFrom, defaultValidUntil, defaultCategory);
    }

    ExtractedFactsPreviewDto parseExtractedJson(String fileName, String raw, String sourceUrl,
            LocalDate defaultEffectiveFrom, LocalDate defaultValidUntil, String defaultCategory) {
        List<String> warnings = new ArrayList<>();
        String fallbackCat = normalizeCategoryOrDefault(defaultCategory, "REGULATION");
        String cleaned = stripCodeFences(raw);
        JsonNode root;
        try {
            root = json.readTree(cleaned);
        } catch (Exception firstEx) {
            String slice = extractJsonArraySlice(cleaned);
            if (slice == null) {
                throw new IllegalStateException("AI returned an unreadable response while extracting facts.");
            }
            try {
                root = json.readTree(slice);
            } catch (Exception secondEx) {
                throw new IllegalStateException("AI returned invalid JSON while extracting facts.");
            }
        }
        JsonNode array = root.isArray() ? root : (root.has("facts") && root.path("facts").isArray() ? root.path("facts") : null);
        if (array == null) {
            throw new IllegalStateException("AI response did not contain a list of facts.");
        }

        List<SaveOfficialFactDto> facts = new ArrayList<>();
        Set<String> seenKeys = new LinkedHashSet<>();
        int skipped = 0;
        for (JsonNode item : array) {
            if (!item.isObject()) {
                skipped++;
                continue;
            }
            String title = clip(text(item, "title"), 200);
            String content = clip(text(item, "content"), 2000);
            if (title.isBlank() || content.isBlank()) {
                skipped++;
                continue;
            }
            String category = normalizeCategoryOrDefault(text(item, "category"), fallbackCat);
            String courseCode = normalizeCourseCode(text(item, "courseCode"));
            LocalDate effectiveFrom = parseDateOrDefault(text(item, "effectiveFrom"), defaultEffectiveFrom);
            LocalDate validUntil = parseDateOrDefault(text(item, "validUntil"), defaultValidUntil);
            if (effectiveFrom != null && validUntil != null && validUntil.isBefore(effectiveFrom)) {
                validUntil = null;
                warnings.add("Cleared invalid validUntil date on \"" + title + "\".");
            }
            String dedupeKey = (courseCode == null ? "" : courseCode) + "|" + title.toLowerCase(Locale.ROOT);
            if (!seenKeys.add(dedupeKey)) {
                continue;
            }
            if (facts.size() >= MAX_FACTS) {
                warnings.add("Truncated to the first " + MAX_FACTS + " facts. Split larger documents if needed.");
                break;
            }
            facts.add(new SaveOfficialFactDto(category, title, content, courseCode, sourceUrl,
                    effectiveFrom, validUntil, Boolean.TRUE));
        }
        if (skipped > 0) {
            warnings.add("Skipped " + skipped + " incomplete row(s) returned by AI.");
        }
        if (facts.isEmpty()) {
            warnings.add("No official facts could be extracted from this file.");
        }
        return new ExtractedFactsPreviewDto(fileName, facts, warnings);
    }

    static String resolveMimeType(String contentType, String fileName) {
        String lowerName = fileName == null ? "" : fileName.toLowerCase(Locale.ROOT);
        String ct = contentType == null ? "" : contentType.toLowerCase(Locale.ROOT);
        if (ct.contains("pdf") || lowerName.endsWith(".pdf")) return "application/pdf";
        if (ct.contains("png") || lowerName.endsWith(".png")) return "image/png";
        if (ct.contains("jpeg") || ct.contains("jpg") || lowerName.endsWith(".jpg") || lowerName.endsWith(".jpeg")) {
            return "image/jpeg";
        }
        if (ct.contains("webp") || lowerName.endsWith(".webp")) return "image/webp";
        throw new IllegalArgumentException("Only PDF, PNG, JPG, or WEBP files are supported.");
    }

    private ModelAndKey resolveGeminiModelAndKey() {
        if (vision.isConfigured()) {
            return new ModelAndKey(null, null);
        }
        if (jdbc != null && secretStore != null) {
            try {
                List<String[]> rows = jdbc.query("""
                        SELECT id, model_name FROM ai_configurations
                        WHERE is_active = TRUE AND UPPER(COALESCE(provider, 'GEMINI')) = 'GEMINI'
                          AND purpose IN ('OCR', 'CHAT')
                        ORDER BY CASE WHEN purpose = 'OCR' THEN 0 ELSE 1 END, updated_at DESC
                        LIMIT 3
                        """, (rs, n) -> new String[] {rs.getString("id"), rs.getString("model_name")});
                for (String[] row : rows) {
                    String rawKey = secretStore.findRawKey(row[0]);
                    if (rawKey != null && !rawKey.isBlank()) {
                        return new ModelAndKey(rawKey, row[1]);
                    }
                }
            } catch (Exception ignored) {
                // Fall through to GeminiVisionClient's standard error message.
            }
        }
        return new ModelAndKey(null, null);
    }

    private static String normalizeSourceUrl(String sourceUrl) {
        if (sourceUrl == null || sourceUrl.isBlank()) return null;
        String clean = sourceUrl.strip();
        if (!AiCourseResources.isWebLink(clean)) {
            throw new IllegalArgumentException("The source URL must start with http:// or https://.");
        }
        return clip(clean, 1000);
    }

    private static String normalizeCategoryOrDefault(String raw, String fallback) {
        if (raw != null && !raw.isBlank()) {
            String upper = raw.strip().toUpperCase(Locale.ROOT).replace(' ', '_').replace('-', '_');
            if (AiKnowledgeStore.CATEGORIES.contains(upper)) {
                return upper;
            }
        }
        return AiKnowledgeStore.CATEGORIES.contains(fallback) ? fallback : "REGULATION";
    }

    private static String normalizeCourseCode(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String clean = raw.strip().toUpperCase(Locale.ROOT);
        if (clean.equals("NULL") || clean.equals("NONE") || clean.equals("ALL") || clean.equals("GENERAL")
                || clean.equals("-")) {
            return null;
        }
        return clip(clean, 20);
    }

    private static LocalDate parseDateOrDefault(String raw, LocalDate fallback) {
        if (raw == null || raw.isBlank() || "null".equalsIgnoreCase(raw.strip())) {
            return fallback;
        }
        try {
            return LocalDate.parse(raw.strip());
        } catch (DateTimeParseException ex) {
            return fallback;
        }
    }

    private static String stripCodeFences(String raw) {
        if (raw == null) return "";
        String s = raw.strip();
        if (s.startsWith("```")) {
            int firstNewline = s.indexOf('\n');
            if (firstNewline >= 0) {
                s = s.substring(firstNewline + 1);
            }
            if (s.endsWith("```")) {
                s = s.substring(0, s.length() - 3);
            }
        }
        return s.strip();
    }

    private static String extractJsonArraySlice(String s) {
        int start = s.indexOf('[');
        int end = s.lastIndexOf(']');
        if (start >= 0 && end > start) {
            return s.substring(start, end + 1);
        }
        return null;
    }

    private static String text(JsonNode node, String field) {
        JsonNode child = node.path(field);
        return child.isMissingNode() || child.isNull() ? "" : child.asText("").strip();
    }

    private static String clip(String s, int max) {
        if (s == null) return "";
        String clean = s.strip();
        return clean.length() <= max ? clean : clean.substring(0, max);
    }

    private record ModelAndKey(String apiKey, String model) {}
}
