package vn.edu.fpt.faaps.appointment.google;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestClient;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.http.HttpStatus;
import org.springframework.web.servlet.view.RedirectView;
import vn.edu.fpt.faaps.auth.model.AuthSession;

@RestController
@RequestMapping("/api/advisor/google-calendar")
public class GoogleCalendarOAuthController {
    private static final String SCOPE = "openid email https://www.googleapis.com/auth/calendar.events";
    private final JdbcTemplate jdbc;
    private final StringRedisTemplate redis;
    private final TokenCipher cipher;
    private final GoogleMeetProvisioner meetProvisioner;
    private final RestClient http = RestClient.create();
    private final String clientId;
    private final String clientSecret;
    private final String callbackUrl;
    private final String frontendUrl;

    public GoogleCalendarOAuthController(JdbcTemplate jdbc, StringRedisTemplate redis, TokenCipher cipher,
            GoogleMeetProvisioner meetProvisioner,
            @Value("${GOOGLE_CLIENT_ID:}") String clientId,
            @Value("${GOOGLE_CLIENT_SECRET:}") String clientSecret,
            @Value("${faaps.google-calendar.callback-url:http://localhost:8080/api/advisor/google-calendar/callback}") String callbackUrl,
            @Value("${faaps.frontend-url:http://localhost:5173}") String frontendUrl) {
        this.jdbc = jdbc; this.redis = redis; this.cipher = cipher; this.meetProvisioner = meetProvisioner;
        this.clientId = clientId; this.clientSecret = clientSecret; this.callbackUrl = callbackUrl;
        this.frontendUrl = frontendUrl.replaceAll("/$", "");
    }

    @GetMapping("/status")
    public Map<String, Object> status(@AuthenticationPrincipal AuthSession advisor) {
        var rows = jdbc.query("SELECT google_email FROM google_calendar_credentials WHERE advisor_id=?",
                (rs, row) -> rs.getString(1), advisor.id().toString());
        return Map.of("configured", configured(), "connected", !rows.isEmpty(),
                "fallbackAvailable", configured() && meetProvisioner.hasFallbackCredential(),
                "googleEmail", rows.isEmpty() ? "" : rows.get(0));
    }

    @GetMapping("/connect")
    public Map<String, String> connect(@AuthenticationPrincipal AuthSession advisor) {
        if (!configured()) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Google Calendar is not configured");
        String nonce = UUID.randomUUID().toString();
        redis.opsForValue().set("faaps:google-calendar:oauth:" + nonce, advisor.id().toString(), Duration.ofMinutes(10));
        String url = "https://accounts.google.com/o/oauth2/v2/auth?client_id=" + enc(clientId)
                + "&redirect_uri=" + enc(callbackUrl) + "&response_type=code&scope=" + enc(SCOPE)
                + "&access_type=offline&prompt=consent&state=" + enc(nonce);
        return Map.of("authUrl", url);
    }

    @GetMapping("/callback")
    public RedirectView callback(@RequestParam(required = false) String code,
            @RequestParam(required = false) String state) {
        if (code == null || code.isBlank() || state == null || state.isBlank()) return redirect("error");
        String advisorId = redis.opsForValue().getAndDelete("faaps:google-calendar:oauth:" + state);
        if (advisorId == null || !configured()) return redirect("error");
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> tokens = http.post().uri("https://oauth2.googleapis.com/token")
                    .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                    .body("code=" + enc(code) + "&client_id=" + enc(clientId) + "&client_secret=" + enc(clientSecret)
                            + "&redirect_uri=" + enc(callbackUrl) + "&grant_type=authorization_code")
                    .retrieve().body(Map.class);
            if (tokens == null || tokens.get("refresh_token") == null || tokens.get("access_token") == null)
                return redirect("error");
            @SuppressWarnings("unchecked")
            Map<String, Object> profile = http.get().uri("https://openidconnect.googleapis.com/v1/userinfo")
                    .header("Authorization", "Bearer " + tokens.get("access_token")).retrieve().body(Map.class);
            if (profile == null || profile.get("email") == null) return redirect("error");
            jdbc.update("""
                    INSERT INTO google_calendar_credentials(advisor_id,google_email,refresh_token_enc,scope)
                    VALUES(?,?,?,?) ON DUPLICATE KEY UPDATE google_email=VALUES(google_email),
                      refresh_token_enc=VALUES(refresh_token_enc),scope=VALUES(scope),updated_at=CURRENT_TIMESTAMP
                    """, advisorId, String.valueOf(profile.get("email")),
                    cipher.encrypt(String.valueOf(tokens.get("refresh_token"))), SCOPE);
            return redirect("connected");
        } catch (Exception ex) {
            return redirect("error");
        }
    }

    @DeleteMapping
    public Map<String, Boolean> disconnect(@AuthenticationPrincipal AuthSession advisor) {
        var rows = jdbc.query("SELECT refresh_token_enc FROM google_calendar_credentials WHERE advisor_id=?",
                (rs, row) -> rs.getString(1), advisor.id().toString());
        if (!rows.isEmpty() && cipher.configured()) {
            try {
                http.post().uri("https://oauth2.googleapis.com/revoke")
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .body("token=" + enc(cipher.decrypt(rows.get(0)))).retrieve().toBodilessEntity();
            } catch (Exception ignored) { /* Local credentials are still removed. */ }
        }
        jdbc.update("DELETE FROM google_calendar_credentials WHERE advisor_id=?", advisor.id().toString());
        return Map.of("disconnected", true);
    }

    private boolean configured() { return !clientId.isBlank() && !clientSecret.isBlank() && cipher.configured(); }
    private RedirectView redirect(String result) { return new RedirectView(frontendUrl + "/advisor/advising-requests?google=" + result); }
    private String enc(String value) { return URLEncoder.encode(value, StandardCharsets.UTF_8); }
}
