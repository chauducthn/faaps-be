package vn.edu.fpt.faaps.notification.service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Firebase Cloud Messaging tokens of the phones a student is signed in on. */
@Service
public class MobileDeviceService {
    private static final int MAX_TOKEN_LENGTH = 4096;

    private final JdbcTemplate jdbc;

    public MobileDeviceService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** A token belongs to one account: signing in with another account on the same phone moves it. */
    @Transactional
    public void register(UUID userId, String token, String platform) {
        String cleanToken = requireToken(token);
        String cleanPlatform = platform == null ? "" : platform.strip().toUpperCase(Locale.ROOT);
        if (!cleanPlatform.equals("ANDROID") && !cleanPlatform.equals("IOS")) {
            throw new IllegalArgumentException("Platform must be ANDROID or IOS");
        }
        String hash = hash(cleanToken);
        Integer mine = jdbc.queryForObject(
                "SELECT COUNT(*) FROM mobile_devices WHERE token_hash = ? AND user_id = ?",
                Integer.class, hash, userId.toString());
        if (mine != null && mine > 0) {
            jdbc.update("UPDATE mobile_devices SET platform = ?, updated_at = CURRENT_TIMESTAMP WHERE token_hash = ?",
                    cleanPlatform, hash);
            return;
        }
        jdbc.update("DELETE FROM mobile_devices WHERE token_hash = ?", hash);
        jdbc.update("""
                INSERT INTO mobile_devices (id, user_id, token, token_hash, platform, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)
                """, UUID.randomUUID().toString(), userId.toString(), cleanToken, hash, cleanPlatform);
    }

    @Transactional
    public void unregister(UUID userId, String token) {
        jdbc.update("DELETE FROM mobile_devices WHERE token_hash = ? AND user_id = ?",
                hash(requireToken(token)), userId.toString());
    }

    /** Used when a password changes: the app registers again after the next sign-in. */
    @Transactional
    public void removeAllForUser(String userId) {
        jdbc.update("DELETE FROM mobile_devices WHERE user_id = ?", userId);
    }

    private static String requireToken(String token) {
        if (token == null || token.isBlank() || token.length() > MAX_TOKEN_LENGTH) {
            throw new IllegalArgumentException("A device token is required");
        }
        return token.strip();
    }

    private static String hash(String token) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is unavailable", exception);
        }
    }
}
