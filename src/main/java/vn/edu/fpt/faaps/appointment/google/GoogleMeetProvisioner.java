package vn.edu.fpt.faaps.appointment.google;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.server.ResponseStatusException;

@Component
public class GoogleMeetProvisioner {
    private static final Logger log = LoggerFactory.getLogger(GoogleMeetProvisioner.class);
    private static final ZoneId ZONE = ZoneId.of("Asia/Ho_Chi_Minh");
    private static final long DEFAULT_DURATION_MINUTES = 30L;
    private final JdbcTemplate jdbc;
    private final TokenCipher cipher;
    private final RestClient http;
    private final String systemRefreshToken;
    private final boolean sharedCredentialFallback;

    @Autowired
    public GoogleMeetProvisioner(
            JdbcTemplate jdbc,
            TokenCipher cipher,
            @Value("${faaps.google-calendar.system-refresh-token:${FAAPS_GOOGLE_SYSTEM_REFRESH_TOKEN:}}") String systemRefreshToken,
            @Value("${faaps.google-calendar.shared-credential-fallback:true}") boolean sharedCredentialFallback) {
        this(jdbc, cipher, RestClient.create(), systemRefreshToken, sharedCredentialFallback);
    }

    public GoogleMeetProvisioner(JdbcTemplate jdbc, TokenCipher cipher) {
        this(jdbc, cipher, RestClient.create(), "", true);
    }

    GoogleMeetProvisioner(JdbcTemplate jdbc, TokenCipher cipher, RestClient http,
            String systemRefreshToken, boolean sharedCredentialFallback) {
        this.jdbc = jdbc;
        this.cipher = cipher;
        this.http = http;
        this.systemRefreshToken = systemRefreshToken == null ? "" : systemRefreshToken.strip();
        this.sharedCredentialFallback = sharedCredentialFallback;
    }

    public ProvisionedMeeting tryProvision(UUID sessionId, UUID advisorId) {
        try {
            return provision(sessionId, advisorId);
        } catch (ResponseStatusException ex) {
            log.warn("Auto Meet provisioning skipped for session {}: {}", sessionId, ex.getReason());
            return null;
        }
    }

    public boolean hasFallbackCredential() {
        if (!systemRefreshToken.isBlank()) return true;
        if (!sharedCredentialFallback || !cipher.configured()) return false;
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM google_calendar_credentials", Integer.class);
        return count != null && count > 0;
    }

    public ProvisionedMeeting provision(UUID sessionId, UUID advisorId) {
        Credential credential = credential(advisorId);
        if (credential == null) return null;
        try {
            String accessToken = refresh(credential.refreshToken());
            Session session = jdbc.queryForObject("""
                    SELECT s.scheduled_at,s.ended_at,s.agenda,us.email AS student_email,ua.email AS advisor_email
                    FROM advising_sessions s JOIN users us ON us.id=s.student_id JOIN users ua ON ua.id=s.advisor_id
                    WHERE s.id=? AND s.advisor_id=?
                    """, (rs, row) -> {
                LocalDateTime start = rs.getTimestamp("scheduled_at").toLocalDateTime();
                Timestamp endTs = rs.getTimestamp("ended_at");
                LocalDateTime end = endTs != null ? endTs.toLocalDateTime() : start.plusMinutes(DEFAULT_DURATION_MINUTES);
                return new Session(start, end, rs.getString("agenda"), rs.getString("student_email"),
                        rs.getString("advisor_email"));
            }, sessionId.toString(), advisorId.toString());
            String startIso = DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(session.start().atZone(ZONE).toOffsetDateTime());
            String endIso = DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(session.end().atZone(ZONE).toOffsetDateTime());
            Map<String, Object> body = Map.of(
                    "summary", "FAAPS advising appointment",
                    "description", session.agenda() == null ? "Academic advising appointment" : session.agenda(),
                    "start", Map.of("dateTime", startIso, "timeZone", ZONE.getId()),
                    "end", Map.of("dateTime", endIso, "timeZone", ZONE.getId()),
                    "attendees", List.of(Map.of("email", session.advisorEmail()), Map.of("email", session.studentEmail())),
                    "conferenceData", Map.of("createRequest", Map.of("requestId", sessionId.toString(),
                            "conferenceSolutionKey", Map.of("type", "hangoutsMeet"))));
            @SuppressWarnings("unchecked")
            Map<String, Object> event = http.post()
                    .uri("https://www.googleapis.com/calendar/v3/calendars/primary/events?conferenceDataVersion=1&sendUpdates=all")
                    .contentType(MediaType.APPLICATION_JSON)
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
            log.error("Google Meet provisioning failed for session {} (advisor {}): {}", sessionId, advisorId, ex.getMessage(), ex);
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

    Credential credential(UUID advisorId) {
        if (cipher.configured()) {
            Credential personal = jdbc.query("SELECT refresh_token_enc FROM google_calendar_credentials WHERE advisor_id=?",
                    (rs, row) -> new Credential(cipher.decrypt(rs.getString(1))), advisorId.toString())
                    .stream().findFirst().orElse(null);
            if (personal != null) return personal;
        }
        if (!systemRefreshToken.isBlank()) {
            return new Credential(systemRefreshToken);
        }
        if (sharedCredentialFallback && cipher.configured()) {
            return jdbc.query("SELECT refresh_token_enc FROM google_calendar_credentials ORDER BY updated_at DESC LIMIT 1",
                    (rs, row) -> new Credential(cipher.decrypt(rs.getString(1))))
                    .stream().findFirst().orElse(null);
        }
        return null;
    }

    private String refresh(String refreshToken) {
        String clientId = System.getenv().getOrDefault("GOOGLE_CLIENT_ID", "");
        String clientSecret = System.getenv().getOrDefault("GOOGLE_CLIENT_SECRET", "");
        if (clientId.isBlank() || clientSecret.isBlank()) throw new IllegalStateException("Google Calendar OAuth is not configured");
        String form = "client_id=" + enc(clientId) + "&client_secret=" + enc(clientSecret) + "&refresh_token="
                + enc(refreshToken) + "&grant_type=refresh_token";
        @SuppressWarnings("unchecked")
        Map<String, Object> token = http.post().uri("https://oauth2.googleapis.com/token")
                .contentType(MediaType.APPLICATION_FORM_URLENCODED).body(form).retrieve().body(Map.class);
        if (token == null || token.get("access_token") == null) throw new IllegalStateException("Google access token refresh failed");
        return String.valueOf(token.get("access_token"));
    }

    private String enc(String value) { return java.net.URLEncoder.encode(value, java.nio.charset.StandardCharsets.UTF_8); }
    record Credential(String refreshToken) {}
    private record Session(java.time.LocalDateTime start, java.time.LocalDateTime end, String agenda, String studentEmail, String advisorEmail) {}
    public record ProvisionedMeeting(String meetingLink, String eventId) {}
}
