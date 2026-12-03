package vn.edu.fpt.faaps.academic.service;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Student, semester and course ids by code, loaded once per attendance import.
 *
 * An attendance file holds one row per student and course (tens of thousands of rows), so looking each code up
 * with its own query, and with UPPER(code) that no index can serve, made a single import run for minutes. Codes
 * are matched case-insensitively, as those lookups did.
 */
final class AttendanceRefs {
    private final Map<String, String> studentIds;
    private final Map<String, String> semesterIds;
    private final Map<String, String> courseIds;

    private AttendanceRefs(Map<String, String> studentIds, Map<String, String> semesterIds,
            Map<String, String> courseIds) {
        this.studentIds = studentIds;
        this.semesterIds = semesterIds;
        this.courseIds = courseIds;
    }

    static AttendanceRefs load(JdbcTemplate jdbc) {
        return new AttendanceRefs(
                idsByCode(jdbc, "SELECT student_code, user_id FROM students"),
                idsByCode(jdbc, "SELECT code, id FROM semesters"),
                idsByCode(jdbc, "SELECT code, id FROM courses"));
    }

    String studentId(String code) {
        return studentIds.get(key(code));
    }

    String semesterId(String code) {
        return semesterIds.get(key(code));
    }

    String courseId(String code) {
        return courseIds.get(key(code));
    }

    static String key(String code) {
        return code == null ? "" : code.strip().toUpperCase(Locale.ROOT);
    }

    private static Map<String, String> idsByCode(JdbcTemplate jdbc, String sql) {
        Map<String, String> ids = new HashMap<>();
        jdbc.query(sql, rs -> {
            String code = rs.getString(1);
            if (code != null) {
                ids.putIfAbsent(key(code), rs.getString(2));
            }
        });
        return ids;
    }
}
