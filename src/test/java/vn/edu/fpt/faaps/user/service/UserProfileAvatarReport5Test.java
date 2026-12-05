package vn.edu.fpt.faaps.user.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.LocalDate;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.web.server.ResponseStatusException;

/**
 * Report 5 Unit Tests — Module 5: User Profile & Avatar Handling (user/service).
 * Baseline: faaps-be commit e44cfbf (Unlikely to change; verified live in ProfileHero.tsx).
 */
class UserProfileAvatarReport5Test {

    private UserProfileService service;
    private UUID userId;

    @BeforeEach
    void setUp() {
        JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(
                "jdbc:h2:mem:profile-r5-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", ""));
        jdbc.execute("CREATE TABLE roles (id VARCHAR(36) PRIMARY KEY, code VARCHAR(20))");
        jdbc.execute("""
                CREATE TABLE users (
                    id VARCHAR(36) PRIMARY KEY,
                    role_id VARCHAR(36),
                    email VARCHAR(255) UNIQUE NOT NULL,
                    full_name VARCHAR(255),
                    phone VARCHAR(30),
                    date_of_birth DATE,
                    status VARCHAR(20),
                    auth_provider VARCHAR(30),
                    last_login_at TIMESTAMP NULL,
                    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
                    updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
                    avatar_url CLOB NULL
                )
                """);

        userId = UUID.randomUUID();
        jdbc.execute("INSERT INTO roles VALUES ('r-stu', 'STUDENT')");
        jdbc.update("""
                INSERT INTO users (id, role_id, email, full_name, phone, date_of_birth, status, auth_provider)
                VALUES (?, 'r-stu', 'student.r5@fpt.edu.vn', 'Nguyen Van Luong', '0901 234 567', ?, 'ACTIVE', 'LOCAL')
                """, userId.toString(), LocalDate.of(2005, 5, 10));

        service = new UserProfileService(jdbc);
    }

    @Test
    @DisplayName("UT-USR-003 [N]: updateProfile trims fullName, compacts phone, and validates future/pre-1900 DOB")
    void updateProfileNormalizesAndValidatesDob() {
        UserProfileService.UserProfile updated = service.updateProfile(
                userId, "  Tran   Minh Khoi  ", "0912-345-678", null, LocalDate.of(2004, 10, 1));
        assertEquals("Tran Minh Khoi", updated.fullName());
        assertEquals("0912345678", updated.phone());
        assertEquals(LocalDate.of(2004, 10, 1), updated.dateOfBirth());

        assertThrows(IllegalArgumentException.class,
                () -> service.updateProfile(userId, "Valid Name", null, null, LocalDate.now().plusDays(1)));
        assertThrows(IllegalArgumentException.class,
                () -> service.updateProfile(userId, "Valid Name", null, null, LocalDate.of(1899, 12, 31)));
    }

    @Test
    @DisplayName("UT-USR-004 [B/A]: updateAvatar stores valid PNG data URL and rejects empty, oversized (>5MB), and disallowed MIME")
    void updateAvatarEnforcesSizeAndMimeTypeBoundaries() {
        MockMultipartFile validPng = new MockMultipartFile("file", "avatar.png", "image/png", new byte[] {1, 2, 3, 4});
        UserProfileService.UserProfile withAvatar = service.updateAvatar(userId, validPng);
        assertNotNull(withAvatar.avatarUrl());
        assertTrue(withAvatar.avatarUrl().startsWith("data:image/png;base64,"));

        MockMultipartFile emptyFile = new MockMultipartFile("file", "empty.png", "image/png", new byte[0]);
        assertThrows(IllegalArgumentException.class, () -> service.updateAvatar(userId, emptyFile));

        MockMultipartFile htmlDisguised = new MockMultipartFile("file", "xss.html", "text/html", "<script>".getBytes());
        assertThrows(IllegalArgumentException.class, () -> service.updateAvatar(userId, htmlDisguised));

        byte[] over5Mb = new byte[(5 * 1024 * 1024) + 1];
        MockMultipartFile oversized = new MockMultipartFile("file", "huge.jpg", "image/jpeg", over5Mb);
        assertThrows(IllegalArgumentException.class, () -> service.updateAvatar(userId, oversized));
    }

    @Test
    @DisplayName("UT-USR-005 [N/A]: removeAvatar clears avatarUrl idempotently and returns 404 for unknown user")
    void removeAvatarClearsAndReturns404ForMissingUser() {
        MockMultipartFile validPng = new MockMultipartFile("file", "avatar.png", "image/png", new byte[] {1, 2, 3});
        service.updateAvatar(userId, validPng);

        UserProfileService.UserProfile cleared = service.removeAvatar(userId);
        assertNull(cleared.avatarUrl());

        // Idempotent second call
        UserProfileService.UserProfile clearedAgain = service.removeAvatar(userId);
        assertNull(clearedAgain.avatarUrl());

        ResponseStatusException notFound = assertThrows(ResponseStatusException.class,
                () -> service.removeAvatar(UUID.randomUUID()));
        assertEquals(HttpStatus.NOT_FOUND, notFound.getStatusCode());
    }
}
