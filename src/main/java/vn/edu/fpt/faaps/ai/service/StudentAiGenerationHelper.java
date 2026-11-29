package vn.edu.fpt.faaps.ai.service;

import java.util.List;

/** Runs AI model generation across configured providers with fallback resolution. */
final class StudentAiGenerationHelper {

    private static final String DEFAULT_SYSTEM_PROMPT = StudentAiChatSupport.DEFAULT_ADVISOR_PROMPT;

    private final GeminiGateway gemini;
    private final AiSecretStore secretStore;

    StudentAiGenerationHelper(GeminiGateway gemini, AiSecretStore secretStore) {
        this.gemini = gemini;
        this.secretStore = secretStore;
    }

    GenerationOutcome generateWithFallback(List<StudentAiChatSupport.AiConfigModel> configs,
            String academicContext, List<GeminiGateway.Turn> history, String userContent) {
        return generateWithFallback(configs, academicContext, history, userContent, false);
    }

    GenerationOutcome generateWithFallback(List<StudentAiChatSupport.AiConfigModel> configs,
            String academicContext, List<GeminiGateway.Turn> history, String userContent, boolean webSearch) {
        return generateWithFallback(configs, academicContext, history, userContent, webSearch, null);
    }

    /**
     * {@code webSearch}: let Gemini search Google for external study materials. {@code tools}: let it call the
     * advisor tools (not combined with web search, which Google does not allow in one request). Gemini only.
     */
    GenerationOutcome generateWithFallback(List<StudentAiChatSupport.AiConfigModel> configs,
            String academicContext, List<GeminiGateway.Turn> history, String userContent, boolean webSearch,
            GeminiGateway.ToolHandler tools) {
        return generateWithFallback(configs, academicContext, history, userContent, webSearch, tools, null);
    }

    /** {@code onDelta}: receives the answer text as it is written (null = discard what was sent so far). */
    GenerationOutcome generateWithFallback(List<StudentAiChatSupport.AiConfigModel> configs,
            String academicContext, List<GeminiGateway.Turn> history, String userContent, boolean webSearch,
            GeminiGateway.ToolHandler tools, java.util.function.Consumer<String> onDelta) {
        if (configs.isEmpty()) {
            GeminiGateway.Reply reply = call(new GeminiGateway.Request(
                    "GEMINI", null, null, DEFAULT_SYSTEM_PROMPT + academicContext, history, userContent, 0.5, 4096, 30,
                    webSearch).withReasoning(AiReasoning.forChat(userContent)), tools, onDelta);
            return new GenerationOutcome(reply, null);
        }
        GeminiGateway.Reply lastReply = GeminiGateway.Reply.unavailable();
        for (StudentAiChatSupport.AiConfigModel cfg : configs) {
            String prompt = (cfg.systemPrompt() == null || cfg.systemPrompt().isBlank()
                    ? DEFAULT_SYSTEM_PROMPT : cfg.systemPrompt()) + academicContext;
            GeminiGateway.Reply reply = call(new GeminiGateway.Request(
                    cfg.provider(), cfg.modelName(), secretStore.findRawKey(cfg.id()),
                    prompt, history, userContent, cfg.temperature(), cfg.maxTokens(), cfg.timeoutSeconds(),
                    webSearch && !"OPENROUTER".equalsIgnoreCase(cfg.provider()))
                    .withReasoning(AiReasoning.forChat(userContent)), tools, onDelta);
            if (!reply.fallback()) {
                return new GenerationOutcome(reply, cfg);
            }
            if (onDelta != null) {
                onDelta.accept(null); // the next model starts over
            }
            lastReply = reply;
        }
        return new GenerationOutcome(lastReply, configs.get(0));
    }

    private GeminiGateway.Reply call(GeminiGateway.Request request, GeminiGateway.ToolHandler tools,
            java.util.function.Consumer<String> onDelta) {
        return tools == null || request.webSearch()
                ? gemini.generate(request)
                : gemini.generateWithTools(request, AiAdvisorTools.specs(), tools, onDelta);
    }

    String resolveAnswerContent(GeminiGateway.Reply reply, StudentAiChatSupport.AiConfigModel activeConfig) {
        if (!reply.fallback()) {
            return reply.text();
        }
        if (reply.rateLimited()) {
            // Say why instead of a generic "unavailable": the key's quota is used up, which a wait may fix.
            return reply.retryAfterSeconds() > 0 && reply.retryAfterSeconds() <= 120
                    ? "AI Advisor đang tạm hết lượt gọi (giới hạn của API key). Bạn thử gửi lại sau khoảng "
                            + reply.retryAfterSeconds() + " giây nhé."
                    : "AI Advisor đã dùng hết lượt gọi miễn phí của API key cho hôm nay. Vui lòng thử lại sau, "
                            + "hoặc báo admin nâng cấp gói / đổi model trong AI Configuration.";
        }
        if (activeConfig != null && activeConfig.fallbackMessage() != null && !activeConfig.fallbackMessage().isBlank()) {
            return activeConfig.fallbackMessage();
        }
        return "The academic assistant is unavailable. Please contact your advisor.";
    }

    record GenerationOutcome(GeminiGateway.Reply reply, StudentAiChatSupport.AiConfigModel config) {}
}
