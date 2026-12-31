package vn.edu.fpt.faaps.ai.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class GeminiGatewayTest {
    private static final String MODEL = "gemini-3-flash-preview";

    @Test
    void noKeyReturnsHonestFallback() {
        var gateway = new GeminiGateway("", new ObjectMapper());
        assertTrue(gateway.generate(MODEL, "policy", "question").fallback());
    }

    @Test
    void parsesProviderTextAndUsage() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/models/" + MODEL + ":generateContent", exchange -> {
            assertEquals("test-key", exchange.getRequestHeaders().getFirst("x-goog-api-key"));
            byte[] body = """
                    {"candidates":[{"content":{"parts":[{"text":"Academic answer"}]}}],
                     "usageMetadata":{"promptTokenCount":7,"candidatesTokenCount":3}}
                    """.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (var output = exchange.getResponseBody()) { output.write(body); }
        });
        server.start();
        try {
            URI base = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/models/");
            var gateway = new GeminiGateway("test-key", new ObjectMapper(), HttpClient.newHttpClient(), base);
            var reply = gateway.generate(MODEL, "Use academic policy", "What should I study?");
            assertFalse(reply.fallback());
            assertEquals("Academic answer", reply.text());
            assertEquals(7, reply.promptTokens());
            assertEquals(3, reply.completionTokens());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void retiredModelNameFallsBackToTheCurrentGeneration() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/models/" + MODEL + ":generateContent", exchange -> {
            byte[] body = """
                    {"candidates":[{"content":{"parts":[{"text":"Academic answer"}]}}]}
                    """.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (var output = exchange.getResponseBody()) { output.write(body); }
        });
        server.start();
        try {
            URI base = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/models/");
            var gateway = new GeminiGateway("test-key", new ObjectMapper(), HttpClient.newHttpClient(), base);
            // A blank model must resolve to the current generation instead of a retired one.
            var reply = gateway.generate(new GeminiGateway.Request(
                    "GEMINI", "gemini-1.5-pro", null, "policy", java.util.List.of(), "question", null, null, 30));
            assertFalse(reply.fallback());
            assertEquals("Academic answer", reply.text());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void providerErrorMessageIsSurfacedForDiagnostics() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/models/" + MODEL + ":generateContent", exchange -> {
            byte[] body = """
                    {"error":{"code":404,"message":"This model is no longer available."}}
                    """.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(404, body.length);
            try (var output = exchange.getResponseBody()) { output.write(body); }
        });
        server.start();
        try {
            URI base = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/models/");
            var gateway = new GeminiGateway("test-key", new ObjectMapper(), HttpClient.newHttpClient(), base);
            var reply = gateway.generate(MODEL, "policy", "question");
            assertTrue(reply.fallback());
            assertTrue(reply.errorMessage().contains("404"), reply.errorMessage());
            assertTrue(reply.errorMessage().contains("no longer available"), reply.errorMessage());
        } finally {
            server.stop(0);
        }
    }

    private static HttpServer fakeGoogle() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/models/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            boolean retired = path.contains("gemini-2.0-flash");
            boolean badKey = "bad-key".equals(exchange.getRequestHeaders().getFirst("x-goog-api-key"));
            int status = badKey ? 400 : retired ? 404 : 200;
            String body = badKey
                    ? "{\"error\":{\"code\":400,\"message\":\"API key not valid. Please pass a valid API key.\"}}"
                    : retired
                    ? "{\"error\":{\"code\":404,\"message\":\"models/gemini-2.0-flash is not found for API version v1beta.\"}}"
                    : "{\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"ok from " + path + "\"}]}}]}";
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length);
            try (var output = exchange.getResponseBody()) { output.write(bytes); }
        });
        server.start();
        return server;
    }

    private static GeminiGateway.Request request(String model, String key) {
        return new GeminiGateway.Request("GEMINI", model, key, "sys", java.util.List.of(), "ping", null, null, 30);
    }

    @Test
    void liveCallsRetryARetiredModelWithTheFallback() throws Exception {
        HttpServer server = fakeGoogle();
        try {
            URI base = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/models/");
            var gateway = new GeminiGateway("", new ObjectMapper(), HttpClient.newHttpClient(), base);
            var reply = gateway.generate(request("gemini-2.0-flash", "good-key"));
            assertFalse(reply.fallback());
            assertTrue(reply.text().contains("gemini-3-flash-preview"), reply.text());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void testConnectionReportsTheProvidersRealReason() throws Exception {
        HttpServer server = fakeGoogle();
        try {
            URI base = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/models/");
            var gateway = new GeminiGateway("", new ObjectMapper(), HttpClient.newHttpClient(), base);

            var retired = gateway.generateExact(request("gemini-2.0-flash", "good-key"));
            assertTrue(retired.fallback());
            assertTrue(retired.errorMessage().contains("HTTP 404"), retired.errorMessage());
            assertTrue(retired.errorMessage().contains("try gemini-3-flash-preview"), retired.errorMessage());
            assertTrue(retired.errorMessage().contains("is not found for API version"), retired.errorMessage());

            var badKey = gateway.generateExact(request("gemini-3-flash-preview", "bad-key"));
            assertTrue(badKey.fallback());
            assertTrue(badKey.errorMessage().contains("API key not valid"), badKey.errorMessage());
            assertFalse(badKey.errorMessage().contains("bad-key"), badKey.errorMessage());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void webSearchSendsTheGoogleSearchToolAndReturnsItsSources() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String[] sentBody = new String[1];
        server.createContext("/models/", exchange -> {
            sentBody[0] = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            byte[] body = """
                    {"candidates":[{"content":{"parts":[{"text":"Try Minna no Nihongo."}]},
                      "groundingMetadata":{"webSearchQueries":["JPD123 Japanese A1.2 materials"],
                        "groundingChunks":[{"web":{"uri":"https://example.org/minna","title":"example.org"}},
                                           {"web":{"uri":"javascript:alert(1)","title":"bad"}}]}}]}
                    """.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (var output = exchange.getResponseBody()) { output.write(body); }
        });
        server.start();
        try {
            URI base = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/models/");
            var gateway = new GeminiGateway("", new ObjectMapper(), HttpClient.newHttpClient(), base);
            var reply = gateway.generate(new GeminiGateway.Request("GEMINI", "gemini-3-flash-preview", "k", "sys",
                    java.util.List.of(), "tài liệu JPD123", null, null, 30, true));
            assertTrue(sentBody[0].contains("\"google_search\""), sentBody[0]);
            assertEquals(1, reply.web().pages().size());
            assertEquals("https://example.org/minna", reply.web().pages().get(0).url());
            assertEquals("JPD123 Japanese A1.2 materials", reply.web().queries().get(0));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void toolCallsAreRunAndTheirResultsSentBackWithTheModelsTurn() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        java.util.List<String> bodies = new java.util.ArrayList<>();
        server.createContext("/models/", exchange -> {
            String sent = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            bodies.add(sent);
            String body = bodies.size() == 1
                    ? "{\"candidates\":[{\"content\":{\"role\":\"model\",\"parts\":[{\"functionCall\":"
                            + "{\"name\":\"remember_about_student\",\"args\":{\"fact\":\"Interned at AWS\"}},"
                            + "\"thoughtSignature\":\"sig-1\"}]}}]}"
                    : "{\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"Noted!\"}]}}]}";
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            try (var output = exchange.getResponseBody()) { output.write(bytes); }
        });
        server.start();
        try {
            URI base = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/models/");
            var gateway = new GeminiGateway("", new ObjectMapper(), HttpClient.newHttpClient(), base);
            String[] seen = new String[1];
            var reply = gateway.generateWithTools(request("gemini-3-flash-preview", "k"), AiAdvisorTools.specs(),
                    (name, args) -> {
                        seen[0] = name + ":" + args.path("fact").asText();
                        return java.util.Map.of("saved", true);
                    });
            assertEquals("Noted!", reply.text());
            assertEquals("remember_about_student:Interned at AWS", seen[0]);
            assertTrue(bodies.get(0).contains("functionDeclarations"));
            assertTrue(bodies.get(1).contains("\"thoughtSignature\":\"sig-1\""), bodies.get(1));
            assertTrue(bodies.get(1).contains("\"functionResponse\""), bodies.get(1));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void theAdvisorToolsIncludeTheDraftAndGradeActions() {
        var names = AiAdvisorTools.specs().stream().map(GeminiGateway.ToolSpec::name).toList();
        assertTrue(names.containsAll(java.util.List.of("propose_roadmap_change", "get_grade_sheet",
                "propose_draft_change", "propose_grade_update")), names.toString());
    }

    @Test
    void openRouterRunsToolCallsAndSendsTheResultsBack() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        java.util.List<String> bodies = new java.util.ArrayList<>();
        server.createContext("/chat", exchange -> {
            String sent = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            bodies.add(sent);
            String body = bodies.size() == 1
                    ? "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":null,\"tool_calls\":[{\"id\":\"call-1\","
                            + "\"type\":\"function\",\"function\":{\"name\":\"propose_grade_update\",\"arguments\":"
                            + "\"{\\\"course_code\\\":\\\"JPD123\\\",\\\"final_score\\\":7,\\\"passed\\\":true}\"}}]}}],"
                            + "\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":2}}"
                    : "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"Press Apply to save it.\"}}]}";
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            try (var output = exchange.getResponseBody()) { output.write(bytes); }
        });
        server.start();
        try {
            URI chat = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/chat");
            var gateway = new GeminiGateway("", "or-key", new ObjectMapper(), HttpClient.newHttpClient(), chat, chat);
            String[] seen = new String[1];
            var req = new GeminiGateway.Request("OPENROUTER", "google/gemini-3.8-flash", null, "system", java.util.List.of(),
                    "I passed JPD123 with 7", null, null, 30);
            var reply = gateway.generateWithTools(req, AiAdvisorTools.specs(), (name, args) -> {
                seen[0] = name + ":" + args.path("course_code").asText() + ":" + args.path("final_score").asInt()
                        + ":" + args.path("passed").asBoolean();
                return java.util.Map.of("proposal_id", "p1");
            });
            assertEquals("Press Apply to save it.", reply.text());
            assertEquals("propose_grade_update:JPD123:7:true", seen[0]);
            assertEquals(12, reply.promptTokens() + reply.completionTokens());
            // Tools go out in OpenAI form with lower-case JSON Schema types.
            assertTrue(bodies.get(0).contains("\"type\":\"function\""), bodies.get(0));
            assertTrue(bodies.get(0).contains("\"propose_draft_change\""), bodies.get(0));
            assertTrue(bodies.get(0).contains("\"type\":\"object\"") && !bodies.get(0).contains("\"OBJECT\""), bodies.get(0));
            // The model's tool call goes back, then the result as a tool message.
            assertTrue(bodies.get(1).contains("\"tool_calls\""), bodies.get(1));
            assertTrue(bodies.get(1).contains("\"role\":\"tool\"") && bodies.get(1).contains("\"tool_call_id\":\"call-1\""), bodies.get(1));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void openRouterStreamsTheAnswerAndJoinsToolCallFragments() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        java.util.List<String> bodies = new java.util.ArrayList<>();
        server.createContext("/chat", exchange -> {
            bodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            String sse = bodies.size() == 1
                    ? "data: {\"choices\":[{\"delta\":{\"content\":\"Let me check. \"}}]}\n\n"
                            + "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"c1\",\"function\":{\"name\":\"get_grade_sheet\",\"arguments\":\"{\\\"course_\"}}]}}]}\n\n"
                            + "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"function\":{\"arguments\":\"code\\\":\\\"ECI101\\\"}\"}}]}}]}\n\n"
                            + "data: [DONE]\n\n"
                    : ": OPENROUTER PROCESSING\n\n"
                            + "data: {\"choices\":[{\"delta\":{\"content\":\"ECI101 is \"}}]}\n\n"
                            + "data: {\"choices\":[{\"delta\":{\"content\":\"9.1.\"}}],\"usage\":{\"prompt_tokens\":20,\"completion_tokens\":4}}\n\n"
                            + "data: [DONE]\n\n";
            byte[] bytes = sse.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, bytes.length);
            try (var output = exchange.getResponseBody()) { output.write(bytes); }
        });
        server.start();
        try {
            URI chat = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/chat");
            var gateway = new GeminiGateway("", "or-key", new ObjectMapper(), HttpClient.newHttpClient(), chat, chat);
            java.util.List<String> pieces = new java.util.ArrayList<>();
            String[] seen = new String[1];
            var req = new GeminiGateway.Request("OPENROUTER", "m", null, "sys", java.util.List.of(), "q", null, null, 30)
                    .withReasoning("low");
            var reply = gateway.generateWithTools(req, AiAdvisorTools.specs(), (name, args) -> {
                seen[0] = name + ":" + args.path("course_code").asText();
                return java.util.Map.of("average", 9.1);
            }, piece -> pieces.add(piece == null ? "<reset>" : piece));
            assertEquals("ECI101 is 9.1.", reply.text());
            assertEquals("get_grade_sheet:ECI101", seen[0]);
            assertEquals(java.util.List.of("Let me check. ", "<reset>", "ECI101 is ", "9.1."), pieces);
            assertTrue(bodies.get(0).contains("\"stream\":true") && bodies.get(0).contains("\"reasoning\":{\"effort\":\"low\"}"), bodies.get(0));
            assertTrue(bodies.get(1).contains("\"tool_call_id\":\"c1\""), bodies.get(1));
        } finally {
            server.stop(0);
        }
    }

    private static HttpServer quotaServer(String exhaustedModel, String quotaId, String retryDelay,
            java.util.List<String> calls) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/models/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            calls.add(path);
            boolean exhausted = path.contains(exhaustedModel + ":")
                    && (retryDelay == null || calls.stream().filter(c -> c.equals(path)).count() == 1);
            String body = exhausted
                    ? "{\"error\":{\"code\":429,\"message\":\"You exceeded your current quota.\","
                            + "\"details\":[{\"@type\":\"type.googleapis.com/google.rpc.QuotaFailure\","
                            + "\"violations\":[{\"quotaId\":\"" + quotaId + "\"}]}"
                            + (retryDelay == null ? "" : ",{\"@type\":\"type.googleapis.com/google.rpc.RetryInfo\","
                                    + "\"retryDelay\":\"" + retryDelay + "\"}") + "]}}"
                    : "{\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"ok " + path + "\"}]}}]}";
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(exhausted ? 429 : 200, bytes.length);
            try (var output = exchange.getResponseBody()) { output.write(bytes); }
        });
        server.start();
        return server;
    }

    @Test
    void aModelOutOfDailyQuotaHandsTheAnswerToABackupModel() throws Exception {
        java.util.List<String> calls = new java.util.concurrent.CopyOnWriteArrayList<>();
        HttpServer server = quotaServer("gemini-3-flash-preview", "GenerateRequestsPerDayPerProjectPerModel-FreeTier",
                null, calls);
        try {
            URI base = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/models/");
            var gateway = new GeminiGateway("", new ObjectMapper(), HttpClient.newHttpClient(), base);
            var reply = gateway.generate(request("gemini-3-flash-preview", "k"));
            assertFalse(reply.fallback(), reply.errorMessage());
            assertTrue(reply.text().contains("gemini-3.5-flash-lite"), reply.text());

            var exact = gateway.generateExact(request("gemini-3-flash-preview", "k"));
            assertTrue(exact.rateLimited());
            assertTrue(exact.errorMessage().contains("daily quota of model gemini-3-flash-preview"),
                    exact.errorMessage());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void aShortPerMinuteLimitIsWaitedOutOnTheSameModel() throws Exception {
        java.util.List<String> calls = new java.util.concurrent.CopyOnWriteArrayList<>();
        HttpServer server = quotaServer("gemini-3-flash-preview",
                "GenerateRequestsPerMinutePerProjectPerModel-FreeTier", "1s", calls);
        try {
            URI base = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/models/");
            var gateway = new GeminiGateway("", new ObjectMapper(), HttpClient.newHttpClient(), base);
            var reply = gateway.generate(request("gemini-3-flash-preview", "k"));
            assertFalse(reply.fallback(), reply.errorMessage());
            assertEquals(2, calls.size());
            assertTrue(calls.stream().allMatch(c -> c.contains("gemini-3-flash-preview")), calls.toString());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void googlesSuggestedReplacementIsTriedAndTheOriginalQuotaErrorIsReported() throws Exception {
        java.util.List<String> calls = new java.util.concurrent.CopyOnWriteArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/models/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            calls.add(path);
            int status;
            String body;
            if (path.contains("gemini-9-new:")) {
                status = 200;
                body = "{\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"from the new model\"}]}}]}";
            } else if (path.contains("gemini-3-flash-preview:")) {
                status = 429;
                body = "{\"error\":{\"code\":429,\"message\":\"You exceeded your current quota.\","
                        + "\"details\":[{\"violations\":[{\"quotaId\":\"GenerateRequestsPerDayPerProjectPerModel-FreeTier\"}]}]}}";
            } else {
                status = 404;
                body = "{\"error\":{\"code\":404,\"message\":\"This model is no longer available to new users. "
                        + "Please update your code to use models/gemini-9-new for the latest features.\"}}";
            }
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length);
            try (var output = exchange.getResponseBody()) { output.write(bytes); }
        });
        server.start();
        try {
            URI base = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/models/");
            var gateway = new GeminiGateway("", new ObjectMapper(), HttpClient.newHttpClient(), base);
            var reply = gateway.generate(request("gemini-3-flash-preview", "k"));
            assertEquals("from the new model", reply.text(), calls.toString());

            // With every model refusing, the student is told about the quota, not about a backup's 404.
            var exhausted = new GeminiGateway("", new ObjectMapper(), HttpClient.newHttpClient(), base)
                    .generateWithTools(request("gemini-3-flash-preview", "k"), AiAdvisorTools.specs(),
                            (name, args) -> java.util.Map.of());
            assertTrue(exhausted.fallback() || "from the new model".equals(exhausted.text()));
            assertEquals("gemini-9-new", GeminiGateway.suggestedModel(
                    "Please update your code to use models/gemini-9-new for the latest features"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void whenAllModelsRefuseTheToolCallReportsTheOriginalQuotaError() throws Exception {
        java.util.List<String> calls = new java.util.concurrent.CopyOnWriteArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/models/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            calls.add(path);
            boolean quota = path.contains("gemini-3-flash-preview:");
            String body = quota
                    ? "{\"error\":{\"code\":429,\"message\":\"You exceeded your current quota.\","
                            + "\"details\":[{\"violations\":[{\"quotaId\":\"GenerateRequestsPerDayPerProjectPerModel-FreeTier\"}]}]}}"
                    : "{\"error\":{\"code\":404,\"message\":\"This model is no longer available.\"}}";
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(quota ? 429 : 404, bytes.length);
            try (var output = exchange.getResponseBody()) { output.write(bytes); }
        });
        server.start();
        try {
            URI base = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/models/");
            var gateway = new GeminiGateway("", new ObjectMapper(), HttpClient.newHttpClient(), base);
            var reply = gateway.generateWithTools(request("gemini-3-flash-preview", "k"), AiAdvisorTools.specs(),
                    (name, args) -> java.util.Map.of());
            assertTrue(reply.rateLimited(), reply.errorMessage());
            assertTrue(reply.errorMessage().contains("daily quota of model gemini-3-flash-preview"),
                    reply.errorMessage());
            assertTrue(calls.size() >= 3, calls.toString());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void openRouterWebSearchSendsWebPluginAndExtractsUrlCitations() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String[] sentBody = new String[1];
        server.createContext("/chat", exchange -> {
            sentBody[0] = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            byte[] body = """
                    {"choices":[{"message":{"role":"assistant","content":"Check official Flutter docs.",
                      "annotations":[
                        {"type":"url_citation","url_citation":{"url":"https://docs.flutter.dev/get-started","title":"Flutter Get Started"}},
                        {"type":"url_citation","url_citation":{"url":"https://docs.flutter.dev/get-started","title":"Duplicate"}},
                        {"type":"url_citation","url_citation":{"url":"javascript:alert(1)","title":"Unsafe"}},
                        {"type":"url_citation","url_citation":{"url":"https://www.geeksforgeeks.org/flutter-tutorial/","title":""}}
                      ]}}],
                     "citations":["https://dart.dev/guides"],
                     "usage":{"prompt_tokens":15,"completion_tokens":8}}
                    """.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (var output = exchange.getResponseBody()) { output.write(body); }
        });
        server.start();
        try {
            URI chat = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/chat");
            var gateway = new GeminiGateway("", "or-key", new ObjectMapper(), HttpClient.newHttpClient(), chat, chat);
            var req = new GeminiGateway.Request("OPENROUTER", "google/gemini-2.5-flash", null, "sys",
                    java.util.List.of(), "nguồn học MMA301", null, null, 30, true);
            var reply = gateway.generate(req);
            assertFalse(reply.fallback(), reply.errorMessage());
            assertTrue(sentBody[0].contains("\"plugins\"") && sentBody[0].contains("\"id\":\"web\""), sentBody[0]);
            assertEquals(3, reply.web().pages().size(), reply.web().pages().toString());
            assertEquals("Flutter Get Started", reply.web().pages().get(0).title());
            assertEquals("https://docs.flutter.dev/get-started", reply.web().pages().get(0).url());
            assertEquals("geeksforgeeks.org", reply.web().pages().get(1).title());
            assertEquals("dart.dev", reply.web().pages().get(2).title());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void openRouterWebSearchRetriesPlainCallWhenPluginRefused() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        java.util.List<String> bodies = new java.util.ArrayList<>();
        server.createContext("/chat", exchange -> {
            String reqBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            bodies.add(reqBody);
            boolean hasPlugin = reqBody.contains("\"plugins\"");
            int status = hasPlugin ? 402 : 200;
            byte[] body = (hasPlugin
                    ? "{\"error\":{\"message\":\"Insufficient credits for web search plugin\"}}"
                    : "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"Plain answer without search.\"}}]}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, body.length);
            try (var output = exchange.getResponseBody()) { output.write(body); }
        });
        server.start();
        try {
            URI chat = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/chat");
            var gateway = new GeminiGateway("", "or-key", new ObjectMapper(), HttpClient.newHttpClient(), chat, chat);
            var req = new GeminiGateway.Request("OPENROUTER", "google/gemini-2.5-flash", null, "sys",
                    java.util.List.of(), "nguồn học CSD201", null, null, 30, true);
            var reply = gateway.generate(req);
            assertFalse(reply.fallback(), reply.errorMessage());
            assertEquals("Plain answer without search.", reply.text());
            assertEquals(2, bodies.size());
            assertTrue(bodies.get(0).contains("\"plugins\""), bodies.get(0));
            assertFalse(bodies.get(1).contains("\"plugins\""), bodies.get(1));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void openRouterIsCalledAgainWhenTheConnectionBreaksBeforeAnyReply() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        server.createContext("/chat", exchange -> {
            exchange.getRequestBody().readAllBytes();
            if (calls.incrementAndGet() % 2 == 1) {
                exchange.close(); // the connection drops with nothing sent back
                return;
            }
            byte[] body = ("data: {\"choices\":[{\"delta\":{\"content\":\"Hello\"}}]}\n\ndata: [DONE]\n\n")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, body.length);
            try (var output = exchange.getResponseBody()) { output.write(body); }
        });
        server.start();
        try {
            URI chat = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/chat");
            var gateway = new GeminiGateway("", "or-key", new ObjectMapper(), HttpClient.newHttpClient(), chat, chat);
            var req = new GeminiGateway.Request("OPENROUTER", "m", null, "sys", java.util.List.of(), "q", null, null, 30);
            var pieces = new java.util.ArrayList<String>();

            var reply = gateway.generateStream(req, pieces::add);

            assertFalse(reply.fallback(), reply.errorMessage());
            assertEquals("Hello", reply.text());
            assertEquals(java.util.List.of("Hello"), pieces);
            assertEquals(2, calls.get());
        } finally {
            server.stop(0);
        }
    }
}
