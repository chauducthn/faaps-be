package vn.edu.fpt.faaps.appointment.google;

import java.nio.ByteBuffer;
import java.security.SecureRandom;
import java.util.Base64;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class TokenCipher {
    private static final int NONCE_LENGTH = 12;
    private final byte[] key;
    private final SecureRandom random = new SecureRandom();

    public TokenCipher(@Value("${faaps.google-calendar.token-key:${FAAPS_TOKEN_ENC_KEY:}}") String encodedKey) {
        this.key = encodedKey == null || encodedKey.isBlank() ? null : Base64.getDecoder().decode(encodedKey);
        if (key != null && key.length != 32) throw new IllegalArgumentException("FAAPS_TOKEN_ENC_KEY must decode to 32 bytes");
    }

    public boolean configured() { return key != null; }

    public String encrypt(String plaintext) {
        if (!configured()) throw new IllegalStateException("Google Calendar token encryption is not configured");
        try {
            byte[] nonce = new byte[NONCE_LENGTH];
            random.nextBytes(nonce);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, nonce));
            byte[] encrypted = cipher.doFinal(plaintext.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return Base64.getEncoder().encodeToString(ByteBuffer.allocate(nonce.length + encrypted.length)
                    .put(nonce).put(encrypted).array());
        } catch (Exception ex) {
            throw new IllegalStateException("Unable to encrypt Google Calendar token", ex);
        }
    }

    public String decrypt(String ciphertext) {
        if (!configured()) throw new IllegalStateException("Google Calendar token encryption is not configured");
        try {
            byte[] packed = Base64.getDecoder().decode(ciphertext);
            ByteBuffer input = ByteBuffer.wrap(packed);
            byte[] nonce = new byte[NONCE_LENGTH];
            input.get(nonce);
            byte[] encrypted = new byte[input.remaining()];
            input.get(encrypted);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, nonce));
            return new String(cipher.doFinal(encrypted), java.nio.charset.StandardCharsets.UTF_8);
        } catch (Exception ex) {
            throw new IllegalStateException("Unable to decrypt Google Calendar token", ex);
        }
    }
}
