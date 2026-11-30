package vn.edu.fpt.faaps.advising.service;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.http.HttpStatus;

@Service
public class AdvisingAnalyticsQuery {
    private final JdbcTemplate jdbc;
    private final AdvisingOutcomeCalculator outcome;

    public AdvisingAnalyticsQuery(JdbcTemplate jdbc,
            @Value("${faaps.reports.improvement-threshold:0.3}") BigDecimal threshold) {
        this.jdbc = jdbc;
        this.outcome = new AdvisingOutcomeCalculator(threshold);
    }

    public Map<String, Object> activity(String advisorId, String semesterId) {
        List<Map<String, Object>> rows = sessionsRaw(advisorId, semesterId);
        Map<String, Integer> statusCounts = new LinkedHashMap<>(), modeCounts = new LinkedHashMap<>();
        Map<String, Integer> weekly = new LinkedHashMap<>();
        Map<String, Integer> weeklyCompleted = new LinkedHashMap<>();
        java.util.Set<String> students = new java.util.HashSet<>();
        int completed = 0, noShow = 0, rejectExpire = 0, reportDue = 0, reportOnTime = 0, confirmed = 0;
        double confirmHours = 0;
        for (Map<String, Object> row : rows) {
            String status = str(row.get("status")), mode = str(row.get("consultationMode"));
            statusCounts.merge(status, 1, Integer::sum);
            modeCounts.merge(mode.isBlank() ? "UNKNOWN" : mode, 1, Integer::sum);
            students.add(str(row.get("studentId")));
            String week = str(row.get("weekStart"));
            weekly.merge(week, 1, Integer::sum);
            if ("COMPLETED".equals(status)) { completed++; weeklyCompleted.merge(week, 1, Integer::sum); }
            if ("NO_SHOW".equals(status)) noShow++;
            if ("REJECTED".equals(status) || "EXPIRED".equals(status)) rejectExpire++;
            if ("COMPLETED".equals(status) || "AWAITING_REPORT".equals(status)) {
                reportDue++;
                Timestamp submitted = (Timestamp) row.get("reportSubmittedAt");
                Timestamp ended = (Timestamp) row.get("endedAt");
                if (submitted != null && ended != null
                        && !submitted.toInstant().isAfter(ended.toInstant().plusSeconds(48 * 3600))) reportOnTime++;
            }
            Timestamp created = (Timestamp) row.get("createdAt"), accepted = (Timestamp) row.get("confirmedAt");
            if (created != null && accepted != null) {
                confirmed++;
                confirmHours += (accepted.getTime() - created.getTime()) / 3_600_000.0;
            }
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("semesterId", semesterId);
        result.put("totalSessions", rows.size());
        result.put("completedSessions", completed);
        result.put("noShowSessions", noShow);
        result.put("distinctStudents", students.size());
        result.put("statusCounts", statusCounts);
        result.put("modeCounts", modeCounts);
        result.put("noShowRate", percent(noShow, rows.size()));
        result.put("rejectExpireRate", percent(rejectExpire, rows.size()));
        result.put("averageConfirmHours", confirmed == 0 ? null : confirmHours / confirmed);
        result.put("onTimeReportRate", percent(reportOnTime, reportDue));
        Map<String, Object> ratings = jdbc.queryForMap("""
                SELECT AVG(r.overall) AS overall, AVG(r.criterion_1) AS c1,
                       AVG(r.criterion_2) AS c2, AVG(r.criterion_3) AS c3
                FROM appointment_ratings r JOIN advising_sessions s ON s.id=r.session_id
                WHERE s.advisor_id=? AND r.rater_role='STUDENT'
                """ + semesterCondition(semesterId, "s"), args(advisorId, semesterId));
        result.put("averageStudentRating", ratings.get("overall"));
        result.put("averageCriterion1", ratings.get("c1"));
        result.put("averageCriterion2", ratings.get("c2"));
        result.put("averageCriterion3", ratings.get("c3"));
        result.put("weeklyActivity", weekly.entrySet().stream().map(e -> Map.of(
                "weekStart", e.getKey(), "sessions", e.getValue(), "completed", weeklyCompleted.getOrDefault(e.getKey(), 0))).toList());
        return result;
    }

    public List<Map<String, Object>> outcomes(String advisorId, String semesterId) {
        String sql = """
                SELECT s.student_id AS studentId,u.full_name AS studentName,st.student_code AS studentCode,
                       COUNT(*) AS sessionCount, sem.id AS semesterId,sem.start_date AS semesterStart
                FROM advising_sessions s JOIN users u ON u.id=s.student_id
                LEFT JOIN students st ON st.user_id=s.student_id
                JOIN semesters sem ON DATE(s.scheduled_at) BETWEEN sem.start_date AND sem.end_date
                WHERE s.advisor_id=?
                """ + semesterCondition(semesterId, "s") + " GROUP BY s.student_id,u.full_name,st.student_code,sem.id,sem.start_date ORDER BY sem.start_date DESC,u.full_name";
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> row : jdbc.queryForList(sql, args(advisorId, semesterId))) {
            String studentId = str(row.get("studentId")), term = str(row.get("semesterId"));
            Snapshot current = snapshot(studentId, term);
            String nextId = jdbc.query("""
                    SELECT n.id FROM semesters n JOIN semesters s ON s.id=?
                    WHERE n.start_date>s.end_date ORDER BY n.start_date LIMIT 1
                    """, (rs, index) -> rs.getString(1), term).stream().findFirst().orElse(null);
            Snapshot next = nextId == null ? null : snapshot(studentId, nextId);
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("studentId", studentId);
            item.put("studentName", row.get("studentName"));
            item.put("studentCode", row.get("studentCode"));
            item.put("semesterId", term);
            item.put("sessionCount", row.get("sessionCount"));
            item.put("semesterGpa", current == null ? null : current.gpa());
            item.put("nextSemesterGpa", next == null ? null : next.gpa());
            item.put("gpaDelta", current == null || next == null || current.gpa() == null || next.gpa() == null
                    ? null : next.gpa().subtract(current.gpa()));
            item.put("academicStanding", current == null ? null : current.standing());
            item.put("nextAcademicStanding", next == null ? null : next.standing());
            item.put("failedCoursesDelta", current == null || next == null ? null : next.failed() - current.failed());
            item.put("warningsDelta", current == null || next == null ? null : next.warnings() - current.warnings());
            item.put("outcomeLabel", outcome.classify(current == null ? null : current.forOutcome(),
                    next == null ? null : next.forOutcome()));
            item.put("advisorRatingAverage", jdbc.queryForObject("""
                    SELECT AVG(r.overall) FROM appointment_ratings r JOIN advising_sessions s ON s.id=r.session_id
                    WHERE s.advisor_id=? AND s.student_id=? AND r.rater_role='ADVISOR'
                    """ + semesterCondition(semesterId, "s"), BigDecimal.class, args(advisorId, studentId, semesterId)));
            result.add(item);
        }
        return result;
    }

    public Map<String, Object> timeline(String advisorId, String studentId) {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM advising_sessions WHERE advisor_id=? AND student_id=?",
                Integer.class, advisorId, studentId);
        if (count == null || count == 0) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Student not advised");
        List<Map<String, Object>> terms = new ArrayList<>();
        for (Map<String, Object> semester : jdbc.queryForList("SELECT id,code,name,start_date,end_date FROM semesters ORDER BY start_date")) {
            String termId = str(semester.get("id"));
            Snapshot s = snapshot(studentId, termId);
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("semesterId", termId);
            item.put("semesterCode", semester.get("code"));
            item.put("semesterName", semester.get("name"));
            item.put("semesterGpa", s == null ? null : s.gpa());
            item.put("cumulativeGpa", s == null ? null : s.cumulative());
            item.put("academicStanding", s == null ? null : s.standing());
            item.put("failedCourses", s == null ? null : s.failed());
            item.put("warnings", s == null ? null : s.warnings());
            item.put("appointments", jdbc.queryForList("""
                    SELECT id,scheduled_at AS scheduledAt,status,consultation_mode AS consultationMode
                    FROM advising_sessions WHERE advisor_id=? AND student_id=?
                    AND DATE(scheduled_at) BETWEEN ? AND ? ORDER BY scheduled_at
                    """, advisorId, studentId, semester.get("start_date"), semester.get("end_date")));
            terms.add(item);
        }
        Map<String, Object> student = jdbc.queryForMap("""
                SELECT u.full_name AS studentName,st.student_code AS studentCode FROM users u
                LEFT JOIN students st ON st.user_id=u.id WHERE u.id=?
                """, studentId);
        return Map.of("studentId", studentId, "studentName", student.get("studentName"),
                "studentCode", student.get("studentCode") == null ? "" : student.get("studentCode"), "semesters", terms);
    }

    private Snapshot snapshot(String studentId, String semesterId) {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT semester_gpa,cumulative_gpa,academic_standing FROM semester_summaries
                WHERE student_id=? AND semester_id=? ORDER BY updated_at DESC LIMIT 1
                """, studentId, semesterId);
        if (rows.isEmpty()) return null;
        Map<String, Object> row = rows.get(0);
        int failed = jdbc.queryForObject("SELECT COUNT(*) FROM student_course_records WHERE student_id=? AND semester_id=? AND status='FAILED'",
                Integer.class, studentId, semesterId);
        int warnings = jdbc.queryForObject("SELECT COUNT(*) FROM academic_warnings WHERE student_id=? AND semester_id=?",
                Integer.class, studentId, semesterId);
        return new Snapshot((BigDecimal) row.get("semester_gpa"), (BigDecimal) row.get("cumulative_gpa"),
                str(row.get("academic_standing")), failed, warnings);
    }

    private List<Map<String, Object>> sessionsRaw(String advisorId, String semesterId) {
        return jdbc.queryForList("""
                SELECT s.student_id AS studentId,s.status,s.consultation_mode AS consultationMode,
                       s.created_at AS createdAt,s.confirmed_at AS confirmedAt,
                       s.ended_at AS endedAt,s.report_submitted_at AS reportSubmittedAt,
                       DATE_FORMAT(DATE_SUB(DATE(s.scheduled_at),INTERVAL WEEKDAY(s.scheduled_at) DAY),'%Y-%m-%d') AS weekStart
                FROM advising_sessions s WHERE s.advisor_id=?
                """ + semesterCondition(semesterId, "s"), args(advisorId, semesterId));
    }

    private String semesterCondition(String semesterId, String alias) {
        return semesterId == null || semesterId.isBlank() ? "" : " AND EXISTS (SELECT 1 FROM semesters sem WHERE sem.id=? AND DATE("
                + alias + ".scheduled_at) BETWEEN sem.start_date AND sem.end_date)";
    }

    private Object[] args(Object first, String semesterId) {
        return semesterId == null || semesterId.isBlank() ? new Object[] {first} : new Object[] {first, semesterId};
    }

    private Object[] args(Object first, Object second, String semesterId) {
        return semesterId == null || semesterId.isBlank() ? new Object[] {first, second} : new Object[] {first, second, semesterId};
    }

    private String str(Object value) { return value == null ? "" : String.valueOf(value); }
    private double percent(int numerator, int denominator) { return denominator == 0 ? 0 : numerator * 100.0 / denominator; }
    private record Snapshot(BigDecimal gpa, BigDecimal cumulative, String standing, int failed, int warnings) {
        AdvisingOutcomeCalculator.Snapshot forOutcome() {
            return new AdvisingOutcomeCalculator.Snapshot(gpa, standing, failed, warnings);
        }
    }
}
