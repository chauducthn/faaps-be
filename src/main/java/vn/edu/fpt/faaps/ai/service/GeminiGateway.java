package vn.edu.fpt.faaps.ai.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Dual-provider AI gateway supporting Google AI Studio (Gemini) and OpenRouter with multi-turn memory. */
@Component
public class GeminiGateway {

    private static final Logger log = LoggerFactory.getLogger(GeminiGateway.class);

    private static final URI GEMINI_BASE = URI.create("https://generativelanguage.googleapis.com/v1beta/models/");
    private static final URI OPENROUTER_URL = URI.create("https://openrouter.ai/api/v1/chat/completions");
    private static final List<Map<String, Object>> OPENROUTER_WEB_PLUGINS =
            List.of(Map.of("id", "web", "max_results", 5));

    /**
     * Fallback used when the configured model is missing or has been retired by Google.
     * Google periodically drops model ids (for example the whole gemini-2.x line), which used to
     * surface only as a bare "HTTP 404" and left every chat request on the fallback message.
     */
    private static final String GEMINI_FALLBACK_MODEL = "gemini-3-flash-preview";

    private final HttpClient client;
    private final ObjectMapper json;
    private final String geminiEnvKey;
    private final String openRouterEnvKey;
    private final URI geminiBaseUrl;
    private final URI openRouterUrl;

    @Autowired
    GeminiGateway(@Value("${faaps.ai.gemini-api-key:}") String geminiEnvKey,
            @Value("${faaps.ai.openrouter-api-key:}") String openRouterEnvKey) {
        this(geminiEnvKey, openRouterEnvKey, new ObjectMapper(),
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8)).build(), GEMINI_BASE);
    }

    GeminiGateway(String geminiEnvKey, ObjectMapper json) {
        this(geminiEnvKey, "", json, HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8)).build(), GEMINI_BASE);
    }

    GeminiGateway(String geminiEnvKey, ObjectMapper json, HttpClient client, URI geminiBaseUrl) {
        this(geminiEnvKey, "", json, client, geminiBaseUrl);
    }

    private GeminiGateway(String geminiEnvKey, String openRouterEnvKey, ObjectMapper json, HttpClient client, URI geminiBaseUrl) {
        this(geminiEnvKey, openRouterEnvKey, json, client, geminiBaseUrl, OPENROUTER_URL);
    }

    /** For tests: both providers pointed at local servers. */
    GeminiGateway(String geminiEnvKey, String openRouterEnvKey, ObjectMapper json, HttpClient client,
            URI geminiBaseUrl, URI openRouterUrl) {
        this.geminiEnvKey = geminiEnvKey;
        this.openRouterEnvKey = openRouterEnvKey;
        this.json = json;
        this.client = client;
        this.geminiBaseUrl = geminiBaseUrl;
        this.openRouterUrl = openRouterUrl;
    }

    Reply generate(String model, String systemPrompt, String question) {
        return generate(new Request("GEMINI", model, null, systemPrompt, List.of(), question, null, null, 30));
    }

    /**
     * Live traffic (chat, roadmap). A Gemini model that Google no longer serves (HTTP 404) is retried once with
     * {@link #GEMINI_FALLBACK_MODEL}, so a stale configuration does not break every student request.
     */
    Reply generate(Request req) {
        return generate(req, true);
    }

    /**
     * Sends a provider call, once more when the connection breaks before any reply came (for example OpenRouter
     * resetting an HTTP/2 stream). Without it one network hiccup shows the student "AI is unavailable".
     * A timeout is not repeated: the student has already waited that long.
     */
    private <T> HttpResponse<T> send(HttpRequest http, HttpResponse.BodyHandler<T> handler)
            throws java.io.IOException, InterruptedException {
        try {
            return client.send(http, handler);
        } catch (java.net.http.HttpTimeoutException ex) {
            throw ex;
        } catch (java.io.IOException ex) {
            log.warn("The connection to {} broke before a reply ({}); calling again.", http.uri().getHost(), ex.toString());
            return client.send(http, handler);
        }
    }

    /** Admin "Test connection": calls exactly the configured model, so a retired model is reported, not hidden. */
    Reply generateExact(Request req) {
        return generate(req, false);
    }

    private Reply generate(Request req, boolean retryRetiredModel) {
        String provider = req.provider() == null ? "GEMINI" : req.provider().strip().toUpperCase(Locale.ROOT);
        if ("OPENROUTER".equals(provider)) {
            Reply reply = callOpenRouter(req);
            if (req.webSearch() && reply.fallback() && reply.httpStatus() != 401 && reply.httpStatus() != 403
                    && reply.httpStatus() != 404) {
                log.warn("OpenRouter call with web search failed ({}); retrying without web search.",
                        reply.errorMessage());
                return callOpenRouter(req.withoutWebSearch());
            }
            return reply;
        }
        String model = resolveGeminiModel(req.model());
        Reply reply = callGemini(req, model);
        if (req.webSearch() && reply.fallback() && reply.httpStatus() != 404 && reply.httpStatus() != 401
                && reply.httpStatus() != 403) {
            // Google Search grounding can be refused (quota, model without the tool): answer without it.
            log.warn("Gemini call with Google Search failed ({}); retrying without web search.", reply.errorMessage());
            Request plain = req.withoutWebSearch();
            reply = callGemini(plain, model);
            return recover(reply, model, retryRetiredModel, m -> callGemini(plain, m));
        }
        if (!reply.rateLimited() && reply.httpStatus() != 404) {
            return reply;
        }
        return recover(reply, model, retryRetiredModel, m -> callGemini(req, m));
    }

    /** The configured id when it looks like a Gemini model, otherwise the fallback. Gemini 1.x is long retired. */
    static String resolveGeminiModel(String model) {
        String m = model == null ? "" : model.strip();
        return m.matches("gemini-[a-zA-Z0-9.-]+") && !m.startsWith("gemini-1.") ? m : GEMINI_FALLBACK_MODEL;
    }

    boolean hasEnvKey(String provider) {
        String p = provider == null ? "" : provider.strip().toUpperCase(Locale.ROOT);
        return "OPENROUTER".equals(p)
                ? openRouterEnvKey != null && !openRouterEnvKey.isBlank()
                : geminiEnvKey != null && !geminiEnvKey.isBlank();
    }

    /**
     * Like {@link #generate(Request)}, streaming answer text chunks to {@code onDelta} as the model produces them.
     * Supports both Google Gemini (:streamGenerateContent?alt=sse) and OpenRouter (SSE stream).
     */
    public Reply generateStream(Request req, java.util.function.Consumer<String> onDelta) {
        if (onDelta == null) {
            return generate(req);
        }
        String provider = req.provider() == null ? "GEMINI" : req.provider().strip().toUpperCase(Locale.ROOT);
        if ("OPENROUTER".equals(provider)) {
            Reply reply = openRouterWithTools(req, List.of(), (n, a) -> Map.of(), onDelta);
            if (req.webSearch() && reply.fallback() && reply.httpStatus() != 401 && reply.httpStatus() != 403
                    && reply.httpStatus() != 404) {
                log.warn("OpenRouter stream call with web search failed ({}); retrying without web search.",
                        reply.errorMessage());
                onDelta.accept(null);
                return openRouterWithTools(req.withoutWebSearch(), List.of(), (n, a) -> Map.of(), onDelta);
            }
            return reply;
        }
        String model = resolveGeminiModel(req.model());
        Reply reply = callGeminiStream(req, model, onDelta);
        if (!reply.fallback()) {
            return reply;
        }
        if (reply.rateLimited() || reply.httpStatus() == 404) {
            return recover(reply, model, true, m -> callGeminiStream(req, m, onDelta));
        }
        return reply;
    }

    private Reply callGeminiStream(Request req, String model, java.util.function.Consumer<String> onDelta) {
        String apiKey = firstNonBlank(req.apiKeyOverride(), geminiEnvKey);
        if (apiKey == null) {
            return Reply.unavailable("Google AI Studio API key is not configured.");
        }
        try {
            List<Map<String, Object>> contents = new ArrayList<>();
            for (Turn t : req.history()) {
                contents.add(Map.of("role", "assistant".equals(t.role()) ? "model" : "user",
                        "parts", List.of(Map.of("text", t.content()))));
            }
            contents.add(Map.of("role", "user", "parts", List.of(Map.of("text", req.question()))));
            Map<String, Object> payload = new LinkedHashMap<>();
            if (req.systemPrompt() != null && !req.systemPrompt().isBlank()) {
                payload.put("systemInstruction", Map.of("parts", List.of(Map.of("text", req.systemPrompt()))));
            }
            payload.put("contents", contents);
            Map<String, Object> genCfg = new LinkedHashMap<>();
            if (req.temperature() != null) genCfg.put("temperature", req.temperature());
            if (req.maxTokens() != null && req.maxTokens() > 0) genCfg.put("maxOutputTokens", req.maxTokens());
            Map<String, Object> thinking = geminiThinking(model, req.reasoning());
            if (thinking != null) genCfg.put("thinkingConfig", thinking);
            if (!genCfg.isEmpty()) payload.put("generationConfig", genCfg);
            if (req.webSearch()) {
                payload.put("tools", List.of(Map.of("google_search", Map.of())));
            }

            HttpRequest http = HttpRequest.newBuilder(URI.create(geminiBaseUrl + model + ":streamGenerateContent?alt=sse"))
                    .timeout(Duration.ofSeconds(safeTimeout(req.timeoutSeconds())))
                    .header("Content-Type", "application/json").header("x-goog-api-key", apiKey)
                    .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(payload))).build();
            HttpResponse<java.util.stream.Stream<String>> response = send(http, HttpResponse.BodyHandlers.ofLines());
            if (response.statusCode() != 200) {
                String body = response.body().collect(java.util.stream.Collectors.joining("\n"));
                return Reply.failed("Google AI Studio HTTP " + response.statusCode() + ": "
                        + statusHint(response.statusCode(), model) + describeGeminiError(body), response.statusCode());
            }
            StringBuilder answer = new StringBuilder();
            int promptTokens = 0;
            int completionTokens = 0;
            WebSources sources = WebSources.NONE;
            try (java.util.stream.Stream<String> lines = response.body()) {
                for (String raw : (Iterable<String>) lines::iterator) {
                    if (!raw.startsWith("data:")) continue;
                    String data = raw.substring(5).strip();
                    if (data.isEmpty() || "[DONE]".equals(data)) continue;
                    JsonNode root = json.readTree(data);
                    for (JsonNode part : root.path("candidates").path(0).path("content").path("parts")) {
                        if (part.path("thought").asBoolean(false)) continue;
                        if (part.path("text").isTextual()) {
                            String piece = part.path("text").asText();
                            if (!piece.isEmpty()) {
                                answer.append(piece);
                                onDelta.accept(piece);
                            }
                        }
                    }
                    JsonNode usage = root.path("usageMetadata");
                    if (usage.has("promptTokenCount")) promptTokens = usage.path("promptTokenCount").asInt(promptTokens);
                    if (usage.has("candidatesTokenCount")) completionTokens = usage.path("candidatesTokenCount").asInt(completionTokens);
                    WebSources foundSources = webSources(root.path("candidates").path(0).path("groundingMetadata"));
                    if (!foundSources.pages().isEmpty() || !foundSources.queries().isEmpty()) sources = foundSources;
                }
            }
            if (answer.isEmpty()) {
                return Reply.unavailable("Empty response from Google AI Studio.");
            }
            return new Reply(answer.toString(), false, promptTokens, completionTokens, null, 0, sources);
        } catch (Exception ex) {
            log.warn("Gemini stream call failed for model {}: {}", model, ex.toString());
            return Reply.unavailable("Google AI Studio error: " + ex.getMessage());
        }
    }

    private Reply callGemini(Request req, String model) {
        String apiKey = firstNonBlank(req.apiKeyOverride(), geminiEnvKey);
        if (apiKey == null) {
            return Reply.unavailable("Google AI Studio API key is not configured.");
        }
        try {
            List<Map<String, Object>> contents = new ArrayList<>();
            for (Turn t : req.history()) {
                contents.add(Map.of("role", "assistant".equals(t.role()) ? "model" : "user", "parts", List.of(Map.of("text", t.content()))));
            }
            contents.add(Map.of("role", "user", "parts", List.of(Map.of("text", req.question()))));
            Map<String, Object> payload = new LinkedHashMap<>();
            if (req.systemPrompt() != null && !req.systemPrompt().isBlank()) {
                payload.put("systemInstruction", Map.of("parts", List.of(Map.of("text", req.systemPrompt()))));
            }
            payload.put("contents", contents);
            Map<String, Object> genCfg = new LinkedHashMap<>();
            if (req.temperature() != null) genCfg.put("temperature", req.temperature());
            if (req.maxTokens() != null && req.maxTokens() > 0) genCfg.put("maxOutputTokens", req.maxTokens());
            Map<String, Object> thinking = geminiThinking(model, req.reasoning());
            if (thinking != null) genCfg.put("thinkingConfig", thinking);
            if (!genCfg.isEmpty()) payload.put("generationConfig", genCfg);
            if (req.webSearch()) {
                // Grounding with Google Search: the model looks up real pages and returns them as sources.
                payload.put("tools", List.of(Map.of("google_search", Map.of())));
            }

            HttpRequest http = HttpRequest.newBuilder(URI.create(geminiBaseUrl + model + ":generateContent"))
                    .timeout(Duration.ofSeconds(safeTimeout(req.timeoutSeconds())))
                    .header("Content-Type", "application/json").header("x-goog-api-key", apiKey)
                    .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(payload))).build();
            HttpResponse<String> response = send(http, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                return httpFailure("Google AI Studio", model, response);
            }
            JsonNode root = json.readTree(response.body());
            StringBuilder answer = new StringBuilder();
            for (JsonNode part : root.path("candidates").path(0).path("content").path("parts")) {
                if (part.path("text").isTextual()) answer.append(part.path("text").asText());
            }
            if (answer.isEmpty()) {
                return Reply.unavailable("Empty response from Google AI Studio.");
            }
            JsonNode usage = root.path("usageMetadata");
            return new Reply(answer.toString(), false,
                    usage.path("promptTokenCount").asInt(0), usage.path("candidatesTokenCount").asInt(0), null, 0,
                    webSources(root.path("candidates").path(0).path("groundingMetadata")));
        } catch (Exception ex) {
            log.warn("Gemini call failed for model {}: {}", model, ex.toString());
            return Reply.unavailable("Google AI Studio error: " + ex.getMessage());
        }
    }

    /** A function the model may call; {@code parameters} is a Gemini (OpenAPI subset) schema. */
    record ToolSpec(String name, String description, Map<String, Object> parameters) {}

    /** Runs a function the model called and returns what the model gets back. Never throws. */
    interface ToolHandler {
        Map<String, Object> call(String name, JsonNode args);
    }

    private static final int MAX_TOOL_ROUNDS = 4;

    /**
     * Like {@link #generate(Request)}, but the model may call {@code tools}; each call is run by {@code handler}
     * and its result sent back until the model answers in text. Works on Gemini (function declarations) and
     * OpenRouter (OpenAI-style tool calls); web-search requests fall back to a plain call, because Google does not
     * mix search grounding with function tools.
     */
    Reply generateWithTools(Request req, List<ToolSpec> tools, ToolHandler handler) {
        return generateWithTools(req, tools, handler, null);
    }

    /**
     * Like {@link #generateWithTools(Request, List, ToolHandler)}, streaming the answer text to {@code onDelta} as
     * it arrives (OpenRouter only; other providers answer in one piece). {@code onDelta} receives {@code null} when
     * text already sent must be discarded (the model wrote something, then called a tool).
     */
    Reply generateWithTools(Request req, List<ToolSpec> tools, ToolHandler handler,
            java.util.function.Consumer<String> onDelta) {
        String provider = req.provider() == null ? "GEMINI" : req.provider().strip().toUpperCase(Locale.ROOT);
        if (tools.isEmpty() || req.webSearch()) {
            return generate(req);
        }
        if ("OPENROUTER".equals(provider)) {
            return openRouterWithTools(req, tools, handler, onDelta);
        }
        String apiKey = firstNonBlank(req.apiKeyOverride(), geminiEnvKey);
        if (apiKey == null) {
            return Reply.unavailable("Google AI Studio API key is not configured.");
        }
        String model = resolveGeminiModel(req.model());
        List<Object> contents = new ArrayList<>();
        for (Turn t : req.history()) {
            contents.add(Map.of("role", "assistant".equals(t.role()) ? "model" : "user",
                    "parts", List.of(Map.of("text", t.content()))));
        }
        contents.add(Map.of("role", "user", "parts", List.of(Map.of("text", req.question()))));
        List<Map<String, Object>> declarations = new ArrayList<>();
        for (ToolSpec t : tools) {
            declarations.add(Map.of("name", t.name(), "description", t.description(), "parameters", t.parameters()));
        }
        int promptTokens = 0;
        int completionTokens = 0;
        int waits = 0;
        java.util.Set<String> tried = new java.util.HashSet<>(List.of(model));
        Reply firstFailure = null;
        try {
            for (int round = 0; round <= MAX_TOOL_ROUNDS; round++) {
                Map<String, Object> payload = new LinkedHashMap<>();
                if (req.systemPrompt() != null && !req.systemPrompt().isBlank()) {
                    payload.put("systemInstruction", Map.of("parts", List.of(Map.of("text", req.systemPrompt()))));
                }
                payload.put("contents", contents);
                Map<String, Object> genCfg = new LinkedHashMap<>();
                if (req.temperature() != null) genCfg.put("temperature", req.temperature());
                if (req.maxTokens() != null && req.maxTokens() > 0) genCfg.put("maxOutputTokens", req.maxTokens());
                Map<String, Object> thinking = geminiThinking(model, req.reasoning());
                if (thinking != null) genCfg.put("thinkingConfig", thinking);
                if (!genCfg.isEmpty()) payload.put("generationConfig", genCfg);
                if (round < MAX_TOOL_ROUNDS) {
                    // The last round has no tools, so the model has to answer in text.
                    payload.put("tools", List.of(Map.of("functionDeclarations", declarations)));
                }
                HttpRequest http = HttpRequest.newBuilder(URI.create(geminiBaseUrl + model + ":generateContent"))
                        .timeout(Duration.ofSeconds(safeTimeout(req.timeoutSeconds())))
                        .header("Content-Type", "application/json").header("x-goog-api-key", apiKey)
                        .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(payload))).build();
                HttpResponse<String> response = send(http, HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() != 200) {
                    Reply failure = httpFailure("Google AI Studio", model, response);
                    if (failure.rateLimited() && waits == 0 && failure.retryAfterSeconds() > 0
                            && failure.retryAfterSeconds() <= MAX_RETRY_WAIT_SECONDS) {
                        waits++;
                        sleepSeconds(failure.retryAfterSeconds());
                        round--;
                        continue;
                    }
                    // Before any tool ran the turn can move to another model (its quota is counted apart);
                    // after that the model's own turn (with its thought signatures) must stay with it.
                    if (firstFailure == null) {
                        firstFailure = failure;
                    }
                    String backup = round == 0 && tried.size() <= MAX_BACKUP_CALLS
                            && (failure.rateLimited() || failure.httpStatus() == 404) ? nextBackup(tried) : null;
                    if (backup != null) {
                        log.warn("Gemini model {} failed with HTTP {}; trying {}.", model, failure.httpStatus(),
                                backup);
                        tried.add(backup);
                        model = backup;
                        round--;
                        continue;
                    }
                    // Report the configured model's own error (e.g. its quota), not the last backup's.
                    return round == 0 ? firstFailure : failure;
                }
                JsonNode root = json.readTree(response.body());
                JsonNode usage = root.path("usageMetadata");
                promptTokens += usage.path("promptTokenCount").asInt(0);
                completionTokens += usage.path("candidatesTokenCount").asInt(0);
                JsonNode content = root.path("candidates").path(0).path("content");
                List<Map<String, Object>> responses = new ArrayList<>();
                StringBuilder answer = new StringBuilder();
                for (JsonNode part : content.path("parts")) {
                    if (part.has("functionCall")) {
                        String name = part.path("functionCall").path("name").asText();
                        Map<String, Object> result;
                        try {
                            result = handler.call(name, part.path("functionCall").path("args"));
                        } catch (Exception ex) {
                            result = Map.of("error", "The tool failed: " + ex.getMessage());
                        }
                        responses.add(Map.of("functionResponse", Map.of("name", name, "response", result)));
                    } else if (part.path("text").isTextual() && !part.path("thought").asBoolean(false)) {
                        answer.append(part.path("text").asText());
                    }
                }
                if (responses.isEmpty()) {
                    if (answer.isEmpty()) {
                        return Reply.unavailable("Empty response from Google AI Studio.");
                    }
                    return new Reply(answer.toString(), false, promptTokens, completionTokens, null);
                }
                // Send the model's own turn back unchanged (it carries thought signatures), then the results.
                contents.add(content);
                contents.add(Map.of("role", "user", "parts", responses));
            }
            return Reply.unavailable("The model kept calling tools without answering.");
        } catch (Exception ex) {
            log.warn("Gemini tool call failed for model {}: {}", model, ex.toString());
            return Reply.unavailable("Google AI Studio error: " + ex.getMessage());
        }
    }

    /** Pages Google Search found for a grounded answer, plus the searches it ran. */
    static WebSources webSources(JsonNode grounding) {
        List<WebSource> pages = new ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (JsonNode chunk : grounding.path("groundingChunks")) {
            String uri = chunk.path("web").path("uri").asText("");
            String title = chunk.path("web").path("title").asText("");
            if ((uri.startsWith("https://") || uri.startsWith("http://")) && seen.add(title.isBlank() ? uri : title)
                    && pages.size() < 6) {
                pages.add(new WebSource(title.isBlank() ? uri : title, uri));
            }
        }
        List<String> queries = new ArrayList<>();
        for (JsonNode q : grounding.path("webSearchQueries")) {
            if (q.isTextual() && !q.asText().isBlank() && queries.size() < 3) {
                queries.add(q.asText().strip());
            }
        }
        return new WebSources(pages, queries);
    }

    /** Pages OpenRouter's web search plugin returned via {@code annotations} ({@code url_citation}) or {@code citations}. */
    static WebSources openRouterWebSources(JsonNode message, JsonNode root) {
        List<WebSource> pages = new ArrayList<>();
        java.util.Set<String> seenUrls = new java.util.HashSet<>();
        if (message != null) {
            for (JsonNode ann : message.path("annotations")) {
                JsonNode cite = ann.path("url_citation").isObject() ? ann.path("url_citation") : ann;
                addOpenRouterWebSource(pages, seenUrls,
                        cite.path("url").asText(""), cite.path("title").asText(""));
            }
            addOpenRouterCitations(pages, seenUrls, message.path("citations"));
        }
        if (root != null) {
            addOpenRouterCitations(pages, seenUrls, root.path("citations"));
        }
        return pages.isEmpty() ? WebSources.NONE : new WebSources(pages, List.of());
    }

    private static void addOpenRouterCitations(List<WebSource> pages, java.util.Set<String> seenUrls,
            JsonNode citations) {
        if (citations == null || !citations.isArray()) return;
        for (JsonNode c : citations) {
            if (c.isTextual()) {
                addOpenRouterWebSource(pages, seenUrls, c.asText(""), "");
            } else if (c.isObject()) {
                addOpenRouterWebSource(pages, seenUrls, c.path("url").asText(""), c.path("title").asText(""));
            }
        }
    }

    private static void addOpenRouterWebSource(List<WebSource> pages, java.util.Set<String> seenUrls,
            String rawUrl, String rawTitle) {
        if (pages.size() >= 6 || rawUrl == null) return;
        String url = rawUrl.strip();
        if (!(url.startsWith("https://") || url.startsWith("http://")) || !seenUrls.add(url)) {
            return;
        }
        String title = rawTitle == null ? "" : rawTitle.strip();
        if (title.isEmpty()) {
            try {
                String host = URI.create(url).getHost();
                title = host != null && !host.isBlank()
                        ? (host.startsWith("www.") ? host.substring(4) : host)
                        : url;
            } catch (Exception ignored) {
                title = url;
            }
        }
        pages.add(new WebSource(title, url));
    }

    /**
     * Models tried, in order, when the configured one is out of quota (HTTP 429) or gone (404). Free-tier quotas
     * are counted per model, so another model usually still answers.
     */
    static final List<String> GEMINI_BACKUP_MODELS = List.of(GEMINI_FALLBACK_MODEL, "gemini-3.5-flash-lite",
            "gemini-3.8-flash");
    /** Most backup calls per request, so a dead key fails fast. */
    private static final int MAX_BACKUP_CALLS = 4;
    private static final java.util.regex.Pattern SUGGESTED_MODEL =
            java.util.regex.Pattern.compile("use models/(gemini-[a-zA-Z0-9.-]+[a-zA-Z0-9])");

    /** Replacement models Google named in its "model is no longer available" errors; tried as backups too. */
    private final java.util.Set<String> suggestedModels = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** The model Google recommends in a 404 body ("Please update your code to use models/X"), or null. */
    static String suggestedModel(String body) {
        java.util.regex.Matcher m = SUGGESTED_MODEL.matcher(body == null ? "" : body);
        return m.find() ? m.group(1) : null;
    }

    /** The next model to try that was not tried yet: the fixed backups first, then Google's suggestions. */
    private String nextBackup(java.util.Set<String> tried) {
        List<String> candidates = new ArrayList<>(GEMINI_BACKUP_MODELS);
        candidates.addAll(suggestedModels);
        return candidates.stream().filter(m -> !tried.contains(m)).findFirst().orElse(null);
    }
    /** Longest wait for a per-minute rate limit before retrying the same model. */
    private static final int MAX_RETRY_WAIT_SECONDS = 10;

    /** Seconds Google asks to wait (RetryInfo), 0 when it gave none. */
    int retryAfterSeconds(String body) {
        try {
            for (JsonNode detail : json.readTree(body == null ? "" : body).path("error").path("details")) {
                String delay = detail.path("retryDelay").asText("");
                if (delay.endsWith("s")) {
                    return (int) Math.ceil(Double.parseDouble(delay.substring(0, delay.length() - 1)));
                }
            }
        } catch (Exception ignored) {
            // No retry hint.
        }
        return 0;
    }

    /** True when the quota that ran out is a daily one (waiting a minute will not help). */
    static boolean dailyQuota(String body) {
        return body != null && body.contains("PerDay");
    }

    private Reply httpFailure(String provider, String model, HttpResponse<String> response) {
        int status = response.statusCode();
        String body = response.body() == null ? "" : response.body();
        int retryAfter = status == 429 ? retryAfterSeconds(body) : 0;
        String suggested = status == 404 ? suggestedModel(body) : null;
        if (suggested != null) {
            suggestedModels.add(suggested);
        }
        String error = provider + " HTTP " + status + ": " + statusHint(status, model, suggested);
        if (status == 429) {
            error += dailyQuota(body) ? " (daily quota of model " + model + ")"
                    : retryAfter > 0 ? " (retry in about " + retryAfter + "s)" : "";
        }
        error += describeGeminiError(body);
        String compact = body.replaceAll("\\s+", " ");
        log.warn("{} call failed for model {}: HTTP {} {}", provider, model, status,
                compact.substring(0, Math.min(800, compact.length())));
        return Reply.failed(error, status, retryAfter);
    }

    /**
     * Retries after {@code first} failed: a short per-minute rate limit is waited out once, and when the model is
     * out of quota or gone, the backup models are tried (only when {@code switchModels}).
     */
    private Reply recover(Reply first, String model, boolean switchModels,
            java.util.function.Function<String, Reply> call) {
        Reply reply = first;
        if (reply.rateLimited() && reply.retryAfterSeconds() > 0
                && reply.retryAfterSeconds() <= MAX_RETRY_WAIT_SECONDS) {
            sleepSeconds(reply.retryAfterSeconds());
            reply = call.apply(model);
        }
        if (!switchModels) {
            return reply;
        }
        if (!(reply.rateLimited() || reply.httpStatus() == 404)) {
            return reply;
        }
        java.util.Set<String> tried = new java.util.HashSet<>(List.of(model));
        String backup;
        while (tried.size() <= MAX_BACKUP_CALLS && (backup = nextBackup(tried)) != null) {
            tried.add(backup);
            log.warn("Gemini model {} failed with HTTP {}; trying {}.", model, reply.httpStatus(), backup);
            Reply next = call.apply(backup);
            if (!(next.rateLimited() || next.httpStatus() == 404)) {
                return next;
            }
        }
        // Every backup failed too: report the configured model's own error, the one an admin can act on.
        return reply;
    }

    private static void sleepSeconds(int seconds) {
        try {
            Thread.sleep(seconds * 1000L);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    /** What an admin should do about a failed call, by HTTP status. */
    static String statusHint(int status, String model) {
        return statusHint(status, model, null);
    }

    static String statusHint(int status, String model, String suggested) {
        return switch (status) {
            case 400 -> "the request or the API key was rejected";
            case 401, 403 -> "the API key is invalid, revoked or not allowed to use this API";
            case 402 -> "the account has no credit left";
            case 404 -> "model \"" + model + "\" is not available to this key (it may be retired); try "
                    + (suggested != null ? suggested : GEMINI_FALLBACK_MODEL);
            case 429 -> "the quota or rate limit of this API key is used up";
            default -> status >= 500 ? "the provider is having problems, try again later" : "the request failed";
        };
    }

    /**
     * Extracts the human readable reason from a Google AI Studio error payload so the admin UI
     * shows why a model was rejected instead of a bare status code.
     */
    private String describeGeminiError(String body) {
        if (body == null || body.isBlank()) {
            return "";
        }
        try {
            JsonNode root = json.readTree(body);
            String message = root.path("error").path("message").asText("").strip().replaceAll("\\s+", " ");
            if (message.length() > 240) {
                message = message.substring(0, 240) + "...";
            }
            return message.isBlank() ? "" : " - " + message;
        } catch (Exception ex) {
            return "";
        }
    }

    private Reply callOpenRouter(Request req) {
        String apiKey = firstNonBlank(req.apiKeyOverride(), openRouterEnvKey);
        if (apiKey == null) {
            return Reply.unavailable("OpenRouter API key is not configured.");
        }
        String model = req.model() != null && !req.model().isBlank() ? req.model().strip() : "google/gemini-2.5-flash";
        try {
            List<Map<String, Object>> messages = new ArrayList<>();
            if (req.systemPrompt() != null && !req.systemPrompt().isBlank()) {
                messages.add(Map.of("role", "system", "content", req.systemPrompt()));
            }
            for (Turn t : req.history()) {
                messages.add(Map.of("role", "assistant".equals(t.role()) ? "assistant" : "user", "content", t.content()));
            }
            messages.add(Map.of("role", "user", "content", req.question()));
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("model", model);
            payload.put("messages", messages);
            if (req.temperature() != null) payload.put("temperature", req.temperature());
            if (req.maxTokens() != null && req.maxTokens() > 0) payload.put("max_tokens", req.maxTokens());
            if (openRouterReasoning(req.reasoning()) != null) payload.put("reasoning", openRouterReasoning(req.reasoning()));
            if (req.webSearch() && !model.toLowerCase(Locale.ROOT).endsWith(":online")) {
                payload.put("plugins", OPENROUTER_WEB_PLUGINS);
            }

            HttpRequest http = HttpRequest.newBuilder(openRouterUrl)
                    .timeout(Duration.ofSeconds(safeTimeout(req.timeoutSeconds())))
                    .header("Content-Type", "application/json").header("Authorization", "Bearer " + apiKey)
                    .header("HTTP-Referer", "https://faaps.fpt.edu.vn").header("X-Title", "FAAPS Academic Advising")
                    .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(payload))).build();
            HttpResponse<String> response = send(http, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                String error = "OpenRouter HTTP " + response.statusCode() + ": "
                        + statusHint(response.statusCode(), model).replace("; try " + GEMINI_FALLBACK_MODEL, "")
                        + describeGeminiError(response.body());
                log.warn("OpenRouter call failed for model {}: {}", model, error);
                return Reply.failed(error, response.statusCode());
            }
            JsonNode root = json.readTree(response.body());
            JsonNode message = root.path("choices").path(0).path("message");
            String text = message.path("content").asText("");
            if (text.isBlank()) {
                return Reply.unavailable("Empty response from OpenRouter.");
            }
            JsonNode usage = root.path("usage");
            return new Reply(text, false,
                    usage.path("prompt_tokens").asInt(0), usage.path("completion_tokens").asInt(0), null, 0,
                    openRouterWebSources(message, root));
        } catch (Exception ex) {
            return Reply.unavailable("OpenRouter error: " + ex.getMessage());
        }
    }

    /**
     * OpenRouter (OpenAI chat format) with tools: the model's tool calls are run by {@code handler} and their
     * results sent back as {@code tool} messages until it answers in text. The last round offers no tools, so the
     * model has to answer.
     */
    private Reply openRouterWithTools(Request req, List<ToolSpec> tools, ToolHandler handler,
            java.util.function.Consumer<String> onDelta) {
        String apiKey = firstNonBlank(req.apiKeyOverride(), openRouterEnvKey);
        if (apiKey == null) {
            return Reply.unavailable("OpenRouter API key is not configured.");
        }
        String model = req.model() != null && !req.model().isBlank() ? req.model().strip() : "google/gemini-2.5-flash";
        List<Object> messages = new ArrayList<>();
        if (req.systemPrompt() != null && !req.systemPrompt().isBlank()) {
            messages.add(Map.of("role", "system", "content", req.systemPrompt()));
        }
        for (Turn t : req.history()) {
            messages.add(Map.of("role", "assistant".equals(t.role()) ? "assistant" : "user", "content", t.content()));
        }
        messages.add(Map.of("role", "user", "content", req.question()));
        List<Map<String, Object>> functions = new ArrayList<>();
        for (ToolSpec t : tools) {
            functions.add(Map.of("type", "function", "function", Map.of("name", t.name(),
                    "description", t.description(), "parameters", jsonSchema(t.parameters()))));
        }
        int promptTokens = 0;
        int completionTokens = 0;
        try {
            for (int round = 0; round <= MAX_TOOL_ROUNDS; round++) {
                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("model", model);
                payload.put("messages", messages);
                if (req.temperature() != null) payload.put("temperature", req.temperature());
                if (req.maxTokens() != null && req.maxTokens() > 0) payload.put("max_tokens", req.maxTokens());
                if (openRouterReasoning(req.reasoning()) != null) payload.put("reasoning", openRouterReasoning(req.reasoning()));
                if (req.webSearch() && !model.toLowerCase(Locale.ROOT).endsWith(":online")) {
                    payload.put("plugins", OPENROUTER_WEB_PLUGINS);
                }
                if (round < MAX_TOOL_ROUNDS && !functions.isEmpty()) {
                    payload.put("tools", functions);
                }
                if (onDelta != null) {
                    payload.put("stream", true);
                }
                HttpRequest http = HttpRequest.newBuilder(openRouterUrl)
                        .timeout(Duration.ofSeconds(safeTimeout(req.timeoutSeconds())))
                        .header("Content-Type", "application/json").header("Authorization", "Bearer " + apiKey)
                        .header("HTTP-Referer", "https://faaps.fpt.edu.vn").header("X-Title", "FAAPS Academic Advising")
                        .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(payload))).build();
                JsonNode message;
                JsonNode roundRoot = null;
                if (onDelta != null) {
                    StreamedRound streamed = streamOpenRouterRound(http, model, onDelta);
                    if (streamed.failure() != null) {
                        return streamed.failure();
                    }
                    promptTokens += streamed.promptTokens();
                    completionTokens += streamed.completionTokens();
                    message = streamed.message();
                    if (streamed.emittedText() && message.path("tool_calls").size() > 0) {
                        onDelta.accept(null);
                    }
                } else {
                    HttpResponse<String> response = send(http, HttpResponse.BodyHandlers.ofString());
                    if (response.statusCode() != 200) {
                        String error = "OpenRouter HTTP " + response.statusCode() + ": "
                                + statusHint(response.statusCode(), model).replace("; try " + GEMINI_FALLBACK_MODEL, "")
                                + describeGeminiError(response.body());
                        log.warn("OpenRouter tool call failed for model {}: {}", model, error);
                        return Reply.failed(error, response.statusCode());
                    }
                    roundRoot = json.readTree(response.body());
                    promptTokens += roundRoot.path("usage").path("prompt_tokens").asInt(0);
                    completionTokens += roundRoot.path("usage").path("completion_tokens").asInt(0);
                    message = roundRoot.path("choices").path(0).path("message");
                }
                JsonNode calls = message.path("tool_calls");
                if (!calls.isArray() || calls.isEmpty()) {
                    String text = message.path("content").asText("");
                    if (text.isBlank()) {
                        return Reply.unavailable("Empty response from OpenRouter.");
                    }
                    return new Reply(text, false, promptTokens, completionTokens, null, 0,
                            openRouterWebSources(message, roundRoot));
                }
                // Send the model's own turn back as it came (tool calls, reasoning details), then each result.
                messages.add(json.convertValue(message, Map.class));
                for (JsonNode call : calls) {
                    String name = call.path("function").path("name").asText("");
                    Map<String, Object> result;
                    try {
                        String rawArgs = call.path("function").path("arguments").asText("{}");
                        result = handler.call(name, json.readTree(rawArgs.isBlank() ? "{}" : rawArgs));
                    } catch (Exception ex) {
                        result = Map.of("error", "The tool failed: " + ex.getMessage());
                    }
                    messages.add(Map.of("role", "tool", "tool_call_id", call.path("id").asText(""),
                            "content", json.writeValueAsString(result)));
                }
            }
            return Reply.unavailable("The model kept calling tools without answering.");
        } catch (Exception ex) {
            log.warn("OpenRouter tool call failed for model {}: {}", model, ex.toString());
            return Reply.unavailable("OpenRouter error: " + ex.getMessage());
        }
    }

    /** One streamed OpenRouter round rebuilt as a whole assistant message (content, tool calls, reasoning). */
    private record StreamedRound(JsonNode message, int promptTokens, int completionTokens, boolean emittedText,
            Reply failure) {}

    /**
     * Reads an OpenRouter server-sent-event stream: text pieces go to {@code onDelta} as they come; tool calls
     * arrive in fragments (by index) and are joined; reasoning details are kept so they can be sent back with
     * the model's turn, as Gemini requires.
     */
    private StreamedRound streamOpenRouterRound(HttpRequest http, String model,
            java.util.function.Consumer<String> onDelta) throws Exception {
        HttpResponse<java.util.stream.Stream<String>> response = send(http, HttpResponse.BodyHandlers.ofLines());
        if (response.statusCode() != 200) {
            String body;
            try (var lines = response.body()) {
                body = String.join("\n", lines.toList());
            }
            String error = "OpenRouter HTTP " + response.statusCode() + ": "
                    + statusHint(response.statusCode(), model).replace("; try " + GEMINI_FALLBACK_MODEL, "")
                    + describeGeminiError(body);
            log.warn("OpenRouter streamed call failed for model {}: {}", model, error);
            return new StreamedRound(null, 0, 0, false, Reply.failed(error, response.statusCode()));
        }
        StringBuilder text = new StringBuilder();
        Map<Integer, com.fasterxml.jackson.databind.node.ObjectNode> calls = new java.util.TreeMap<>();
        Map<String, com.fasterxml.jackson.databind.node.ObjectNode> reasoning = new LinkedHashMap<>();
        List<JsonNode> annotations = new ArrayList<>();
        List<JsonNode> citations = new ArrayList<>();
        int prompt = 0;
        int completion = 0;
        String streamError = null;
        try (var lines = response.body()) {
            for (String line : (Iterable<String>) lines::iterator) {
                if (!line.startsWith("data:")) continue;
                String data = line.substring(5).strip();
                if (data.isEmpty() || "[DONE]".equals(data)) continue;
                JsonNode chunk = json.readTree(data);
                if (chunk.has("error")) {
                    streamError = chunk.path("error").path("message").asText("stream error");
                    break;
                }
                if (chunk.path("usage").isObject()) {
                    prompt = chunk.path("usage").path("prompt_tokens").asInt(prompt);
                    completion = chunk.path("usage").path("completion_tokens").asInt(completion);
                }
                for (JsonNode cit : chunk.path("citations")) {
                    citations.add(cit);
                }
                JsonNode choice = chunk.path("choices").path(0);
                JsonNode delta = choice.path("delta");
                for (JsonNode ann : delta.path("annotations")) {
                    annotations.add(ann);
                }
                for (JsonNode ann : choice.path("message").path("annotations")) {
                    annotations.add(ann);
                }
                String piece = delta.path("content").isTextual() ? delta.path("content").asText() : "";
                if (!piece.isEmpty()) {
                    text.append(piece);
                    onDelta.accept(piece);
                }
                for (JsonNode tc : delta.path("tool_calls")) {
                    var call = calls.computeIfAbsent(tc.path("index").asInt(calls.size()), i -> {
                        var n = json.createObjectNode();
                        n.put("type", "function");
                        n.putObject("function").put("name", "").put("arguments", "");
                        return n;
                    });
                    if (tc.path("id").isTextual()) call.put("id", tc.path("id").asText());
                    var fn = (com.fasterxml.jackson.databind.node.ObjectNode) call.path("function");
                    if (tc.path("function").path("name").isTextual()) {
                        fn.put("name", fn.path("name").asText() + tc.path("function").path("name").asText());
                    }
                    if (tc.path("function").path("arguments").isTextual()) {
                        fn.put("arguments", fn.path("arguments").asText() + tc.path("function").path("arguments").asText());
                    }
                }
                for (JsonNode rd : delta.path("reasoning_details")) {
                    String key = rd.path("type").asText("") + "#" + rd.path("index").asText("0");
                    var merged = reasoning.get(key);
                    if (merged == null) {
                        reasoning.put(key, rd.deepCopy());
                        continue;
                    }
                    for (String field : List.of("text", "summary", "data")) {
                        if (rd.path(field).isTextual()) {
                            merged.put(field, merged.path(field).asText("") + rd.path(field).asText());
                        }
                    }
                    if (rd.path("signature").isTextual()) merged.put("signature", rd.path("signature").asText());
                    if (rd.path("id").isTextual()) merged.put("id", rd.path("id").asText());
                }
            }
        }
        if (streamError != null) {
            return new StreamedRound(null, prompt, completion, !text.isEmpty(),
                    Reply.unavailable("OpenRouter error: " + streamError));
        }
        var message = json.createObjectNode();
        message.put("role", "assistant");
        message.put("content", text.toString());
        if (!calls.isEmpty()) {
            var array = message.putArray("tool_calls");
            calls.values().forEach(array::add);
        }
        if (!reasoning.isEmpty()) {
            var array = message.putArray("reasoning_details");
            reasoning.values().forEach(array::add);
        }
        if (!annotations.isEmpty()) {
            var array = message.putArray("annotations");
            annotations.forEach(array::add);
        }
        if (!citations.isEmpty()) {
            var array = message.putArray("citations");
            citations.forEach(array::add);
        }
        return new StreamedRound(message, prompt, completion, !text.isEmpty(), null);
    }

    /** Gemini schemas use upper-case types (OBJECT, STRING); JSON Schema for OpenAI-style tools uses lower case. */
    @SuppressWarnings("unchecked")
    static Object jsonSchema(Object schema) {
        if (schema instanceof Map<?, ?> map) {
            Map<String, Object> out = new LinkedHashMap<>();
            for (Map.Entry<?, ?> e : map.entrySet()) {
                String key = String.valueOf(e.getKey());
                Object v = e.getValue();
                out.put(key, "type".equals(key) && v instanceof String type ? type.toLowerCase(Locale.ROOT) : jsonSchema(v));
            }
            return out;
        }
        if (schema instanceof List<?> list) {
            return list.stream().map(GeminiGateway::jsonSchema).toList();
        }
        return schema;
    }

    private static int safeTimeout(Integer seconds) {
        // Up to 4 minutes: the roadmap planner's long JSON answers from thinking models take close to 2.
        return seconds == null || seconds < 5 ? 30 : Math.min(seconds, 240);
    }

    private static String firstNonBlank(String a, String b) {
        return a != null && !a.isBlank() ? a.strip() : (b != null && !b.isBlank() ? b.strip() : null);
    }

    record Turn(String role, String content) {}

    /**
     * @param reasoning how much the model may think before answering: none, low, medium or high; null leaves the
     *     model's default (which for thinking models is a lot: 12k tokens and ~1 minute for one roadmap)
     */
    record Request(String provider, String model, String apiKeyOverride, String systemPrompt,
            List<Turn> history, String question, Double temperature, Integer maxTokens, Integer timeoutSeconds,
            boolean webSearch, String reasoning) {
        Request(String provider, String model, String apiKeyOverride, String systemPrompt,
                List<Turn> history, String question, Double temperature, Integer maxTokens, Integer timeoutSeconds,
                boolean webSearch) {
            this(provider, model, apiKeyOverride, systemPrompt, history, question, temperature, maxTokens,
                    timeoutSeconds, webSearch, null);
        }

        Request(String provider, String model, String apiKeyOverride, String systemPrompt,
                List<Turn> history, String question, Double temperature, Integer maxTokens, Integer timeoutSeconds) {
            this(provider, model, apiKeyOverride, systemPrompt, history, question, temperature, maxTokens,
                    timeoutSeconds, false, null);
        }

        Request withoutWebSearch() {
            return new Request(provider, model, apiKeyOverride, systemPrompt, history, question, temperature,
                    maxTokens, timeoutSeconds, false, reasoning);
        }

        Request withReasoning(String effort) {
            return new Request(provider, model, apiKeyOverride, systemPrompt, history, question, temperature,
                    maxTokens, timeoutSeconds, webSearch, effort);
        }
    }

    /** The OpenRouter "reasoning" setting for {@code effort}, or null to leave the model's default. */
    static Map<String, Object> openRouterReasoning(String effort) {
        if (effort == null || effort.isBlank()) return null;
        return Map.of("effort", effort.strip().toLowerCase(Locale.ROOT));
    }

    /**
     * Gemini's thinking setting for {@code effort}: a thinking level for Gemini 3 models, a token budget for 2.5
     * models; null for other models or when no effort is set.
     */
    static Map<String, Object> geminiThinking(String model, String effort) {
        if (effort == null || effort.isBlank() || model == null) return null;
        String e = effort.strip().toLowerCase(Locale.ROOT);
        String m = model.toLowerCase(Locale.ROOT);
        if (m.contains("gemini-3")) {
            return Map.of("thinkingLevel", "none".equals(e) || "low".equals(e) ? "low" : "high");
        }
        if (m.contains("gemini-2.5")) {
            int budget = switch (e) {
                case "none" -> m.contains("pro") ? 128 : 0;
                case "low" -> 1024;
                case "medium" -> 4096;
                default -> 16384;
            };
            return Map.of("thinkingBudget", budget);
        }
        return null;
    }

    /** A web page Google Search grounding used for an answer. */
    record WebSource(String title, String url) {}

    record WebSources(List<WebSource> pages, List<String> queries) {
        static final WebSources NONE = new WebSources(List.of(), List.of());
    }

    record Reply(String text, boolean fallback, int promptTokens, int completionTokens, String errorMessage,
            int httpStatus, WebSources web, int retryAfterSeconds) {
        Reply(String text, boolean fallback, int promptTokens, int completionTokens, String errorMessage,
                int httpStatus, WebSources web) {
            this(text, fallback, promptTokens, completionTokens, errorMessage, httpStatus, web, 0);
        }

        Reply(String text, boolean fallback, int promptTokens, int completionTokens, String errorMessage,
                int httpStatus) {
            this(text, fallback, promptTokens, completionTokens, errorMessage, httpStatus, WebSources.NONE);
        }

        /** True when the provider refused because the key's quota or rate limit is used up. */
        boolean rateLimited() {
            return httpStatus == 429;
        }

        Reply(String text, boolean fallback, int promptTokens, int completionTokens, String errorMessage) {
            this(text, fallback, promptTokens, completionTokens, errorMessage, 0);
        }

        Reply(String text, boolean fallback, int promptTokens, int completionTokens) {
            this(text, fallback, promptTokens, completionTokens, null, 0);
        }

        static Reply unavailable() {
            return new Reply(null, true, 0, 0, "AI provider unavailable", 0);
        }

        static Reply unavailable(String error) {
            return new Reply(null, true, 0, 0, error, 0);
        }

        static Reply failed(String error, int httpStatus) {
            return new Reply(null, true, 0, 0, error, httpStatus);
        }

        static Reply failed(String error, int httpStatus, int retryAfterSeconds) {
            return new Reply(null, true, 0, 0, error, httpStatus, WebSources.NONE, retryAfterSeconds);
        }
    }
}
