package vn.edu.fpt.faaps.notification.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

/**
 * Sends one message through the Firebase Cloud Messaging HTTP v1 API, authenticated with a service
 * account key file. Without that file push is simply switched off.
 */
@Component
public class FcmPushSender {
    private static final Logger log = LoggerFactory.getLogger(FcmPushSender.class);
    private static final String SCOPE = "https://www.googleapis.com/auth/firebase.messaging";
    private static final ObjectMapper JSON = new ObjectMapper();

    public enum Result { SENT, INVALID_TOKEN, FAILED }

    private final RestClient http = RestClient.create();
    private final String baseUrl;
    private final Account account;
    private String accessToken;
    private Instant accessTokenExpiry = Instant.EPOCH;

    public FcmPushSender(@Value("${faaps.push.fcm-credentials-file:}") String credentialsFile,
            @Value("${faaps.push.fcm-base-url:https://fcm.googleapis.com}") String baseUrl) {
        this.baseUrl = baseUrl.replaceAll("/+$", "");
        this.account = load(credentialsFile);
    }

    public boolean isEnabled() {
        return account != null;
    }

    public Result send(String deviceToken, String title, String body, Map<String, String> data) {
        if (account == null) {
            return Result.FAILED;
        }
        try {
            Map<String, Object> message = new LinkedHashMap<>();
            message.put("token", deviceToken);
            message.put("notification", Map.of("title", title, "body", body));
            message.put("data", data);
            http.post()
                    .uri(baseUrl + "/v1/projects/" + account.projectId() + "/messages:send")
                    .header("Authorization", "Bearer " + accessToken())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(JSON.writeValueAsString(Map.of("message", message)))
                    .retrieve()
                    .toBodilessEntity();
            return Result.SENT;
        } catch (RestClientResponseException exception) {
            if (exception.getStatusCode().value() == 404
                    || exception.getResponseBodyAsString().contains("UNREGISTERED")) {
                return Result.INVALID_TOKEN;
            }
            log.warn("FCM rejected a push: {}", exception.getStatusCode());
            return Result.FAILED;
        } catch (IOException | GeneralSecurityException | RestClientException exception) {
            log.warn("Could not send a push: {}", exception.getClass().getSimpleName());
            return Result.FAILED;
        }
    }

    /** OAuth access token for the service account, reused until shortly before it expires. */
    private synchronized String accessToken() throws IOException, GeneralSecurityException {
        Instant now = Instant.now();
        if (accessToken != null && now.isBefore(accessTokenExpiry)) {
            return accessToken;
        }
        String unsigned = encode(JSON.writeValueAsBytes(Map.of("alg", "RS256", "typ", "JWT"))) + "."
                + encode(JSON.writeValueAsBytes(Map.of("iss", account.clientEmail(), "scope", SCOPE,
                        "aud", account.tokenUri(), "iat", now.getEpochSecond(),
                        "exp", now.getEpochSecond() + 3600)));
        Signature signer = Signature.getInstance("SHA256withRSA");
        signer.initSign(account.key());
        signer.update(unsigned.getBytes(StandardCharsets.US_ASCII));

        MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
        form.add("grant_type", "urn:ietf:params:oauth:grant-type:jwt-bearer");
        form.add("assertion", unsigned + "." + encode(signer.sign()));
        String response = http.post()
                .uri(account.tokenUri())
                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .body(form)
                .retrieve()
                .body(String.class);
        Map<?, ?> token = JSON.readValue(response, Map.class);
        accessToken = (String) token.get("access_token");
        accessTokenExpiry = now.plusSeconds(((Number) token.get("expires_in")).longValue() - 60);
        return accessToken;
    }

    private static String encode(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static Account load(String credentialsFile) {
        if (credentialsFile == null || credentialsFile.isBlank()) {
            return null;
        }
        try {
            Map<?, ?> file = JSON.readValue(Files.readString(Path.of(credentialsFile.strip())), Map.class);
            String pem = ((String) file.get("private_key")).replaceAll("-----[A-Z ]+-----", "").replaceAll("\\s", "");
            PrivateKey key = KeyFactory.getInstance("RSA")
                    .generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(pem)));
            return new Account((String) file.get("project_id"), (String) file.get("client_email"),
                    (String) file.get("token_uri"), key);
        } catch (IOException | GeneralSecurityException | RuntimeException exception) {
            // The API must still start: only push is affected.
            log.error("Push is off: the Firebase credentials file could not be read ({})",
                    exception.getClass().getSimpleName());
            return null;
        }
    }

    private record Account(String projectId, String clientEmail, String tokenUri, PrivateKey key) {
    }
}
