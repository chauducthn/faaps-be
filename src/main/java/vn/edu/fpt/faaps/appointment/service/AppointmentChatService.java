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
    private final JdbcTemplate jdbc;
    private final AdminNotificationPublisher sockets;
    private final ApplicationEventPublisher events;

    @Autowired
    public AppointmentChatService(JdbcTemplate jdbc, AdminNotificationPublisher sockets,
            ApplicationEventPublisher events) {
        this.jdbc = jdbc;
        this.sockets = sockets;
        this.events = events;
    }

    public AppointmentChatService(JdbcTemplate jdbc, AdminNotificationPublisher sockets) {
        this(jdbc, sockets, event -> {});
    }

    public List<Message> messages(UUID sessionId, UUID actor, String role) {
        Session session = participant(sessionId, actor, role);
        requireChat(session);
        return jdbc.query("""
                SELECT m.id,m.session_id,m.sender_user_id,m.sender_role,m.invoked_by_user_id,m.content,m.created_at,
                       u.full_name AS sender_name
                FROM appointment_messages m LEFT JOIN users u ON u.id=m.sender_user_id
                WHERE m.session_id=? ORDER BY m.created_at DESC LIMIT 100
                """, (rs, row) -> new Message(rs.getString("id"), rs.getString("session_id"),
                rs.getString("sender_user_id"), rs.getString("sender_role"), rs.getString("sender_name"),
                rs.getString("invoked_by_user_id"), rs.getString("content"), rs.getTimestamp("created_at").toString()),
                sessionId.toString()).stream().sorted(java.util.Comparator.comparing(Message::createdAt)).toList();
    }

    @Transactional
    public Message send(UUID sessionId, UUID actor, String role, String content) {
        Session session = participant(sessionId, actor, role);
        requireChat(session);
        if (!List.of("ACCEPTED", "AWAITING_REPORT").contains(session.status())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "This appointment chat is read-only");
        }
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
                       u.full_name AS sender_name FROM appointment_messages m LEFT JOIN users u ON u.id=m.sender_user_id
                WHERE m.id=?
                """, (rs, row) -> new Message(rs.getString("id"), rs.getString("session_id"),
                rs.getString("sender_user_id"), rs.getString("sender_role"), rs.getString("sender_name"),
                rs.getString("invoked_by_user_id"), rs.getString("content"), rs.getTimestamp("created_at").toString()), id);
        Map<String, Object> event = Map.of("type", "message", "appointmentId", sessionId.toString(), "message", message);
        String counterpart = actor.toString().equals(session.studentId()) ? session.advisorId() : session.studentId();
        sockets.notifyAppointment(actor.toString(), event);
        sockets.notifyAppointment(counterpart, event);
        if (invokesAi) events.publishEvent(new AppointmentChatAiService.Requested(
                sessionId, UUID.fromString(session.studentId()), actor, content.strip()));
        return message;
    }

    private Session participant(UUID id, UUID actor, String role) {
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

    private void requireChat(Session session) {
        if (!"CHAT".equalsIgnoreCase(session.mode())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Chat is available for CHAT appointments only");
        }
    }

    private record Session(String id, String studentId, String advisorId, String status, String mode) {}
    public record Message(String id, String appointmentId, String senderUserId, String senderRole,
            String senderName, String invokedByUserId, String content, String createdAt) {}
}
