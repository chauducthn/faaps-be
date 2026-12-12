package vn.edu.fpt.faaps.auth.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class MobileLoginCodeStoreTest {
    // RFC 7636, appendix B
    private static final String VERIFIER = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk";
    private static final String CHALLENGE = "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM";
    private final UUID userId = UUID.randomUUID();
    private Instant now = Instant.parse("2026-12-12T00:00:00Z");
    private final MobileLoginCodeStore store = new MobileLoginCodeStore(new Clock() {
        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    });

    @Test
    void codeWorksOnceWithTheMatchingVerifier() {
        String code = store.issue(userId, CHALLENGE);

        assertEquals(userId, store.redeem(code, VERIFIER));
        assertThrows(IllegalArgumentException.class, () -> store.redeem(code, VERIFIER));
    }

    @Test
    void wrongVerifierSpendsTheCode() {
        String code = store.issue(userId, CHALLENGE);

        assertThrows(IllegalArgumentException.class, () -> store.redeem(code, "a".repeat(43)));
        assertThrows(IllegalArgumentException.class, () -> store.redeem(code, VERIFIER));
    }

    @Test
    void codeExpiresAfterSixtySeconds() {
        String code = store.issue(userId, CHALLENGE);
        now = now.plusSeconds(60);

        assertThrows(IllegalArgumentException.class, () -> store.redeem(code, VERIFIER));
    }

    @Test
    void missingValuesAndMalformedChallengeAreRejected() {
        assertThrows(IllegalArgumentException.class, () -> store.redeem(null, VERIFIER));
        assertThrows(IllegalArgumentException.class, () -> store.redeem(store.issue(userId, CHALLENGE), null));
        assertThrows(IllegalArgumentException.class, () -> store.issue(userId, "short"));
    }
}
