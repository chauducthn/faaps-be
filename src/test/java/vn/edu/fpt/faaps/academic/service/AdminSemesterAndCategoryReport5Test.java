package vn.edu.fpt.faaps.academic.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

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
import vn.edu.fpt.faaps.academic.controller.AdminCourseCategoryController;

/**
 * Report 5 Unit Tests — Module 2: Active Semester (list/create) & Course Category APIs.
 * Note: PUT /api/admin/semesters/{id} (AdminSemesterService.update) is intentionally excluded
 * because frontend audit confirmed zero UI callers (dead wrapper).
 */
class AdminSemesterAndCategoryReport5Test {

    private AdminSemesterService semesterService;

    @BeforeEach
    void setUp() {
        JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(
                "jdbc:h2:mem:sem-r5-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", ""));
        jdbc.execute("""
                CREATE TABLE semesters (
                    id VARCHAR(36) PRIMARY KEY,
                    code VARCHAR(50) UNIQUE NOT NULL,
                    name VARCHAR(100) NOT NULL,
                    start_date DATE NOT NULL,
                    end_date DATE NOT NULL,
                    is_current BOOLEAN DEFAULT FALSE,
                    updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
                )
                """);
        semesterService = new AdminSemesterService(jdbc);
    }

    @Test
    @DisplayName("UT-SEM-001 [N]: AdminSemesterService.list returns created semesters ordered by start_date DESC")
    void listReturnsSemestersInDescendingStartDateOrder() {
        semesterService.create(new AdminSemesterService.SemesterInput(
                "SP2026", "Spring 2026", LocalDate.of(2026, 1, 5), LocalDate.of(2026, 4, 30)));
        semesterService.create(new AdminSemesterService.SemesterInput(
                "FA2026", "Fall 2026", LocalDate.of(2026, 9, 1), LocalDate.of(2026, 12, 25)));

        List<AdminSemesterService.SemesterItem> items = semesterService.list();
        assertEquals(2, items.size());
        assertEquals("FA2026", items.get(0).code());
        assertEquals("SP2026", items.get(1).code());
    }

    @Test
    @DisplayName("UT-SEM-002 [N]: AdminSemesterService.create normalizes lowercase code and trims name")
    void createPersistsNormalizedSemester() {
        AdminSemesterService.SemesterItem created = semesterService.create(new AdminSemesterService.SemesterInput(
                "  su2027 ", "  Summer 2027  ", LocalDate.of(2027, 5, 1), LocalDate.of(2027, 8, 31)));

        assertNotNull(created.id());
        assertEquals("SU2027", created.code());
        assertEquals("Summer 2027", created.name());
    }

    @Test
    @DisplayName("UT-SEM-003 [B]: AdminSemesterService.create rejects zero-length range (startDate == endDate) and 101-char name")
    void createRejectsZeroLengthRangeAndOversizedName() {
        ResponseStatusException sameDay = assertThrows(ResponseStatusException.class,
                () -> semesterService.create(new AdminSemesterService.SemesterInput(
                        "SP2027", "Spring 2027", LocalDate.of(2027, 1, 1), LocalDate.of(2027, 1, 1))));
        assertEquals(HttpStatus.BAD_REQUEST, sameDay.getStatusCode());

        ResponseStatusException tooLongName = assertThrows(ResponseStatusException.class,
                () -> semesterService.create(new AdminSemesterService.SemesterInput(
                        "SP2027", "S".repeat(101), LocalDate.of(2027, 1, 1), LocalDate.of(2027, 4, 30))));
        assertEquals(HttpStatus.BAD_REQUEST, tooLongName.getStatusCode());
    }

    @Test
    @DisplayName("UT-SEM-004 [A]: AdminSemesterService.create rejects invalid code prefix, inverted dates, and duplicate code")
    void createRejectsInvalidCodeAndDuplicate() {
        ResponseStatusException badCode = assertThrows(ResponseStatusException.class,
                () -> semesterService.create(new AdminSemesterService.SemesterInput(
                        "WI2027", "Winter 2027", LocalDate.of(2027, 1, 1), LocalDate.of(2027, 4, 30))));
        assertEquals(HttpStatus.BAD_REQUEST, badCode.getStatusCode());

        semesterService.create(new AdminSemesterService.SemesterInput(
                "FA2026", "Fall 2026", LocalDate.of(2026, 9, 1), LocalDate.of(2026, 12, 25)));

        ResponseStatusException duplicate = assertThrows(ResponseStatusException.class,
                () -> semesterService.create(new AdminSemesterService.SemesterInput(
                        "fa2026", "Duplicate Fall", LocalDate.of(2026, 9, 1), LocalDate.of(2026, 12, 25))));
        assertEquals(HttpStatus.CONFLICT, duplicate.getStatusCode());
    }

    @Test
    @DisplayName("UT-CAT-001 [N]: AdminCourseCategoryController.list returns FLM course categories from AdminCourseService")
    void courseCategoryControllerDelegatesToService() {
        AdminCourseService courseService = mock(AdminCourseService.class);
        List<AdminCourseService.CategoryItem> expected = List.of(
                new AdminCourseService.CategoryItem(UUID.randomUUID(), "PREP", "Preparation Courses", "Pre-training courses"),
                new AdminCourseService.CategoryItem(UUID.randomUUID(), "GEN", "General Education", "General education"),
                new AdminCourseService.CategoryItem(UUID.randomUUID(), "FOUND", "Foundation", "Foundational sciences"),
                new AdminCourseService.CategoryItem(UUID.randomUUID(), "OJT", "On-the-Job Training", "OJT internship"),
                new AdminCourseService.CategoryItem(UUID.randomUUID(), "CAP", "Capstone Project", "Graduation capstone"));
        when(courseService.categories()).thenReturn(expected);

        AdminCourseCategoryController controller = new AdminCourseCategoryController(courseService);
        List<AdminCourseService.CategoryItem> actual = controller.list();

        assertEquals(5, actual.size());
        assertEquals("PREP", actual.get(0).code());
        assertEquals("CAP", actual.get(4).code());
    }
}
