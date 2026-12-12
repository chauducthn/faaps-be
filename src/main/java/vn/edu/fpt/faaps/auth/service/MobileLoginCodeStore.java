package vn.edu.fpt.faaps.auth.service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * One-time codes that hand a finished Google sign-in over to the mobile app (PKCE-style).
 * Held in memory: a code lives for one minute, so losing them on restart is harmless.
 * Running more than one backend instance would require moving this to Redis.
 */
public class MobileLoginCodeStore {
    private static final Duration CODE_LIFETIME = Duration.ofSeconds(60);
    /** Base64url (no padding) of a SHA-256 digest. */
    private static final Pattern CHALLENGE = Pattern.compile("[A-Za-z0-9_-]{43}");
    /** PKCE code verifier as defined by RFC 7636. */
    private static final Pattern VERIFIER = Pattern.compile("[A-Za-z0-9._~-]{43,128}");

    private final Map<String, Entry> codes = new ConcurrentHashMap<>();
    private final SecureRandom random = new SecureRandom();
    private final Clock clock;

    public MobileLoginCodeStore() {
        this(Clock.systemUTC());
    }

    MobileLoginCodeStore(Clock clock) {
        this.clock = clock;
    }

    public static boolean isValidChallenge(String challenge) {
        return challenge != null && CHALLENGE.matcher(challenge).matches();
    }

    public String issue(UUID userId, String challenge) {
        if (!isValidChallenge(challenge)) {
            throw new IllegalArgumentException("Invalid code challenge");
        }
        Instant now = clock.instant();
        codes.values().removeIf(entry -> !entry.expiresAt().isAfter(now));
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        String code = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        codes.put(hash(code), new Entry(userId, challenge, now.plus(CODE_LIFETIME)));
        return code;
    }

    /** Returns the signed-in user. The code is spent by the first attempt, whether it succeeds or not. */
    public UUID redeem(String code, String verifier) {
        Entry entry = code == null ? null : codes.remove(hash(code));
        if (entry == null || !entry.expiresAt().isAfter(clock.instant())
                || verifier == null || !VERIFIER.matcher(verifier).matches()
                || !MessageDigest.isEqual(entry.challenge().getBytes(StandardCharsets.US_ASCII),
                        challengeOf(verifier).getBytes(StandardCharsets.US_ASCII))) {
            throw new IllegalArgumentException("Sign-in code is invalid or has expired");
        }
        return entry.userId();
    }

    static String challengeOf(String verifier) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(sha256(verifier));
    }

    private static String hash(String code) {
        return Base64.getEncoder().encodeToString(sha256(code));
    }

    private static byte[] sha256(String value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is unavailable", exception);
        }
    }

    private record Entry(UUID userId, String challenge, Instant expiresAt) {
    }
}
