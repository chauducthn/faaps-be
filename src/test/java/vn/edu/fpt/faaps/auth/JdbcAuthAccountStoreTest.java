package vn.edu.fpt.faaps.auth;

import vn.edu.fpt.faaps.auth.model.AuthAccount;
import vn.edu.fpt.faaps.auth.model.GoogleIdentity;
import vn.edu.fpt.faaps.auth.repository.JdbcAuthAccountStore;
import vn.edu.fpt.faaps.auth.service.AuthService;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.DisabledException;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

class JdbcAuthAccountStoreTest {
    private JdbcTemplate jdbcTemplate;
    private JdbcAuthAccountStore accountStore;

    @BeforeEach
    void setUp() {
        DriverManagerDataSource dataSource = new DriverManagerDataSource(
                "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        jdbcTemplate = new JdbcTemplate(dataSource);
        jdbcTemplate.execute("""
                CREATE TABLE roles (id VARCHAR(36) PRIMARY KEY, code VARCHAR(50) UNIQUE NOT NULL)
                """);
        jdbcTemplate.execute("""
                CREATE TABLE users (
                    id VARCHAR(36) PRIMARY KEY, role_id VARCHAR(36) NOT NULL,
                    email VARCHAR(255) UNIQUE NOT NULL, password_hash VARCHAR(255),
                    auth_provider VARCHAR(20), external_id VARCHAR(255),
                    full_name VARCHAR(255) NOT NULL,
                    status VARCHAR(20), email_verified_at TIMESTAMP, updated_at TIMESTAMP,
                    UNIQUE (auth_provider, external_id)
                )
                """);
        jdbcTemplate.execute("CREATE TABLE admin_account (singleton_id TINYINT PRIMARY KEY, user_id VARCHAR(36) UNIQUE)");
        jdbcTemplate.execute("CREATE TABLE students (user_id VARCHAR(36) PRIMARY KEY)");
        jdbcTemplate.execute("CREATE TABLE advisors (user_id VARCHAR(36) PRIMARY KEY)");
        for (String role : new String[] { "ADMIN", "ADVISOR", "STUDENT" }) {
            jdbcTemplate.update("INSERT INTO roles (id, code) VALUES (?, ?)", UUID.randomUUID().toString(), role);
        }
        accountStore = new JdbcAuthAccountStore(dataSource);
    }

    @Test
    void firstGoogleSignInCreatesOnlyStudentUserAndSubsequentSignInFindsSameUser() {
        GoogleIdentity identity = new GoogleIdentity("google-sub", "STUDENT@example.com", "Student");

        AuthAccount first = accountStore.resolveGoogleAccount(identity);
        AuthAccount second = accountStore.resolveGoogleAccount(identity);

        assertEquals(first.id(), second.id());
        assertEquals("STUDENT", first.role());
        assertEquals("student@example.com", first.email());
        assertNull(first.passwordHash());
        assertEquals(1, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM users", Integer.class));
        assertEquals("GOOGLE", jdbcTemplate.queryForObject(
                "SELECT auth_provider FROM users WHERE id = ?", String.class, first.id().toString()));
    }

    @Test
    void verifiedGoogleEmailLinksPreauthorizedAdvisorButNotAdmin() {
        String advisorId = addUser("advisor@example.com", "ADVISOR", "ACTIVE", null, null);
        jdbcTemplate.update("INSERT INTO advisors (user_id) VALUES (?)", advisorId);
        String adminId = addUser("admin@example.com", "ADMIN", "ACTIVE", null,
                new BCryptPasswordEncoder().encode("secret"));

        AuthAccount advisor = accountStore.resolveGoogleAccount(
                new GoogleIdentity("advisor-sub", "advisor@example.com", "Advisor"));

        assertEquals(advisorId, advisor.id().toString());
        assertEquals("ADVISOR", advisor.role());
        assertEquals("advisor-sub", jdbcTemplate.queryForObject(
                "SELECT external_id FROM users WHERE id = ?", String.class, advisorId));
        assertThrows(BadCredentialsException.class, () -> accountStore.resolveGoogleAccount(
                new GoogleIdentity("admin-sub", "admin@example.com", "Admin")));
        assertNull(jdbcTemplate.queryForObject("SELECT external_id FROM users WHERE id = ?", String.class, adminId));
    }

    @Test
    void verifiedGoogleEmailLinksProvisionedStudentProfile() {
        String studentId = addUser("student@example.com", "STUDENT", "ACTIVE", null, null);
        jdbcTemplate.update("INSERT INTO students (user_id) VALUES (?)", studentId);

        AuthAccount student = accountStore.resolveGoogleAccount(
                new GoogleIdentity("student-sub", "student@example.com", "Student"));

        assertEquals(studentId, student.id().toString());
        assertEquals("STUDENT", student.role());
        assertEquals("student-sub", jdbcTemplate.queryForObject(
                "SELECT external_id FROM users WHERE id = ?", String.class, studentId));
    }

    @Test
    void verifiedGoogleEmailLinksImportedStudentWithDefaultPasswordHash() {
        String defaultHash = new BCryptPasswordEncoder().encode(AuthService.DEFAULT_INITIAL_PASSWORD);
        String studentId = addUser("imported.student@fpt.edu.vn", "STUDENT", "ACTIVE", null, defaultHash);
        jdbcTemplate.update("INSERT INTO students (user_id) VALUES (?)", studentId);

        AuthAccount linked = accountStore.resolveGoogleAccount(
                new GoogleIdentity("imported-stu-sub", "imported.student@fpt.edu.vn", "Imported Student"));

        assertEquals(studentId, linked.id().toString());
        assertEquals("STUDENT", linked.role());
        assertEquals(defaultHash, linked.passwordHash());
        assertEquals("imported-stu-sub", jdbcTemplate.queryForObject(
                "SELECT external_id FROM users WHERE id = ?", String.class, studentId));
        // An account that has a password stays LOCAL, so the password form is still offered.
        assertEquals("LOCAL", jdbcTemplate.queryForObject(
                "SELECT COALESCE(auth_provider, 'LOCAL') FROM users WHERE id = ?", String.class, studentId));
        assertEquals(studentId, accountStore.findLocalByEmail("imported.student@fpt.edu.vn").orElseThrow().id().toString());
    }

    @Test
    void verifiedGoogleEmailLinksImportedAdvisorWithDefaultPasswordHash() {
        String defaultHash = new BCryptPasswordEncoder().encode(AuthService.DEFAULT_INITIAL_PASSWORD);
        String advisorId = addUser("imported.advisor@fe.edu.vn", "ADVISOR", "ACTIVE", null, defaultHash);
        jdbcTemplate.update("INSERT INTO advisors (user_id) VALUES (?)", advisorId);

        AuthAccount linked = accountStore.resolveGoogleAccount(
                new GoogleIdentity("imported-adv-sub", "imported.advisor@fe.edu.vn", "Imported Advisor"));

        assertEquals(advisorId, linked.id().toString());
        assertEquals("ADVISOR", linked.role());
        assertEquals(defaultHash, linked.passwordHash());
        assertEquals("imported-adv-sub", jdbcTemplate.queryForObject(
                "SELECT external_id FROM users WHERE id = ?", String.class, advisorId));
    }

    @Test
    void googleSignInRemainsWorkingAfterPasswordChangeSetsAuthProviderLocal() {
        String defaultHash = new BCryptPasswordEncoder().encode(AuthService.DEFAULT_INITIAL_PASSWORD);
        String studentId = addUser("dual.student@fpt.edu.vn", "STUDENT", "ACTIVE", null, defaultHash);
        jdbcTemplate.update("INSERT INTO students (user_id) VALUES (?)", studentId);

        AuthAccount linked = accountStore.resolveGoogleAccount(
                new GoogleIdentity("dual-sub", "dual.student@fpt.edu.vn", "Dual Student"));
        assertEquals(studentId, linked.id().toString());

        // Simulate AuthPasswordService / AdminPasswordResetHelper switching auth_provider back to LOCAL
        jdbcTemplate.update("UPDATE users SET auth_provider = 'LOCAL', password_hash = ? WHERE id = ?",
                new BCryptPasswordEncoder().encode("NewPass@123"), studentId);

        AuthAccount relogin = accountStore.resolveGoogleAccount(
                new GoogleIdentity("dual-sub", "dual.student@fpt.edu.vn", "Dual Student"));
        assertEquals(studentId, relogin.id().toString());
    }

    @Test
    void verifiedGoogleEmailMatchesExistingAccountCaseInsensitively() {
        String defaultHash = new BCryptPasswordEncoder().encode(AuthService.DEFAULT_INITIAL_PASSWORD);
        String studentId = addUser("Mixed.Case@FPT.edu.vn", "STUDENT", "ACTIVE", null, defaultHash);
        jdbcTemplate.update("INSERT INTO students (user_id) VALUES (?)", studentId);

        AuthAccount linked = accountStore.resolveGoogleAccount(
                new GoogleIdentity("mixed-sub", "mixed.case@fpt.edu.vn", "Mixed Case"));
        assertEquals(studentId, linked.id().toString());
    }

    @Test
    void differentGoogleSubjectCannotTakeOverAnExistingEmail() {
        AuthAccount original = accountStore.resolveGoogleAccount(
                new GoogleIdentity("original-sub", "student@example.com", "Student"));

        assertThrows(BadCredentialsException.class, () -> accountStore.resolveGoogleAccount(
                new GoogleIdentity("different-sub", "student@example.com", "Student")));
        assertEquals(original.id(), accountStore.resolveGoogleAccount(
                new GoogleIdentity("original-sub", "student@example.com", "Student")).id());
    }

    @Test
    void suspendedAccountCannotStartGoogleSession() {
        AuthAccount account = accountStore.resolveGoogleAccount(
                new GoogleIdentity("student-sub", "student@example.com", "Student"));
        jdbcTemplate.update("UPDATE users SET status = 'SUSPENDED' WHERE id = ?", account.id().toString());

        AuthService authService = new AuthService(accountStore, new BCryptPasswordEncoder());
        assertThrows(DisabledException.class, () -> authService.loginGoogle(
                new GoogleIdentity("student-sub", "student@example.com", "Student")));
    }

    @Test
    void onlyConfiguredAdminCanLogInOrKeepSession() {
        String passwordHash = new BCryptPasswordEncoder().encode("secret");
        String originalId = addUser("original@example.com", "ADMIN", "ACTIVE", null, passwordHash);
        String unlinkedId = addUser("unlinked@example.com", "ADMIN", "ACTIVE", null, passwordHash);
        jdbcTemplate.update("INSERT INTO admin_account VALUES (1, ?)", originalId);
        assertEquals(originalId, accountStore.findAdminByEmail("original@example.com").orElseThrow().id().toString());
        assertEquals(originalId, accountStore.findAdminByEmail("admin").orElseThrow().id().toString());
        assertEquals(originalId, accountStore.findById(UUID.fromString(originalId)).orElseThrow().id().toString());
        assertNull(accountStore.findAdminByEmail("unlinked@example.com").orElse(null));
        assertNull(accountStore.findById(UUID.fromString(unlinkedId)).orElse(null));
    }

    private String addUser(String email, String role, String status, String externalId, String passwordHash) {
        String id = UUID.randomUUID().toString();
        jdbcTemplate.update("""
                INSERT INTO users (id, role_id, email, password_hash, auth_provider, external_id,
                                   full_name, status)
                SELECT ?, id, ?, ?, 'LOCAL', ?, ?, ? FROM roles WHERE code = ?
                """, id, email, passwordHash, externalId, email, status, role);
        return id;
    }
}
