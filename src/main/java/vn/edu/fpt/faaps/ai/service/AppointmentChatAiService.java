package vn.edu.fpt.faaps.ai.service;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import vn.edu.fpt.faaps.appointment.service.AppointmentChatPresenceStore;
import vn.edu.fpt.faaps.notification.service.AdminNotificationPublisher;

@Service
public class AppointmentChatAiService {
    private static final Logger log = LoggerFactory.getLogger(AppointmentChatAiService.class);
    private final JdbcTemplate jdbc;
    private final GeminiGateway gemini;
    private final AdminNotificationPublisher sockets;
    private final AiSecretStore secrets;
    private final StudentAiChatSupport chatSupport;
    private final AppointmentChatPresenceStore presence;

    @Autowired
    public AppointmentChatAiService(JdbcTemplate jdbc, GeminiGateway gemini,
            AdminNotificationPublisher sockets, AiSecretStore secrets,
            AppointmentChatPresenceStore presence) {
        this.jdbc = jdbc;
        this.gemini = gemini;
        this.sockets = sockets;
        this.secrets = secrets;
        this.presence = presence;
        this.chatSupport = new StudentAiChatSupport(jdbc);
    }

    public AppointmentChatAiService(JdbcTemplate jdbc, GeminiGateway gemini, AdminNotificationPublisher sockets) {
        this(jdbc, gemini, sockets, new AiSecretStore(jdbc), new AppointmentChatPresenceStore());
    }

    public record Requested(UUID sessionId, UUID studentId, UUID invokedByUserId, String question) {}

    /** Each config gets one retry when the model answers with only a provider placeholder. */
    private static final int ATTEMPTS_PER_CONFIG = 2;
    private static final java.util.regex.Pattern PLACEHOLDER_REPLY =
            java.util.regex.Pattern.compile("^\\[[a-z_ -]{1,40}\\]$", java.util.regex.Pattern.CASE_INSENSITIVE);

    /**
     * Providers sometimes return a bare marker such as "[multimodal]" instead of answer text when the model
     * emits a non-text part. Such a reply must never be shown or stored as the AI answer.
     */
    static boolean isPlaceholderReply(String text) {
        return text == null || text.isBlank() || PLACEHOLDER_REPLY.matcher(text.strip()).matches();
    }

    private static boolean usable(GeminiGateway.Reply reply) {
        return !reply.fallback() && !isPlaceholderReply(reply.text());
    }

    @Async
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void answer(Requested request) {
        String sessionId = request.sessionId().toString();
        List<String[]> participants = jdbc.query("SELECT student_id,advisor_id,status,consultation_mode FROM advising_sessions WHERE id=?",
                (rs, row) -> new String[] {rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4)}, sessionId);
        if (participants.isEmpty() || !"CHAT".equals(participants.get(0)[3])
                || !List.of("ACCEPTED", "AWAITING_REPORT").contains(participants.get(0)[2])) return;
        String[] users = participants.get(0);
        String id = UUID.randomUUID().toString();
        presence.markAiTyping(request.sessionId(), id);
        publish(users, Map.of("type", "ai_typing", "appointmentId", sessionId, "messageId", id));
        String answer = "AI hiện không khả dụng. Vui lòng thử lại sau.";
        java.util.concurrent.atomic.AtomicBoolean streamedAny = new java.util.concurrent.atomic.AtomicBoolean(false);
        java.util.function.Consumer<String> onDelta = delta -> {
            if (delta == null) {
                if (streamedAny.getAndSet(false)) {
                    presence.markAiTyping(request.sessionId(), id);
                    publish(users, Map.of("type", "ai_reset", "appointmentId", sessionId, "messageId", id));
                }
                return;
            }
            if (delta.isEmpty()) return;
            streamedAny.set(true);
            presence.appendAiDelta(request.sessionId(), id, delta);
            publish(users, Map.of(
                    "type", "ai_delta",
                    "appointmentId", sessionId,
                    "messageId", id,
                    "delta", delta));
        };
        try {
            String context = new AiAcademicContextBuilder(jdbc).buildStudentContext(request.studentId(), null, request.question());
            List<GeminiGateway.Turn> history = jdbc.query("""
                    SELECT sender_role,content FROM (
                      SELECT sender_role,content,created_at,id FROM appointment_messages
                      WHERE session_id=? ORDER BY created_at DESC,id DESC LIMIT 20
                    ) recent ORDER BY created_at,id
                    """, (rs, row) -> new GeminiGateway.Turn(
                    "AI".equals(rs.getString(1)) ? "assistant" : "user", rs.getString(2)), sessionId)
                    .stream().filter(t -> !("assistant".equals(t.role()) && isPlaceholderReply(t.content()))).toList();
            String systemPrompt = "You are an academic advising assistant in a shared chat. Answer the @AI request for both "
                    + "student and advisor. Use the student's real academic context. Be concise, state uncertainty, "
                    + "and do not claim to make changes to records." + context;
            List<StudentAiChatSupport.AiConfigModel> configs = chatSupport.getActiveChatConfigs();
            GeminiGateway.Reply reply = GeminiGateway.Reply.unavailable();
            List<GeminiGateway.Request> attempts = new java.util.ArrayList<>();
            if (configs.isEmpty()) {
                attempts.add(new GeminiGateway.Request(
                        "GEMINI", "gemini-3-flash-preview", null,
                        systemPrompt, history, request.question(), 0.3, 1024, 45));
            }
            for (StudentAiChatSupport.AiConfigModel cfg : configs) {
                attempts.add(new GeminiGateway.Request(
                        cfg.provider(), cfg.modelName(), secrets.findRawKey(cfg.id()),
                        systemPrompt, history, request.question(),
                        cfg.temperature(), cfg.maxTokens(), cfg.timeoutSeconds()));
            }
            outer:
            for (GeminiGateway.Request attempt : attempts) {
                for (int i = 0; i < ATTEMPTS_PER_CONFIG; i++) {
                    if (streamedAny.getAndSet(false)) {
                        presence.markAiTyping(request.sessionId(), id);
                        publish(users, Map.of("type", "ai_reset", "appointmentId", sessionId, "messageId", id));
                    }
                    reply = gemini.generateStream(attempt, onDelta);
                    if (usable(reply)) break outer;
                    // A hard failure (HTTP error, timeout) will not improve on an immediate retry; move on.
                    if (reply.fallback()) break;
                    log.warn("Appointment AI placeholder reply for {} from {}: {}", sessionId, attempt.model(), reply.text());
                }
            }
            if (usable(reply)) {
                answer = reply.text();
            } else {
                if (streamedAny.getAndSet(false)) {
                    publish(users, Map.of("type", "ai_reset", "appointmentId", sessionId, "messageId", id));
                }
                log.warn("Appointment AI fallback for {}: status={} error={}",
                        sessionId, reply.httpStatus(), reply.errorMessage());
            }
        } catch (Exception ex) {
            if (streamedAny.getAndSet(false)) {
                publish(users, Map.of("type", "ai_reset", "appointmentId", sessionId, "messageId", id));
            }
            log.warn("Appointment AI reply failed for {}: {}", sessionId, ex.getMessage());
        }
        presence.clearAi(request.sessionId());
        jdbc.update("""
                INSERT INTO appointment_messages(id,session_id,sender_user_id,sender_role,invoked_by_user_id,content)
                VALUES(?,?,NULL,'AI',?,?)
                """, id, sessionId, request.invokedByUserId().toString(), answer);
        Map<String, Object> message = new java.util.LinkedHashMap<>();
        message.put("id", id);
        message.put("appointmentId", sessionId);
        message.put("senderUserId", null);
        message.put("senderRole", "AI");
        message.put("senderName", "AI");
        message.put("senderAvatarUrl", null);
        message.put("invokedByUserId", request.invokedByUserId().toString());
        message.put("content", answer);
        message.put("createdAt", java.time.Instant.now().toString());
        publish(users, Map.of("type", "message", "appointmentId", sessionId, "message", message));
    }

    private void publish(String[] users, Object event) {
        sockets.notifyAppointment(users[0], event);
        sockets.notifyAppointment(users[1], event);
    }
}
