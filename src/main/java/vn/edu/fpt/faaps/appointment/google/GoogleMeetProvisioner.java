package vn.edu.fpt.faaps.appointment.google;

import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.server.ResponseStatusException;

@Component
public class GoogleMeetProvisioner {
    private static final ZoneId ZONE = ZoneId.of("Asia/Ho_Chi_Minh");
    private final JdbcTemplate jdbc;
    private final TokenCipher cipher;
    private final RestClient http = RestClient.create();

    public GoogleMeetProvisioner(JdbcTemplate jdbc, TokenCipher cipher) { this.jdbc = jdbc; this.cipher = cipher; }

    public ProvisionedMeeting provision(UUID sessionId, UUID advisorId) {
        Credential credential = credential(advisorId);
        if (credential == null) return null;
        try {
            String accessToken = refresh(credential.refreshToken());
            Session session = jdbc.queryForObject("""
                    SELECT s.scheduled_at,s.ended_at,s.agenda,us.email AS student_email,ua.email AS advisor_email
                    FROM advising_sessions s JOIN users us ON us.id=s.student_id JOIN users ua ON ua.id=s.advisor_id
                    WHERE s.id=? AND s.advisor_id=?
                    """, (rs, row) -> new Session(rs.getTimestamp("scheduled_at").toLocalDateTime(),
                    rs.getTimestamp("ended_at").toLocalDateTime(), rs.getString("agenda"), rs.getString("student_email"),
                    rs.getString("advisor_email")), sessionId.toString(), advisorId.toString());
            Map<String, Object> body = Map.of(
                    "summary", "FAAPS advising appointment",
                    "description", session.agenda() == null ? "Academic advising appointment" : session.agenda(),
                    "start", Map.of("dateTime", session.start().atZone(ZONE).toOffsetDateTime().toString(), "timeZone", ZONE.getId()),
                    "end", Map.of("dateTime", session.end().atZone(ZONE).toOffsetDateTime().toString(), "timeZone", ZONE.getId()),
                    "attendees", List.of(Map.of("email", session.advisorEmail()), Map.of("email", session.studentEmail())),
                    "conferenceData", Map.of("createRequest", Map.of("requestId", sessionId.toString(),
                            "conferenceSolutionKey", Map.of("type", "hangoutsMeet"))));
            @SuppressWarnings("unchecked")
            Map<String, Object> event = http.post()
                    .uri("https://www.googleapis.com/calendar/v3/calendars/primary/events?conferenceDataVersion=1&sendUpdates=all")
                    .header("Authorization", "Bearer " + accessToken).body(body).retrieve().body(Map.class);
            if (event == null || event.get("hangoutLink") == null || event.get("id") == null) {
                throw new IllegalStateException("Google did not return a Meet link");
            }
            String link = String.valueOf(event.get("hangoutLink"));
            String eventId = String.valueOf(event.get("id"));
            jdbc.update("UPDATE advising_sessions SET meeting_link=?,meeting_link_source='GOOGLE',google_event_id=? WHERE id=?",
                    link, eventId, sessionId.toString());
            return new ProvisionedMeeting(link, eventId);
        } catch (ResponseStatusException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "MEET_LINK_REQUIRED", ex);
        }
    }

    public void delete(UUID sessionId, UUID advisorId) {
        Credential credential = credential(advisorId);
        List<String> ids = jdbc.query("SELECT google_event_id FROM advising_sessions WHERE id=? AND advisor_id=? AND google_event_id IS NOT NULL",
                (rs, row) -> rs.getString(1), sessionId.toString(), advisorId.toString());
        if (credential == null || ids.isEmpty()) return;
        try {
            http.delete().uri("https://www.googleapis.com/calendar/v3/calendars/primary/events/" + ids.get(0)
                    + "?sendUpdates=all").header("Authorization", "Bearer " + refresh(credential.refreshToken()))
                    .retrieve().toBodilessEntity();
        } catch (Exception ignored) { /* Cancellation remains valid if Calendar is unavailable. */ }
    }

    private Credential credential(UUID advisorId) {
        if (!cipher.configured()) return null;
        return jdbc.query("SELECT refresh_token_enc FROM google_calendar_credentials WHERE advisor_id=?",
                (rs, row) -> new Credential(cipher.decrypt(rs.getString(1))), advisorId.toString())
                .stream().findFirst().orElse(null);
    }

    private String refresh(String refreshToken) {
        String clientId = System.getenv().getOrDefault("GOOGLE_CLIENT_ID", "");
        String clientSecret = System.getenv().getOrDefault("GOOGLE_CLIENT_SECRET", "");
        if (clientId.isBlank() || clientSecret.isBlank()) throw new IllegalStateException("Google Calendar OAuth is not configured");
        String form = "client_id=" + enc(clientId) + "&client_secret=" + enc(clientSecret) + "&refresh_token="
                + enc(refreshToken) + "&grant_type=refresh_token";
        @SuppressWarnings("unchecked")
        Map<String, Object> token = http.post().uri("https://oauth2.googleapis.com/token")
                .header("Content-Type", "application/x-www-form-urlencoded").body(form).retrieve().body(Map.class);
        if (token == null || token.get("access_token") == null) throw new IllegalStateException("Google access token refresh failed");
        return String.valueOf(token.get("access_token"));
    }

    private String enc(String value) { return java.net.URLEncoder.encode(value, java.nio.charset.StandardCharsets.UTF_8); }
    private record Credential(String refreshToken) {}
    private record Session(java.time.LocalDateTime start, java.time.LocalDateTime end, String agenda, String studentEmail, String advisorEmail) {}
    public record ProvisionedMeeting(String meetingLink, String eventId) {}
}
