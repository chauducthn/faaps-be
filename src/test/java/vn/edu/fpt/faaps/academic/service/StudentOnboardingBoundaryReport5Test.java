package vn.edu.fpt.faaps.academic.service;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.web.server.ResponseStatusException;

/**
 * Report 5 Unit Tests — Module 3: Student Onboarding Boundaries (academic/student-onboarding-reg).
 * Baseline: faaps-be commit e44cfbf (Very Unlikely to change).
 */
class StudentOnboardingBoundaryReport5Test {

    private JdbcTemplate jdbc;
    private StudentOnboardingService service;
    private UUID activeCvId;
    private UUID inactiveCvId;
    private UUID userId;

    @BeforeEach
    void setUp() {
        jdbc = new JdbcTemplate(new DriverManagerDataSource(
                "jdbc:h2:mem:onb-r5-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", ""));
        jdbc.execute("CREATE TABLE majors (id VARCHAR(36) PRIMARY KEY, code VARCHAR(20), name VARCHAR(100), status VARCHAR(20))");
        jdbc.execute("""
                CREATE TABLE curriculum_versions (
                    id VARCHAR(36) PRIMARY KEY,
                    major_id VARCHAR(36),
                    version VARCHAR(20),
                    name VARCHAR(100),
                    effective_from_semester_id VARCHAR(36),
                    status VARCHAR(20)
                )
                """);
        jdbc.execute("""
                CREATE TABLE users (
                    id VARCHAR(36) PRIMARY KEY,
                    phone VARCHAR(30),
                    date_of_birth DATE,
                    updated_at TIMESTAMP
                )
                """);
        jdbc.execute("""
                CREATE TABLE students (
                    user_id VARCHAR(36) PRIMARY KEY,
                    student_code VARCHAR(50) UNIQUE NOT NULL,
                    major_id VARCHAR(36),
                    curriculum_version_id VARCHAR(36),
                    enrollment_semester_id VARCHAR(36),
                    current_semester INT,
                    current_gpa DECIMAL(4,2),
                    total_credits_earned INT,
                    academic_status VARCHAR(20),
                    created_at TIMESTAMP,
                    updated_at TIMESTAMP
                )
                """);

        String majorId = UUID.randomUUID().toString();
        String semId = UUID.randomUUID().toString();
        activeCvId = UUID.randomUUID();
        inactiveCvId = UUID.randomUUID();
        userId = UUID.randomUUID();

        jdbc.update("INSERT INTO majors VALUES (?, 'SE', 'Software Engineering', 'ACTIVE')", majorId);
        jdbc.update("INSERT INTO curriculum_versions VALUES (?, ?, 'K22', 'SE K22', ?, 'ACTIVE')",
                activeCvId.toString(), majorId, semId);
        jdbc.update("INSERT INTO curriculum_versions VALUES (?, ?, 'K17', 'SE K17 Old', ?, 'INACTIVE')",
                inactiveCvId.toString(), majorId, semId);
        jdbc.update("INSERT INTO users VALUES (?, NULL, NULL, CURRENT_TIMESTAMP)", userId.toString());

        service = new StudentOnboardingService(jdbc);
    }

    @Test
    @DisplayName("UT-ONB-001 [N]: curriculumChoices returns only ACTIVE curricula under ACTIVE majors")
    void curriculumChoicesFiltersInactiveRows() {
        List<StudentOnboardingService.CurriculumChoice> choices = service.curriculumChoices();
        assertEquals(1, choices.size());
        assertEquals("K22", choices.get(0).version());
    }

    @Test
    @DisplayName("UT-ONB-002 [B]: complete accepts exact 17-year age boundary and cohort 22, rejects 1 day younger and cohort 00/23")
    void completeEnforcesAgeAndCohortBoundaries() {
        LocalDate exactlySeventeen = LocalDate.now().minusYears(17);
        LocalDate oneDayTooYoung = exactlySeventeen.plusDays(1);

        ResponseStatusException tooYoung = assertThrows(ResponseStatusException.class,
                () -> service.complete(userId, "SE220001", activeCvId, oneDayTooYoung, "0901234567"));
        assertEquals(HttpStatus.BAD_REQUEST, tooYoung.getStatusCode());

        ResponseStatusException cohort00 = assertThrows(ResponseStatusException.class,
                () -> service.complete(userId, "SE000001", activeCvId, exactlySeventeen, "0901234567"));
        assertEquals(HttpStatus.BAD_REQUEST, cohort00.getStatusCode());

        ResponseStatusException cohort23 = assertThrows(ResponseStatusException.class,
                () -> service.complete(userId, "SE230001", activeCvId, exactlySeventeen, "0901234567"));
        assertEquals(HttpStatus.BAD_REQUEST, cohort23.getStatusCode());

        assertDoesNotThrow(() -> service.complete(userId, "SE220001", activeCvId, exactlySeventeen, "0901234567"));
    }

    @Test
    @DisplayName("UT-ONB-003 [A]: complete rejects duplicate onboarding attempt and inactive curriculum")
    void completeRejectsInactiveCurriculumAndDuplicateOnboarding() {
        LocalDate validDob = LocalDate.now().minusYears(19);

        ResponseStatusException inactive = assertThrows(ResponseStatusException.class,
                () -> service.complete(userId, "SE170001", inactiveCvId, validDob, "0901234567"));
        assertEquals(HttpStatus.NOT_FOUND, inactive.getStatusCode());

        service.complete(userId, "SE220001", activeCvId, validDob, "0901234567");

        ResponseStatusException secondAttempt = assertThrows(ResponseStatusException.class,
                () -> service.complete(userId, "SE220002", activeCvId, validDob, "0901234567"));
        assertEquals(HttpStatus.CONFLICT, secondAttempt.getStatusCode());
    }
}
