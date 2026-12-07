package vn.edu.fpt.faaps.infrastructure.mail;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import java.util.Properties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mail.javamail.JavaMailSender;

/**
 * Report 5 Unit Tests — Module 6: Internal Email Service Safety & Formatting (infrastructure/mail).
 * Note: AdminMailController HTTP endpoints (/api/admin/mail/*) are excluded as ops-only (0 FE callers);
 * this suite covers EmailService methods actively invoked by AuthPasswordService & Advisor Outreach.
 */
class EmailServiceReport5Test {

    @Test
    @DisplayName("UT-MAIL-001 [N/B]: sendPasswordResetLink escapes HTML tags in fullName to prevent HTML/XSS injection")
    void sendPasswordResetLinkEscapesHtmlCharacters() throws Exception {
        JavaMailSender sender = mock(JavaMailSender.class);
        MimeMessage mime = new MimeMessage(Session.getInstance(new Properties()));
        when(sender.createMimeMessage()).thenReturn(mime);

        EmailService service = new EmailService(sender, true, "mailpit", "no-reply@faaps.local", "FAAPS");
        service.sendPasswordResetLink(
                "student@fpt.edu.vn",
                "<script>alert(1)</script>",
                "http://localhost:5174/reset-password?token=abc123",
                30);

        verify(sender).send(mime);
        String body = String.valueOf(mime.getContent());
        assertFalse(body.contains("<script>alert(1)</script>"));
        assertTrue(body.contains("&lt;script&gt;alert(1)&lt;/script&gt;"));
        assertTrue(body.contains("http://localhost:5174/reset-password?token=abc123"));
    }

    @Test
    @DisplayName("UT-MAIL-002 [N]: sendHtmlEmail skips delivery when FAAPS_MAIL_ENABLED=false or recipient is blank")
    void sendHtmlEmailSkipsWhenDisabledOrBlankRecipient() {
        JavaMailSender sender = mock(JavaMailSender.class);
        EmailService disabled = new EmailService(sender, false, "mailpit", "no-reply@faaps.local", "FAAPS");
        disabled.sendHtmlEmail("student@fpt.edu.vn", "Subject", "<p>Body</p>");
        verify(sender, never()).createMimeMessage();

        EmailService enabled = new EmailService(sender, true, "mailpit", "no-reply@faaps.local", "FAAPS");
        enabled.sendHtmlEmail("   ", "Subject", "<p>Body</p>");
        verify(sender, never()).createMimeMessage();
    }

    @Test
    @DisplayName("UT-MAIL-005 [B]: sendAdvisingMessage uses default subject when blank and converts newlines to <br/> while escaping HTML")
    void sendAdvisingMessageAppliesDefaultSubjectAndNewlineFormatting() throws Exception {
        JavaMailSender sender = mock(JavaMailSender.class);
        MimeMessage mime = new MimeMessage(Session.getInstance(new Properties()));
        when(sender.createMimeMessage()).thenReturn(mime);

        EmailService service = new EmailService(sender, true, "mailpit", "no-reply@faaps.local", "FAAPS");
        service.sendAdvisingMessage("student@fpt.edu.vn", "Luong", "Advisor Ha", "   ", "Line 1\n<b>Line 2</b>");

        verify(sender).send(mime);
        assertTrue(mime.getSubject().equals("[FAAPS] Academic Advising Notice"));
        String body = String.valueOf(mime.getContent());
        assertTrue(body.contains("Line 1<br/>&lt;b&gt;Line 2&lt;/b&gt;"));
    }
}
