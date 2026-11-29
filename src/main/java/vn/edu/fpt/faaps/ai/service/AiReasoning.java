package vn.edu.fpt.faaps.ai.service;

import java.util.Locale;
import java.util.regex.Pattern;

/**
 * How much each AI feature lets the model think before answering. Thinking models spend most of their time there
 * (a 15-course roadmap: 56 s with the default, 6.5 s at "low"), so each feature gets only what it needs:
 *
 * <ul>
 *   <li>planner (roadmap arrangement): low. Its result is checked and repaired by rules afterwards.</li>
 *   <li>study guides: medium. The content is what the student reads, so it gets more care.</li>
 *   <li>chat: low, and medium for analysis questions (analyse, evaluate, compare, why ...).</li>
 * </ul>
 *
 * <p>Each level can be changed without a code change with an environment variable:
 * {@code FAAPS_AI_REASONING_PLANNER}, {@code _GUIDES}, {@code _CHAT}, {@code _ANALYSIS} = none | low | medium | high,
 * or {@code default} to leave the model's own setting.
 */
final class AiReasoning {
    static final String PLANNER = level("PLANNER", "low");
    static final String GUIDES = level("GUIDES", "medium");
    static final String CHAT = level("CHAT", "low");
    static final String ANALYSIS = level("ANALYSIS", "medium");

    /** A question that asks the advisor to reason about the student's record rather than to look something up. */
    private static final Pattern ANALYSIS_QUESTION = Pattern.compile(
            "phân tích|đánh giá|so sánh|tại sao|vì sao|nguyên nhân|điểm yếu|điểm mạnh|cải thiện|nên chọn|"
                    + "analy[sz]|evaluat|assess|compare|comparison|why|weakness|strength|improve|should i choose",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);

    private AiReasoning() {}

    /** The effort for a chat answer to {@code question}. */
    static String forChat(String question) {
        return question != null && ANALYSIS_QUESTION.matcher(question).find() ? ANALYSIS : CHAT;
    }

    private static String level(String feature, String fallback) {
        String v = System.getenv("FAAPS_AI_REASONING_" + feature);
        if (v == null || v.isBlank()) return fallback;
        String e = v.strip().toLowerCase(Locale.ROOT);
        return switch (e) {
            case "none", "low", "medium", "high" -> e;
            case "default" -> null;
            default -> fallback;
        };
    }
}
