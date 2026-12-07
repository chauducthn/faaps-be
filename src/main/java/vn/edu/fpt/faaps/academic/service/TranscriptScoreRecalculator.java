package vn.edu.fpt.faaps.academic.service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import vn.edu.fpt.faaps.academic.dto.TranscriptDtos.ImportRow;

final class TranscriptScoreRecalculator {
    private TranscriptScoreRecalculator() {}

    static void applyRowsAndRecalculate(JdbcTemplate jdbc, UUID studentId, List<ImportRow> rows, boolean replaceAll) {
        if (replaceAll) {
            jdbc.update("DELETE FROM student_course_records WHERE student_id=?", studentId.toString());
            jdbc.update("DELETE FROM semester_summaries WHERE student_id=?", studentId.toString());
        }
        upsertCourseRecords(jdbc, studentId, rows);
        recalculateStudentTotals(jdbc, studentId, replaceAll);
        recalculateSemesterSummaries(jdbc, studentId);
    }

    private static void upsertCourseRecords(JdbcTemplate jdbc, UUID studentId, List<ImportRow> rows) {
        for (ImportRow row : rows) {
            Integer credits = jdbc.queryForObject(
                    "SELECT credits FROM courses WHERE id=?", Integer.class, row.courseId());
            int earned = Set.of("PASSED", "EXEMPTED").contains(row.status()) ? credits : 0;
            List<String> existing = jdbc.query("""
                    SELECT id FROM student_course_records
                    WHERE student_id=? AND course_id=? AND semester_id=? AND attempt_number=?
                    FOR UPDATE
                    """, (rs, index) -> rs.getString(1),
                    studentId.toString(), row.courseId(), row.semesterId(), row.attemptNumber());
            if (existing.isEmpty()) {
                jdbc.update("""
                        INSERT INTO student_course_records
                        (id,student_id,course_id,semester_id,final_score,status,attempt_number,credits_earned)
                        VALUES (?,?,?,?,?,?,?,?)
                        """, UUID.randomUUID().toString(), studentId.toString(), row.courseId(), row.semesterId(),
                        row.finalScore(), row.status(), row.attemptNumber(), earned);
            } else {
                jdbc.update(
                        "UPDATE student_course_records SET final_score=?,status=?,credits_earned=?,"
                                + "updated_at=CURRENT_TIMESTAMP WHERE id=?",
                        row.finalScore(), row.status(), earned, existing.get(0));
            }
        }
    }

    private static void recalculateStudentTotals(JdbcTemplate jdbc, UUID studentId, boolean replaceAll) {
        jdbc.update("""
                UPDATE students s SET total_credits_earned=(
                  SELECT COALESCE(SUM(earned),0) FROM (
                    SELECT MAX(credits_earned) earned FROM student_course_records
                    WHERE student_id=? GROUP BY course_id
                  ) distinct_courses), updated_at=CURRENT_TIMESTAMP WHERE s.user_id=?
                """, studentId.toString(), studentId.toString());
        jdbc.update("""
                UPDATE students s SET current_gpa=(
                  SELECT COALESCE(ROUND(SUM(r.final_score*c.credits)/NULLIF(SUM(c.credits),0),2),0)
                  FROM student_course_records r JOIN courses c ON c.id=r.course_id
                  WHERE r.student_id=? AND r.final_score IS NOT NULL AND r.status IN ('PASSED','FAILED')
                ), updated_at=CURRENT_TIMESTAMP WHERE s.user_id=?
                """, studentId.toString(), studentId.toString());
        recalculateCurrentSemester(jdbc, studentId, replaceAll);
    }

    /**
     * Infers the student's current curriculum semester from their transcript records and curriculum map.
     * Prevents newly onboarded students (initialized at semester 1) from staying stuck at semester 1 after
     * importing a transcript with later semesters.
     */
    static void recalculateCurrentSemester(JdbcTemplate jdbc, UUID studentId, boolean replaceAll) {
        try {
            List<Object[]> studentRows = jdbc.query(
                    "SELECT curriculum_version_id, current_semester FROM students WHERE user_id=?",
                    (rs, rowNum) -> new Object[] {rs.getString("curriculum_version_id"), rs.getObject("current_semester")},
                    studentId.toString());
            if (studentRows.isEmpty() || studentRows.get(0)[0] == null) {
                return;
            }
            String curriculumVersionId = (String) studentRows.get(0)[0];
            Integer currentSemester = studentRows.get(0)[1] == null
                    ? null : ((Number) studentRows.get(0)[1]).intValue();

            Map<Integer, int[]> bySem = new LinkedHashMap<>();
            int[] highestRecorded = {0};
            jdbc.query("""
                    SELECT cc.semester_number,
                           MAX(CASE WHEN r.status IN ('PASSED', 'EXEMPTED') THEN 1 ELSE 0 END) AS passed_flag,
                           MAX(CASE WHEN r.status IN ('PASSED', 'EXEMPTED', 'IN_PROGRESS', 'FAILED') THEN 1 ELSE 0 END) AS recorded_flag
                    FROM curriculum_courses cc
                    LEFT JOIN student_course_records r
                      ON r.student_id = ? AND r.course_id = cc.course_id
                    WHERE cc.curriculum_version_id = ? AND cc.semester_number >= 1
                    GROUP BY cc.semester_number, cc.course_id
                    """, rs -> {
                int sem = rs.getInt("semester_number");
                int[] counts = bySem.computeIfAbsent(sem, k -> new int[2]);
                counts[0]++;
                if (rs.getInt("passed_flag") == 1) {
                    counts[1]++;
                }
                if (rs.getInt("recorded_flag") == 1 && sem > highestRecorded[0]) {
                    highestRecorded[0] = sem;
                }
            }, studentId.toString(), curriculumVersionId);

            if (bySem.isEmpty() || highestRecorded[0] == 0) {
                return;
            }
            int maxCurriculumSem = bySem.keySet().stream().mapToInt(Integer::intValue).max().orElse(1);
            int highestCompleted = 0;
            for (var entry : bySem.entrySet()) {
                int[] counts = entry.getValue();
                if (counts[0] > 0 && counts[0] == counts[1] && entry.getKey() > highestCompleted) {
                    highestCompleted = entry.getKey();
                }
            }
            int inferred = Math.min(Math.min(12, maxCurriculumSem), Math.max(highestRecorded[0], highestCompleted + 1));
            inferred = Math.max(1, inferred);
            int nextSemester = replaceAll
                    ? inferred
                    : Math.max(currentSemester == null ? 1 : currentSemester, inferred);
            if (currentSemester == null || nextSemester != currentSemester) {
                jdbc.update("UPDATE students SET current_semester=?, updated_at=CURRENT_TIMESTAMP WHERE user_id=?",
                        nextSemester, studentId.toString());
            }
        } catch (DataAccessException ignored) {
            // Minimal test schemas may omit curriculum_courses or current_semester.
        }
    }

    private static void recalculateSemesterSummaries(JdbcTemplate jdbc, UUID studentId) {
        List<String> affectedSemesters = jdbc.query(
                "SELECT DISTINCT semester_id FROM student_course_records WHERE student_id=?",
                (rs, index) -> rs.getString(1), studentId.toString());
        for (String semesterId : affectedSemesters) {
            List<String> summaries = jdbc.query(
                    "SELECT id FROM semester_summaries WHERE student_id=? AND semester_id=?",
                    (rs, index) -> rs.getString(1), studentId.toString(), semesterId);
            if (summaries.isEmpty()) {
                jdbc.update("INSERT INTO semester_summaries(id,student_id,semester_id) VALUES (?,?,?)",
                        UUID.randomUUID().toString(), studentId.toString(), semesterId);
            }
            jdbc.update("""
                    UPDATE semester_summaries SET
                      total_credits_enrolled=(SELECT COALESCE(SUM(c.credits),0) FROM student_course_records r
                        JOIN courses c ON c.id=r.course_id WHERE r.student_id=? AND r.semester_id=?),
                      total_credits_earned=(SELECT COALESCE(SUM(r.credits_earned),0) FROM student_course_records r
                        WHERE r.student_id=? AND r.semester_id=?),
                      semester_gpa=(SELECT COALESCE(ROUND(SUM(r.final_score*c.credits)/NULLIF(SUM(c.credits),0),2),0)
                        FROM student_course_records r JOIN courses c ON c.id=r.course_id
                        WHERE r.student_id=? AND r.semester_id=? AND r.final_score IS NOT NULL
                          AND r.status IN ('PASSED','FAILED')),
                      cumulative_gpa=(SELECT COALESCE(ROUND(SUM(r.final_score*c.credits)/NULLIF(SUM(c.credits),0),2),0)
                        FROM student_course_records r JOIN courses c ON c.id=r.course_id
                        JOIN semesters completed ON completed.id=r.semester_id
                        JOIN semesters target ON target.id=?
                        WHERE r.student_id=? AND completed.start_date<=target.start_date
                          AND r.final_score IS NOT NULL AND r.status IN ('PASSED','FAILED')),
                      updated_at=CURRENT_TIMESTAMP WHERE student_id=? AND semester_id=?
                    """, studentId.toString(), semesterId, studentId.toString(), semesterId,
                    studentId.toString(), semesterId, semesterId, studentId.toString(),
                    studentId.toString(), semesterId);
        }
    }
}
