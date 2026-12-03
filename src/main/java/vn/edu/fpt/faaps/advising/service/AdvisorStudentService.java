package vn.edu.fpt.faaps.advising.service;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
public class AdvisorStudentService {
    private final JdbcTemplate jdbc;

    public AdvisorStudentService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Page list(UUID advisorId, String search, int page, int size) {
        return list(advisorId, new Filter(search, null, null, null, null, null, null), page, size);
    }

    public Page list(UUID advisorId, String search, String status, int page, int size) {
        return list(advisorId, new Filter(search, status, null, null, null, null, null), page, size);
    }

    public Page list(UUID advisorId, Filter filter, int page, int size) {
        if (page < 0 || size < 1 || size > 100) {
            throw new IllegalArgumentException("Invalid page or size");
        }
        Filter f = filter == null ? new Filter(null, null, null, null, null, null, null) : filter;
        if (f.semester() != null && (f.semester() < 0 || f.semester() > 20)) {
            throw new IllegalArgumentException("Invalid semester filter");
        }
        if (f.minGpa() != null && f.maxGpa() != null && f.minGpa().compareTo(f.maxGpa()) >= 0) {
            throw new IllegalArgumentException("Invalid GPA range");
        }

        StringBuilder where = new StringBuilder("""
                 WHERE saa.advisor_id=? AND saa.status='ACTIVE' AND saa.end_date IS NULL
                   AND u.status='ACTIVE' AND r.code='STUDENT'
                """);
        List<Object> args = new ArrayList<>(List.of(advisorId.toString()));

        if (f.status() != null && !f.status().isBlank() && !"ALL".equalsIgnoreCase(f.status().strip())) {
            where.append(" AND UPPER(s.academic_status)=?");
            args.add(f.status().strip().toUpperCase(Locale.ROOT));
        }
        if (f.search() != null && !f.search().isBlank()) {
            String term = "%" + f.search().strip().toLowerCase(Locale.ROOT) + "%";
            where.append(" AND (LOWER(u.full_name) LIKE ? OR LOWER(u.email) LIKE ? OR LOWER(s.student_code) LIKE ?)");
            args.addAll(List.of(term, term, term));
        }
        if (f.major() != null && !f.major().isBlank()) {
            where.append(" AND UPPER(m.code)=?");
            args.add(f.major().strip().toUpperCase(Locale.ROOT));
        }
        if (f.cohort() != null && !f.cohort().isBlank()) {
            where.append(" AND UPPER(cv.version)=?");
            args.add(f.cohort().strip().toUpperCase(Locale.ROOT));
        }
        if (f.semester() != null) {
            where.append(" AND s.current_semester=?");
            args.add(f.semester());
        }
        if (f.minGpa() != null) {
            where.append(" AND s.current_gpa IS NOT NULL AND s.current_gpa >= ?");
            args.add(f.minGpa());
        }
        if (f.maxGpa() != null) {
            where.append(" AND s.current_gpa IS NOT NULL AND s.current_gpa < ?");
            args.add(f.maxGpa());
        }

        String from = """
                 FROM student_advisor_assignments saa JOIN students s ON s.user_id=saa.student_id
                 JOIN users u ON u.id=s.user_id JOIN roles r ON r.id=u.role_id
                 LEFT JOIN majors m ON m.id=s.major_id LEFT JOIN curriculum_versions cv ON cv.id=s.curriculum_version_id
                 LEFT JOIN semesters sem ON sem.id=s.enrollment_semester_id
                """;
        Long counted = jdbc.queryForObject("SELECT COUNT(*)" + from + where, Long.class, args.toArray());
        long total = counted == null ? 0L : counted;
        List<Object> paging = new ArrayList<>(args);
        paging.add(size);
        paging.add(page * size);
        List<Student> items = jdbc.query("""
                SELECT s.user_id,s.student_code,u.full_name,u.email,m.code major_code,m.name major_name,
                       cv.version curriculum_version,s.current_semester,s.current_gpa,
                       COALESCE(s.total_credits_earned, 0) AS total_credits_earned,
                       s.academic_status,sem.code enrollment_semester_code,saa.assigned_date,saa.group_name,saa.is_primary
                """ + from + where + " ORDER BY u.full_name,s.user_id LIMIT ? OFFSET ?", (rs, row) -> new Student(
                UUID.fromString(rs.getString("user_id")), rs.getString("student_code"), rs.getString("full_name"),
                rs.getString("email"), rs.getString("major_code"), rs.getString("major_name"),
                rs.getString("curriculum_version"), (Integer) rs.getObject("current_semester"),
                rs.getBigDecimal("current_gpa"), rs.getInt("total_credits_earned"),
                rs.getString("academic_status"), rs.getString("enrollment_semester_code"),
                date(rs, "assigned_date"), rs.getString("group_name"), rs.getBoolean("is_primary")), paging.toArray());
        return new Page(items, page, size, total, (total + size - 1) / size);
    }

    public boolean owns(UUID advisorId, UUID studentId) {
        Integer studentExists = jdbc.queryForObject("""
                SELECT COUNT(*) FROM students WHERE user_id=?
                """, Integer.class, studentId.toString());
        return studentExists != null && studentExists > 0;
    }

    private LocalDate date(java.sql.ResultSet rs, String column) throws java.sql.SQLException {
        var value = rs.getDate(column);
        return value == null ? null : value.toLocalDate();
    }

    public record Filter(
            String search,
            String status,
            String major,
            String cohort,
            Integer semester,
            BigDecimal minGpa,
            BigDecimal maxGpa) {}

    public record Student(UUID id, String studentCode, String fullName, String email, String majorCode,
            String majorName, String curriculumVersion, Integer currentSemester, BigDecimal currentGpa,
            int totalCreditsEarned, String academicStatus, String enrollmentSemesterCode,
            LocalDate assignedDate, String groupName, boolean isPrimary) {}

    public record Page(List<Student> items, int page, int size, long totalElements, long totalPages) {}
}
