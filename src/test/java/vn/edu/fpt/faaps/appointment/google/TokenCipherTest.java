package vn.edu.fpt.faaps.appointment.google;

import static org.junit.jupiter.api.Assertions.*;

import java.util.Base64;
import org.junit.jupiter.api.Test;

class TokenCipherTest {
    @Test
    void blankKeyMarksCipherUnconfigured() {
        TokenCipher cipher = new TokenCipher("");
        assertFalse(cipher.configured());
        assertThrows(IllegalStateException.class, () -> cipher.encrypt("refresh-token"));
        assertThrows(IllegalStateException.class, () -> cipher.decrypt("abc"));
    }

    @Test
    void rejectsWrongKeyLength() {
        String shortKey = Base64.getEncoder().encodeToString(new byte[16]);
        assertThrows(IllegalArgumentException.class, () -> new TokenCipher(shortKey));
    }

    @Test
    void encryptsAndDecryptsWithUniqueNonce() {
        byte[] rawKey = new byte[32];
        for (int i = 0; i < rawKey.length; i++) rawKey[i] = (byte) (i + 1);
        TokenCipher cipher = new TokenCipher(Base64.getEncoder().encodeToString(rawKey));
        assertTrue(cipher.configured());
        String first = cipher.encrypt("1//0g-refresh-token");
        String second = cipher.encrypt("1//0g-refresh-token");
        assertNotEquals(first, second);
        assertEquals("1//0g-refresh-token", cipher.decrypt(first));
        assertEquals("1//0g-refresh-token", cipher.decrypt(second));
    }
}
