package vn.edu.fpt.faaps.auth.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.server.ResponseStatusException;
import vn.edu.fpt.faaps.infrastructure.mail.EmailService;

/**
 * Report 5 Unit Tests — Module 4: Password Reset, Rate Limiting & Password Change (auth/password-reset).
 * Baseline: faaps-be commit e44cfbf (Very Unlikely to change).
 */
class AuthPasswordServiceReport5Test {

    private JdbcTemplate jdbc;
    private PasswordEncoder encoder;
    private EmailService emailService;
    private AuthPasswordService service;
    private UUID studentId;
    private UUID adminId;

    @BeforeEach
    void setUp() {
        jdbc = new JdbcTemplate(new DriverManagerDataSource(
                "jdbc:h2:mem:authpwd-r5-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", ""));
        jdbc.execute("CREATE TABLE roles (id VARCHAR(36) PRIMARY KEY, code VARCHAR(20))");
        jdbc.execute("""
                CREATE TABLE users (
                    id VARCHAR(36) PRIMARY KEY,
                    role_id VARCHAR(36),
                    email VARCHAR(255) UNIQUE NOT NULL,
                    password_hash VARCHAR(255),
                    auth_provider VARCHAR(30),
                    full_name VARCHAR(255),
                    status VARCHAR(20),
                    failed_login_attempts INT DEFAULT 0,
                    locked_until TIMESTAMP NULL,
                    updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
                )
                """);
        jdbc.execute("CREATE TABLE students (user_id VARCHAR(36), student_code VARCHAR(20))");
        jdbc.execute("CREATE TABLE refresh_tokens (user_id VARCHAR(36), token VARCHAR(64), revoked_at TIMESTAMP)");
        jdbc.execute("""
                CREATE TABLE password_reset_tokens (
                    id VARCHAR(36) PRIMARY KEY,
                    user_id VARCHAR(36) NOT NULL,
                    token VARCHAR(255) NOT NULL,
                    expires_at TIMESTAMP NOT NULL,
                    used_at TIMESTAMP NULL,
                    ip_address VARCHAR(45),
                    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
                )
                """);

        encoder = new BCryptPasswordEncoder();
        emailService = mock(EmailService.class);
        studentId = UUID.randomUUID();
        adminId = UUID.randomUUID();

        jdbc.execute("INSERT INTO roles VALUES ('r-stu', 'STUDENT'), ('r-adm', 'ADMIN')");
        jdbc.update("INSERT INTO users VALUES (?, 'r-stu', 'student.r5@fpt.edu.vn', ?, 'LOCAL', 'Nguyen Van A', 'ACTIVE', 0, NULL, CURRENT_TIMESTAMP)",
                studentId.toString(), encoder.encode("OldPass123"));
        jdbc.update("INSERT INTO users VALUES (?, 'r-adm', 'admin@fpt.edu.vn', ?, 'LOCAL', 'Admin User', 'ACTIVE', 0, NULL, CURRENT_TIMESTAMP)",
                adminId.toString(), encoder.encode("AdminPass123"));

        service = new AuthPasswordService(jdbc, encoder, "http://localhost:5174", emailService);
        service.clearRateLimits();
    }

    @Test
    @DisplayName("UT-PWD-001 [N]: forgotPassword issues 48-hex token for active student, dispatches mail, and hides admin reset")
    void forgotPasswordIssuesTokenForActiveStudentOnly() {
        AuthPasswordService.ForgotPasswordResult result = service.forgotPassword("STUDENT.R5@fpt.edu.vn", "127.0.0.1");
        assertTrue(result.success());
        assertNotNull(result.resetToken());
        assertEquals(48, result.resetToken().length());
        assertTrue(service.isResetTokenValid(result.resetToken()));
        verify(emailService).sendPasswordResetLink(
                eq("student.r5@fpt.edu.vn"), eq("Nguyen Van A"), contains("/reset-password?token=" + result.resetToken()), anyInt());

        // Admin accounts must not receive self-service reset tokens (returns generic success with null token)
        AuthPasswordService.ForgotPasswordResult adminResult = service.forgotPassword("admin@fpt.edu.vn", "127.0.0.2");
        assertTrue(adminResult.success());
        assertNull(adminResult.resetToken());
    }

    @Test
    @DisplayName("UT-PWD-002 [B]: forgotPassword enforces 3 requests/15min per email and 10 requests/15min per IP (HTTP 429)")
    void forgotPasswordEnforcesEmailAndIpRateLimits() {
        for (int i = 0; i < 3; i++) {
            service.forgotPassword("student.r5@fpt.edu.vn", "10.0.0." + i);
        }
        ResponseStatusException emailLimit = assertThrows(ResponseStatusException.class,
                () -> service.forgotPassword("student.r5@fpt.edu.vn", "10.0.0.99"));
        assertEquals(HttpStatus.TOO_MANY_REQUESTS, emailLimit.getStatusCode());

        service.clearRateLimits();
        for (int i = 0; i < 10; i++) {
            service.forgotPassword("unknown" + i + "@fpt.edu.vn", "192.168.1.50");
        }
        ResponseStatusException ipLimit = assertThrows(ResponseStatusException.class,
                () -> service.forgotPassword("unknown10@fpt.edu.vn", "192.168.1.50"));
        assertEquals(HttpStatus.TOO_MANY_REQUESTS, ipLimit.getStatusCode());
    }

    @Test
    @DisplayName("UT-PWD-004 [N]: resetPassword updates BCrypt hash and marks token used so reuse is rejected")
    void resetPasswordUpdatesHashAndPreventsTokenReuse() {
        String token = service.forgotPassword("student.r5@fpt.edu.vn", "127.0.0.1").resetToken();
        assertTrue(service.isResetTokenValid(token));

        service.resetPassword(token, "Zq7!newkey2");

        assertFalse(service.isResetTokenValid(token));
        String storedHash = jdbc.queryForObject("SELECT password_hash FROM users WHERE id = ?", String.class, studentId.toString());
        assertTrue(encoder.matches("Zq7!newkey2", storedHash));

        assertThrows(IllegalArgumentException.class, () -> service.resetPassword(token, "Zq7!other2"));
    }

    @Test
    @DisplayName("UT-PWD-005 [N]: changePassword allows skipping currentPassword when mustChangePassword=true (first login)")
    void changePasswordAllowsFirstLoginSkip() {
        service.changePassword(studentId, null, "Zq7!first99", true);

        String storedHash = jdbc.queryForObject("SELECT password_hash FROM users WHERE id = ?", String.class, studentId.toString());
        assertTrue(encoder.matches("Zq7!first99", storedHash));
    }

    @Test
    @DisplayName("UT-PWD-006 [A]: changePassword rejects wrong current password, same password reuse, and weak password")
    void changePasswordRejectsInvalidCurrentAndWeakNewPasswords() {
        assertThrows(IllegalArgumentException.class,
                () -> service.changePassword(studentId, "WrongPass1", "Zq7!valid99", false));
        assertThrows(IllegalArgumentException.class,
                () -> service.changePassword(studentId, "OldPass123", "OldPass123", false));
        assertThrows(IllegalArgumentException.class,
                () -> service.changePassword(studentId, "OldPass123", "short1", false));
        assertThrows(IllegalArgumentException.class,
                () -> service.changePassword(studentId, null, "Zq7!valid99", false));
    }
}
