package vn.edu.fpt.faaps.appointment.service;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import vn.edu.fpt.faaps.notification.service.AdminNotificationPublisher;
import vn.edu.fpt.faaps.ai.service.AppointmentChatAiService;

@Service
public class AppointmentChatService {
    static final long CHAT_OPEN_LEAD_MINUTES = 5L;
    private final JdbcTemplate jdbc;
    private final AdminNotificationPublisher sockets;
    private final ApplicationEventPublisher events;
    private final AppointmentChatPresenceStore presence;

    @Autowired
    public AppointmentChatService(JdbcTemplate jdbc, AdminNotificationPublisher sockets,
            ApplicationEventPublisher events, AppointmentChatPresenceStore presence) {
        this.jdbc = jdbc;
        this.sockets = sockets;
        this.events = events;
        this.presence = presence;
    }

    public AppointmentChatService(JdbcTemplate jdbc, AdminNotificationPublisher sockets,
            ApplicationEventPublisher events) {
        this(jdbc, sockets, events, new AppointmentChatPresenceStore());
    }

    public AppointmentChatService(JdbcTemplate jdbc, AdminNotificationPublisher sockets) {
        this(jdbc, sockets, event -> {}, new AppointmentChatPresenceStore());
    }

    public Map<String, Object> status(UUID sessionId, UUID actor, String role) {
        Session session = participant(sessionId, actor, role);
        requireChat(session);
        return presence.snapshotFor(sessionId, role);
    }

    /** Read-only transcript for an administrator; only CHAT appointments have one. */
    public List<Message> messagesForAdmin(UUID sessionId) {
        List<String> modes = jdbc.queryForList("SELECT consultation_mode FROM advising_sessions WHERE id=?",
                String.class, sessionId.toString());
        if (modes.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Appointment not found");
        if (!"CHAT".equalsIgnoreCase(modes.get(0))) return List.of();
        return jdbc.query("""
                SELECT m.id,m.session_id,m.sender_user_id,m.sender_role,m.invoked_by_user_id,m.content,m.created_at,
                       u.full_name AS sender_name, u.avatar_url AS sender_avatar_url
                FROM appointment_messages m LEFT JOIN users u ON u.id=m.sender_user_id
                WHERE m.session_id=? ORDER BY m.created_at ASC, (m.sender_role='AI') ASC LIMIT 500
                """, (rs, row) -> new Message(rs.getString("id"), rs.getString("session_id"),
                rs.getString("sender_user_id"), rs.getString("sender_role"), rs.getString("sender_name"),
                rs.getString("sender_avatar_url"), rs.getString("invoked_by_user_id"), rs.getString("content"),
                rs.getTimestamp("created_at").toInstant().toString()), sessionId.toString());
    }

    public List<Message> messages(UUID sessionId, UUID actor, String role) {
        Session session = participant(sessionId, actor, role);
        requireChat(session);
        return jdbc.query("""
                SELECT m.id,m.session_id,m.sender_user_id,m.sender_role,m.invoked_by_user_id,m.content,m.created_at,
                       u.full_name AS sender_name, u.avatar_url AS sender_avatar_url
                FROM appointment_messages m LEFT JOIN users u ON u.id=m.sender_user_id
                WHERE m.session_id=? ORDER BY m.created_at DESC, (m.sender_role='AI') DESC LIMIT 100
                """, (rs, row) -> new Message(rs.getString("id"), rs.getString("session_id"),
                rs.getString("sender_user_id"), rs.getString("sender_role"), rs.getString("sender_name"),
                rs.getString("sender_avatar_url"), rs.getString("invoked_by_user_id"), rs.getString("content"),
                rs.getTimestamp("created_at").toInstant().toString()),
                sessionId.toString()).stream().sorted(java.util.Comparator.comparing(Message::createdAt)).toList();
    }

    public void notifyTyping(UUID sessionId, UUID actor, String role, boolean typing) {
        Session session = participant(sessionId, actor, role);
        requireChat(session);
        if (!List.of("ACCEPTED", "AWAITING_REPORT").contains(session.status())) {
            return;
        }
        List<String[]> senderRows = jdbc.query(
                "SELECT full_name, avatar_url FROM users WHERE id=?",
                (rs, row) -> new String[] { rs.getString("full_name"), rs.getString("avatar_url") },
                actor.toString());
        String senderName = senderRows.isEmpty() ? null : senderRows.get(0)[0];
        String senderAvatarUrl = senderRows.isEmpty() ? null : senderRows.get(0)[1];
        presence.setTyping(sessionId, role, senderName, senderAvatarUrl, typing);
        Map<String, Object> event = new java.util.LinkedHashMap<>();
        event.put("type", "typing");
        event.put("appointmentId", sessionId.toString());
        event.put("senderUserId", actor.toString());
        event.put("senderRole", role.toUpperCase());
        event.put("senderName", senderName);
        event.put("senderAvatarUrl", senderAvatarUrl);
        event.put("typing", typing);
        String counterpart = actor.toString().equals(session.studentId()) ? session.advisorId() : session.studentId();
        sockets.notifyAppointment(counterpart, event);
    }

    @Transactional
    public Message send(UUID sessionId, UUID actor, String role, String content) {
        Session session = participant(sessionId, actor, role);
        requireChat(session);
        if (!List.of("ACCEPTED", "AWAITING_REPORT").contains(session.status())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "This appointment chat is read-only");
        }
        requireChatWindowOpen(sessionId);
        if (content == null || content.isBlank() || content.length() > 4000) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Message must be between 1 and 4000 characters");
        }
        boolean invokesAi = java.util.regex.Pattern.compile("(?i)(?<!\\w)@AI\\b").matcher(content).find();
        if (invokesAi) {
            java.sql.Timestamp oneHourAgo = java.sql.Timestamp.from(java.time.Instant.now().minus(1, java.time.temporal.ChronoUnit.HOURS));
            Integer used = jdbc.queryForObject("""
                    SELECT COUNT(*) FROM appointment_messages WHERE session_id=? AND sender_role IN ('STUDENT','ADVISOR')
                      AND LOWER(content) LIKE '%@ai%' AND created_at >= ?
                    """, Integer.class, sessionId.toString(), oneHourAgo);
            if (used != null && used >= 10) {
                throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,
                        "AI limit for this appointment has been reached; try again in one hour");
            }
        }
        String id = UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO appointment_messages(id,session_id,sender_user_id,sender_role,content)
                VALUES(?,?,?,?,?)
                """, id, sessionId.toString(), actor.toString(), role.toUpperCase(), content.strip());
        Message message = jdbc.queryForObject("""
                SELECT m.id,m.session_id,m.sender_user_id,m.sender_role,m.invoked_by_user_id,m.content,m.created_at,
                       u.full_name AS sender_name, u.avatar_url AS sender_avatar_url
                FROM appointment_messages m LEFT JOIN users u ON u.id=m.sender_user_id
                WHERE m.id=?
                """, (rs, row) -> new Message(rs.getString("id"), rs.getString("session_id"),
                rs.getString("sender_user_id"), rs.getString("sender_role"), rs.getString("sender_name"),
                rs.getString("sender_avatar_url"), rs.getString("invoked_by_user_id"), rs.getString("content"),
                rs.getTimestamp("created_at").toInstant().toString()), id);
        Map<String, Object> event = Map.of("type", "message", "appointmentId", sessionId.toString(), "message", message);
        presence.setTyping(sessionId, role, null, null, false);
        String counterpart = actor.toString().equals(session.studentId()) ? session.advisorId() : session.studentId();
        sockets.notifyAppointment(actor.toString(), event);
        sockets.notifyAppointment(counterpart, event);
        if (invokesAi) {
            presence.markAiTyping(sessionId, "pending");
            events.publishEvent(new AppointmentChatAiService.Requested(
                    sessionId, UUID.fromString(session.studentId()), actor, content.strip()));
        }
        return message;
    }

    Session participant(UUID id, UUID actor, String role) {
        String normalized = role == null ? "" : role.toUpperCase();
        if (!"STUDENT".equals(normalized) && !"ADVISOR".equals(normalized)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Only appointment participants can access chat");
        }
        List<Session> rows = jdbc.query("""
                SELECT id,student_id,advisor_id,status,consultation_mode FROM advising_sessions WHERE id=?
                """, (rs, row) -> new Session(rs.getString("id"), rs.getString("student_id"),
                rs.getString("advisor_id"), rs.getString("status"), rs.getString("consultation_mode")), id.toString());
        if (rows.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Appointment not found");
        Session session = rows.get(0);
        boolean owner = "STUDENT".equals(normalized) ? actor.toString().equals(session.studentId())
                : actor.toString().equals(session.advisorId());
        if (!owner) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Appointment not found");
        return session;
    }

    /**
     * The chat accepts messages from CHAT_OPEN_LEAD before the start until the close grace after the end. A student
     * message inside this window is what counts as attendance, so the window is enforced here, not only in the UI.
     */
    private void requireChatWindowOpen(UUID sessionId) {
        java.time.Instant now = java.time.Instant.now();
        Integer open = jdbc.queryForObject("""
                SELECT COUNT(*) FROM advising_sessions WHERE id=? AND scheduled_at<=? AND ended_at>=?
                """, Integer.class, sessionId.toString(),
                java.sql.Timestamp.from(now.plus(CHAT_OPEN_LEAD_MINUTES, java.time.temporal.ChronoUnit.MINUTES)),
                java.sql.Timestamp.from(now.minus(AppointmentLifecycleScheduler.CHAT_CLOSE_GRACE_MINUTES,
                        java.time.temporal.ChronoUnit.MINUTES)));
        if (open == null || open == 0) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "The chat is only open around the appointment time");
        }
    }

    void requireChat(Session session) {
        if (!"CHAT".equalsIgnoreCase(session.mode())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Chat is available for CHAT appointments only");
        }
    }

    record Session(String id, String studentId, String advisorId, String status, String mode) {}
    public record Message(String id, String appointmentId, String senderUserId, String senderRole,
            String senderName, String senderAvatarUrl, String invokedByUserId, String content, String createdAt) {}
}
