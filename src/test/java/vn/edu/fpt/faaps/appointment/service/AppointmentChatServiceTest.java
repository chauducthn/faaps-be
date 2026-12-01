package vn.edu.fpt.faaps.appointment.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.web.server.ResponseStatusException;
import vn.edu.fpt.faaps.ai.service.AppointmentChatAiService;
import vn.edu.fpt.faaps.notification.service.AdminNotificationPublisher;

class AppointmentChatServiceTest {
    private JdbcTemplate jdbc;
    private AdminNotificationPublisher sockets;
    private ApplicationEventPublisher events;
    private AppointmentChatService service;
    private final UUID studentId = UUID.randomUUID();
    private final UUID advisorId = UUID.randomUUID();
    private final UUID sessionId = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        jdbc = new JdbcTemplate(new DriverManagerDataSource(
                "jdbc:h2:mem:appt-chat-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", ""));
        jdbc.execute("CREATE TABLE users(id VARCHAR(36) PRIMARY KEY, full_name VARCHAR(255), avatar_url VARCHAR(500))");
        jdbc.execute("""
                CREATE TABLE advising_sessions(
                  id VARCHAR(36) PRIMARY KEY, student_id VARCHAR(36), advisor_id VARCHAR(36),
                  status VARCHAR(30), consultation_mode VARCHAR(10)
                )
                """);
        jdbc.execute("""
                CREATE TABLE appointment_messages(
                  id VARCHAR(36) PRIMARY KEY, session_id VARCHAR(36), sender_user_id VARCHAR(36),
                  sender_role VARCHAR(10), invoked_by_user_id VARCHAR(36), content TEXT,
                  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
                )
                """);
        jdbc.update("INSERT INTO users VALUES (?, 'Student A', 'https://cdn.example/s.png')", studentId.toString());
        jdbc.update("INSERT INTO users VALUES (?, 'Advisor B', 'https://cdn.example/a.png')", advisorId.toString());
        jdbc.update("INSERT INTO advising_sessions VALUES (?,?,?,'ACCEPTED','CHAT')",
                sessionId.toString(), studentId.toString(), advisorId.toString());
        sockets = mock(AdminNotificationPublisher.class);
        events = mock(ApplicationEventPublisher.class);
        service = new AppointmentChatService(jdbc, sockets, events);
    }

    @Test
    void sendsMessageToBothParticipantsAndTriggersAiEvent() {
        var msg = service.send(sessionId, studentId, "STUDENT", "@AI suggest courses for next term");
        assertEquals("STUDENT", msg.senderRole());
        verify(sockets).notifyAppointment(eq(studentId.toString()), anyMap());
        verify(sockets).notifyAppointment(eq(advisorId.toString()), anyMap());
        verify(events).publishEvent(any(AppointmentChatAiService.Requested.class));
        assertEquals(1, service.messages(sessionId, advisorId, "ADVISOR").size());
    }

    @Test
    void enforcesReadOnlyWhenCompletedAndRateLimitsAi() {
        for (int i = 0; i < 10; i++) {
            service.send(sessionId, studentId, "STUDENT", "@AI question " + i);
        }
        ResponseStatusException rateLimit = assertThrows(ResponseStatusException.class, () ->
                service.send(sessionId, advisorId, "ADVISOR", "@AI question 11"));
        assertEquals(HttpStatus.TOO_MANY_REQUESTS, rateLimit.getStatusCode());

        jdbc.update("UPDATE advising_sessions SET status='COMPLETED' WHERE id=?", sessionId.toString());
        ResponseStatusException readOnly = assertThrows(ResponseStatusException.class, () ->
                service.send(sessionId, studentId, "STUDENT", "Still here?"));
        assertEquals(HttpStatus.CONFLICT, readOnly.getStatusCode());
    }

    @Test
    void notifiesCounterpartOnTyping() {
        service.notifyTyping(sessionId, studentId, "STUDENT", true);
        verify(sockets).notifyAppointment(eq(advisorId.toString()), argThat(payload -> {
            if (!(payload instanceof java.util.Map<?, ?> map)) return false;
            return "typing".equals(map.get("type"))
                    && Boolean.TRUE.equals(map.get("typing"))
                    && "Student A".equals(map.get("senderName"))
                    && "https://cdn.example/s.png".equals(map.get("senderAvatarUrl"));
        }));
    }
}
