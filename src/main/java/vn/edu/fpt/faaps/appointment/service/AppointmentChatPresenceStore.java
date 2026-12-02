package vn.edu.fpt.faaps.appointment.service;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Component;

/**
 * In-memory ephemeral presence store for appointment chat typing and AI streaming state.
 * Backs the HTTP /messages/status fallback so both student and advisor see typing & AI indicators
 * even when WebSocket delivery is unavailable.
 */
@Component
public class AppointmentChatPresenceStore {
    private static final long TYPING_TTL_MS = 4_500L;
    private static final long AI_TTL_MS = 60_000L;

    public record TypingState(String senderRole, String senderName, String senderAvatarUrl, long expiresAtMs) {}

    private static final class AiState {
        boolean typing;
        String messageId;
        final StringBuilder content = new StringBuilder();
        long expiresAtMs;
    }

    private final ConcurrentHashMap<String, TypingState> typingBySessionAndRole = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, AiState> aiBySession = new ConcurrentHashMap<>();

    public void setTyping(UUID sessionId, String role, String name, String avatarUrl, boolean typing) {
        String key = sessionId + ":" + role.toUpperCase();
        if (!typing) {
            typingBySessionAndRole.remove(key);
            return;
        }
        typingBySessionAndRole.put(
                key,
                new TypingState(role.toUpperCase(), name, avatarUrl, Instant.now().toEpochMilli() + TYPING_TTL_MS));
    }

    public void markAiTyping(UUID sessionId, String messageId) {
        AiState state = new AiState();
        state.typing = true;
        state.messageId = messageId;
        state.expiresAtMs = Instant.now().toEpochMilli() + AI_TTL_MS;
        aiBySession.put(sessionId.toString(), state);
    }

    public void appendAiDelta(UUID sessionId, String messageId, String delta) {
        if (delta == null || delta.isEmpty()) return;
        aiBySession.compute(sessionId.toString(), (k, existing) -> {
            AiState state = existing != null && messageId.equals(existing.messageId) ? existing : new AiState();
            state.typing = false;
            state.messageId = messageId;
            state.content.append(delta);
            state.expiresAtMs = Instant.now().toEpochMilli() + AI_TTL_MS;
            return state;
        });
    }

    public void clearAi(UUID sessionId) {
        aiBySession.remove(sessionId.toString());
    }

    public void clearSession(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) return;
        aiBySession.remove(sessionId);
        typingBySessionAndRole.remove(sessionId + ":STUDENT");
        typingBySessionAndRole.remove(sessionId + ":ADVISOR");
    }

    public Map<String, Object> snapshotFor(UUID sessionId, String viewerRole) {
        long now = Instant.now().toEpochMilli();
        String counterpartRole = "STUDENT".equalsIgnoreCase(viewerRole) ? "ADVISOR" : "STUDENT";
        String typingKey = sessionId + ":" + counterpartRole;
        TypingState typing = typingBySessionAndRole.get(typingKey);
        if (typing != null && typing.expiresAtMs() < now) {
            typingBySessionAndRole.remove(typingKey, typing);
            typing = null;
        }

        AiState ai = aiBySession.get(sessionId.toString());
        if (ai != null && ai.expiresAtMs < now) {
            aiBySession.remove(sessionId.toString(), ai);
            ai = null;
        }

        Map<String, Object> out = new LinkedHashMap<>();
        if (typing != null) {
            Map<String, Object> user = new LinkedHashMap<>();
            user.put("senderRole", typing.senderRole());
            user.put("senderName", typing.senderName());
            user.put("senderAvatarUrl", typing.senderAvatarUrl());
            out.put("typingUser", user);
        } else {
            out.put("typingUser", null);
        }
        out.put("aiTyping", ai != null && ai.typing);
        if (ai != null && !ai.typing && !ai.content.isEmpty()) {
            out.put("streamingAiMessage", Map.of("id", ai.messageId, "content", ai.content.toString()));
        } else {
            out.put("streamingAiMessage", null);
        }
        return out;
    }
}
