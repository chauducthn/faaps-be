package vn.edu.fpt.faaps.appointment.google;

import static org.junit.jupiter.api.Assertions.*;

import java.util.Base64;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.web.client.RestClient;

class GoogleMeetProvisionerTest {
    private JdbcTemplate jdbc;
    private TokenCipher cipher;
    private final UUID advisorA = UUID.randomUUID();
    private final UUID advisorB = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        jdbc = new JdbcTemplate(new DriverManagerDataSource(
                "jdbc:h2:mem:gmeet-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", ""));
        jdbc.execute("""
                CREATE TABLE google_calendar_credentials(
                  advisor_id VARCHAR(36) PRIMARY KEY,
                  google_email VARCHAR(255) NOT NULL,
                  refresh_token_enc TEXT NOT NULL,
                  scope VARCHAR(500),
                  connected_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
                  updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
                )
                """);
        byte[] keyBytes = new byte[32];
        for (int i = 0; i < keyBytes.length; i++) keyBytes[i] = (byte) (i + 1);
        cipher = new TokenCipher(Base64.getEncoder().encodeToString(keyBytes));
    }

    @Test
    void prefersPersonalCredentialOverSystemAndSharedFallback() {
        jdbc.update("""
                INSERT INTO google_calendar_credentials(advisor_id, google_email, refresh_token_enc, scope)
                VALUES (?, 'a@fpt.edu.vn', ?, 'calendar')
                """, advisorA.toString(), cipher.encrypt("personal-token-a"));
        jdbc.update("""
                INSERT INTO google_calendar_credentials(advisor_id, google_email, refresh_token_enc, scope)
                VALUES (?, 'b@fpt.edu.vn', ?, 'calendar')
                """, advisorB.toString(), cipher.encrypt("personal-token-b"));

        GoogleMeetProvisioner provisioner = new GoogleMeetProvisioner(
                jdbc, cipher, RestClient.create(), "system-fallback-token", true);

        assertEquals("personal-token-a", provisioner.credential(advisorA).refreshToken());
        assertEquals("personal-token-b", provisioner.credential(advisorB).refreshToken());
    }

    @Test
    void usesSystemRefreshTokenWhenAdvisorNotConnected() {
        GoogleMeetProvisioner provisioner = new GoogleMeetProvisioner(
                jdbc, cipher, RestClient.create(), "system-fallback-token", true);

        assertTrue(provisioner.hasFallbackCredential());
        assertEquals("system-fallback-token", provisioner.credential(advisorA).refreshToken());
    }

    @Test
    void fallsBackToSharedConnectedCredentialWhenSystemTokenUnset() {
        jdbc.update("""
                INSERT INTO google_calendar_credentials(advisor_id, google_email, refresh_token_enc, scope)
                VALUES (?, 'system@fpt.edu.vn', ?, 'calendar')
                """, advisorB.toString(), cipher.encrypt("shared-db-token"));

        GoogleMeetProvisioner enabled = new GoogleMeetProvisioner(jdbc, cipher, RestClient.create(), "", true);
        assertTrue(enabled.hasFallbackCredential());
        assertEquals("shared-db-token", enabled.credential(advisorA).refreshToken());

        GoogleMeetProvisioner disabled = new GoogleMeetProvisioner(jdbc, cipher, RestClient.create(), "", false);
        assertFalse(disabled.hasFallbackCredential());
        assertNull(disabled.credential(advisorA));
    }
}
