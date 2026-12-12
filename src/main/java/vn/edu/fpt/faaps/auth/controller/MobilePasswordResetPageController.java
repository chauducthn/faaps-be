package vn.edu.fpt.faaps.auth.controller;

import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.util.HtmlUtils;

/**
 * Landing page of the reset link mailed to mobile users. Mail apps do not make custom-scheme links
 * clickable, so the mail points here and this page opens the app.
 */
@RestController
public class MobilePasswordResetPageController {
    /** Shape of the tokens issued by the password reset flow; anything else is never echoed back. */
    private static final Pattern TOKEN = Pattern.compile("[0-9a-f]{48}");

    private final String appUri;
    private final String frontendUrl;

    public MobilePasswordResetPageController(
            @Value("${faaps.mobile.reset-uri:faaps://auth/reset-password}") String appUri,
            @Value("${faaps.frontend-url:http://localhost:5173}") String frontendUrl) {
        this.appUri = appUri;
        this.frontendUrl = frontendUrl.replaceAll("/+$", "");
    }

    @GetMapping("/api/auth/reset-password/open")
    public ResponseEntity<String> open(@RequestParam(name = "token", defaultValue = "") String token) {
        if (!TOKEN.matcher(token).matches()) {
            return page(400, "<p>Liên kết đặt lại mật khẩu không hợp lệ.</p>");
        }
        String app = HtmlUtils.htmlEscape(appUri + "?token=" + token);
        String web = HtmlUtils.htmlEscape(frontendUrl + "/reset-password?token=" + token);
        return page(200, "<meta http-equiv=\"refresh\" content=\"0;url=" + app + "\">"
                + "<p><a href=\"" + app + "\" style=\"display:inline-block;background:#f26f21;color:#fff;"
                + "padding:14px 22px;border-radius:6px;text-decoration:none;font-weight:bold\">Mở ứng dụng FAAPS</a></p>"
                + "<p><a href=\"" + web + "\">Đặt lại mật khẩu trên web</a></p>");
    }

    private static ResponseEntity<String> page(int status, String body) {
        return ResponseEntity.status(status)
                .contentType(MediaType.parseMediaType("text/html;charset=UTF-8"))
                .cacheControl(CacheControl.noStore())
                .header("Referrer-Policy", "no-referrer")
                .body("<!doctype html><html lang=\"vi\"><head><meta charset=\"utf-8\">"
                        + "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">"
                        + "<title>FAAPS</title></head><body style=\"font-family:sans-serif;text-align:center;"
                        + "padding:48px 16px\">" + body + "</body></html>");
    }
}
