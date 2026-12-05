package vn.edu.fpt.faaps.academic.service;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import vn.edu.fpt.faaps.academic.service.AdminAttendanceService.AttendanceRecordItem;
import vn.edu.fpt.faaps.academic.service.AdminAttendanceService.AttendanceRecordPage;

final class AttendanceRecordQuery {
    private static final Set<String> VALID_RESULTS = Set.of("OK", "WARNING", "FAIL");
    private static final String BASE_FROM = """
            FROM student_course_attendance sca
            JOIN students s ON s.user_id = sca.student_id
            JOIN users u ON u.id = s.user_id
            JOIN courses c ON c.id = sca.course_id
            JOIN semesters sem ON sem.id = sca.semester_id
            LEFT JOIN majors m ON m.id = s.major_id
            LEFT JOIN curriculum_versions cv ON cv.id = s.curriculum_version_id
            """;

    private static final String SELECT_COLS = """
            SELECT sca.id, sca.student_id, s.student_code, u.full_name, u.email,
                   m.code AS major_code, cv.version AS cohort_version,
                   sem.code AS semester_code, c.code AS course_code, c.name AS course_name,
                   sca.total_sessions, sca.absent_sessions, sca.absent_rate, sca.result, sca.updated_at
            """;

    private final JdbcTemplate jdbc;
    private final AttendanceSchemaInitializer schema;

    AttendanceRecordQuery(JdbcTemplate jdbc, AttendanceSchemaInitializer schema) {
        this.jdbc = jdbc;
        this.schema = schema;
    }

    int deleteRecords(List<java.util.UUID> ids) {
        if (ids == null || ids.isEmpty()) {
            throw new IllegalArgumentException("Select at least one record to delete.");
        }
        if (ids.size() > 500) {
            throw new IllegalArgumentException("Delete at most 500 records at a time.");
        }
        schema.ensureSchema();
        List<String> distinct = ids.stream().filter(java.util.Objects::nonNull).map(java.util.UUID::toString).distinct().toList();
        if (distinct.isEmpty()) {
            throw new IllegalArgumentException("Select at least one record to delete.");
        }
        String placeholders = String.join(", ", java.util.Collections.nCopies(distinct.size(), "?"));
        return jdbc.update("DELETE FROM student_course_attendance WHERE id IN (" + placeholders + ")", distinct.toArray());
    }

    AttendanceRecordPage listRecords(String search, String semester, String result, int page, int size) {
        schema.ensureSchema();
        int safePage = Math.max(0, page);
        int safeSize = Math.max(1, Math.min(size, 100));

        StringBuilder where = new StringBuilder(" WHERE 1=1");
        List<Object> params = new ArrayList<>();

        if (search != null && !search.isBlank()) {
            String like = "%" + search.strip().toLowerCase(Locale.ROOT) + "%";
            where.append("""
                     AND (LOWER(s.student_code) LIKE ?
                       OR LOWER(u.full_name) LIKE ?
                       OR LOWER(u.email) LIKE ?
                       OR LOWER(c.code) LIKE ?
                       OR LOWER(c.name) LIKE ?)
                    """);
            params.add(like);
            params.add(like);
            params.add(like);
            params.add(like);
            params.add(like);
        }

        if (semester != null && !semester.isBlank()) {
            where.append(" AND UPPER(sem.code) = ?");
            params.add(semester.strip().toUpperCase(Locale.ROOT));
        }

        if (result != null && !result.isBlank()) {
            String normalized = result.strip().toUpperCase(Locale.ROOT);
            if (!"ALL".equals(normalized) && VALID_RESULTS.contains(normalized)) {
                where.append(" AND UPPER(sca.result) = ?");
                params.add(normalized);
            }
        }

        Long count = jdbc.queryForObject("SELECT COUNT(*) " + BASE_FROM + where, Long.class, params.toArray());
        long totalItems = count == null ? 0L : count;
        int totalPages = totalItems == 0 ? 1 : (int) ((totalItems + safeSize - 1) / safeSize);

        List<Object> pageParams = new ArrayList<>(params);
        pageParams.add(safeSize);
        pageParams.add(safePage * safeSize);

        String listSql = SELECT_COLS + BASE_FROM + where + """
                 ORDER BY CASE UPPER(sca.result) WHEN 'FAIL' THEN 0 WHEN 'WARNING' THEN 1 ELSE 2 END,
                          sca.absent_rate DESC, s.student_code ASC, c.code ASC
                 LIMIT ? OFFSET ?
                """;
        List<AttendanceRecordItem> items = jdbc.query(listSql, this::mapRow, pageParams.toArray());
        List<String> semesters = listSemesters();
        return new AttendanceRecordPage(items, safePage, safeSize, totalItems, totalPages, semesters);
    }

    List<AttendanceRecordItem> listByStudent(UUID studentId) {
        schema.ensureSchema();
        String sql = SELECT_COLS + BASE_FROM + """
                 WHERE sca.student_id = ?
                 ORDER BY sem.start_date DESC,
                          CASE UPPER(sca.result) WHEN 'FAIL' THEN 0 WHEN 'WARNING' THEN 1 ELSE 2 END,
                          sca.absent_rate DESC, c.code ASC
                """;
        return jdbc.query(sql, this::mapRow, studentId.toString());
    }

    private List<String> listSemesters() {
        return jdbc.query("""
                SELECT DISTINCT sem.code
                FROM student_course_attendance sca
                JOIN semesters sem ON sem.id = sca.semester_id
                ORDER BY sem.code DESC
                """, (rs, r) -> rs.getString("code"));
    }

    private AttendanceRecordItem mapRow(ResultSet rs, int rowNum) throws SQLException {
        Timestamp updated = rs.getTimestamp("updated_at");
        return new AttendanceRecordItem(
                rs.getString("id"),
                rs.getString("student_id"),
                rs.getString("student_code"),
                rs.getString("full_name"),
                rs.getString("email"),
                rs.getString("major_code"),
                rs.getString("cohort_version"),
                rs.getString("semester_code"),
                rs.getString("course_code"),
                rs.getString("course_name"),
                rs.getInt("total_sessions"),
                rs.getInt("absent_sessions"),
                rs.getBigDecimal("absent_rate"),
                rs.getString("result"),
                updated == null ? "" : updated.toInstant().toString());
    }
}
