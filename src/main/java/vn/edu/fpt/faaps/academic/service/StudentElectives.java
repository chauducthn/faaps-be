package vn.edu.fpt.faaps.academic.service;

import java.util.UUID;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * The combo and electives a student chose. The curriculum table only holds placeholders
 * for them, so a chosen course is not found there although the curriculum page lists it.
 */
final class StudentElectives {
    private final StudentAcademicQueryRepository queries;
    private final StudentFlmPreferencesService preferences;

    /** Built with the owning service: the preferences service may create its table here. */
    StudentElectives(JdbcTemplate jdbc) {
        this.queries = new StudentAcademicQueryRepository(jdbc);
        this.preferences = new StudentFlmPreferencesService(jdbc, new FlmSubjectGroupService(jdbc));
    }

    boolean contains(UUID studentId, UUID courseId) {
        try {
            var curriculum = queries.curriculum(studentId);
            if (curriculum == null || curriculum.id() == null) return false;
            return preferences.apply(studentId, curriculum.majorCode(), queries.curriculumCourses(studentId))
                    .stream().anyMatch(c -> courseId.toString().equals(c.courseId()));
        } catch (DataAccessException ignored) {
            return false; // Minimal test schemas have no elective tables.
        }
    }
}
