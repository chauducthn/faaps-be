package vn.edu.fpt.faaps.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import vn.edu.fpt.faaps.auth.controller.MobilePasswordResetPageController;

class MobilePasswordResetLinkTest {
    private final MobilePasswordResetPageController page =
            new MobilePasswordResetPageController("faaps://auth/reset-password", "http://web.test/");

    @Test
    void validTokenOpensTheAppWithAWebFallback() {
        String token = "0123456789abcdef".repeat(3);

        ResponseEntity<String> response = page.open(token);

        assertEquals(200, response.getStatusCode().value());
        assertTrue(response.getBody().contains("href=\"faaps://auth/reset-password?token=" + token + "\""));
        assertTrue(response.getBody().contains("http://web.test/reset-password?token=" + token));
    }

    @Test
    void anythingElseIsNeverEchoedBack() {
        ResponseEntity<String> response = page.open("\"><script>alert(1)</script>");

        assertEquals(400, response.getStatusCode().value());
        assertFalse(response.getBody().contains("<script>"));
    }
}
