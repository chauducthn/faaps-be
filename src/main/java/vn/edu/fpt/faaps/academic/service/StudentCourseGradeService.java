package vn.edu.fpt.faaps.academic.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import vn.edu.fpt.faaps.academic.dto.TranscriptDtos.ImportRow;
import vn.edu.fpt.faaps.academic.service.GradingStructureParser.GradeComponent;
import vn.edu.fpt.faaps.academic.service.GradingStructureParser.GradingScheme;

/**
 * A student's marks for one course, entered column by column from the course's grading structure.
 *
 * <p>The average is the weighted mean of the columns. The course is passed when every column is entered, the
 * average reaches the pass mark and every column meets its own criteria (a zero where "&gt;0" is required, or a
 * final exam below its minimum, fails the course whatever the average). Once every column is entered the result is
 * written to the transcript (the attempt being studied, or a new attempt in the current term), so the curriculum,
 * GPA and roadmap all see it.
 */
@Service
public class StudentCourseGradeService {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final JdbcTemplate jdbc;
    private final CourseCompletionRules rules;
    private volatile boolean ready;

    public StudentCourseGradeService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        this.rules = new CourseCompletionRules(jdbc);
    }

    /**
     * Where a result goes: {@code termCode} (SU2026) when the student says when they took the course, else the
     * attempt being studied / the current term; {@code blockCode} (BLOCK_3W) when they say which block it ran in.
     */
    public record RecordOptions(String termCode, String blockCode) {
        public static final RecordOptions NONE = new RecordOptions(null, null);
    }

    public record GradeColumn(String key, String name, String category, BigDecimal weight, BigDecimal minScore,
            boolean mustBePositive, boolean finalExam, BigDecimal score, boolean meetsCriteria) {}

    /**
     * @param status NOT_STARTED, IN_PROGRESS (some columns missing), PASSED or FAILED
     * @param neededOnFinal the final exam mark still needed to pass when only final exam columns are missing;
     *     above 10 means the course can no longer be passed
     * @param transcriptStatus the status the transcript holds for this course, if any
     */
    public record GradeSheet(String courseId, String courseCode, String courseName, int credits,
            BigDecimal passMark, boolean fromSyllabus, List<GradeColumn> columns, BigDecimal average,
            boolean complete, String status, List<String> issues, BigDecimal neededOnFinal,
            String transcriptStatus, BigDecimal transcriptScore, String updatedAt, boolean syncedToTranscript,
            /** Academic rules the result already in the transcript breaks (e.g. recorded before them): reasons. */
            List<String> transcriptIssues) {}

    public GradeSheet sheet(UUID studentId, UUID courseId) {
        CourseRow course = course(courseId.toString());
        return build(studentId, course, current(studentId, course), false);
    }

    /**
     * The column marks that still describe the course. A complete set of marks is written to the transcript when it
     * is saved, so when the two disagree later the transcript was changed afterwards (an overall mark recorded, a new
     * transcript import): the marks are superseded and the sheet shows the transcript result. Nothing is deleted.
     */
    private Map<String, BigDecimal> current(UUID studentId, CourseRow course) {
        Map<String, BigDecimal> marks = stored(studentId, course.id());
        if (marks.isEmpty()) {
            return marks;
        }
        GradeSheet withMarks = build(studentId, course, marks, false);
        String[] record = transcript(studentId, course.id());
        if (!withMarks.complete() || withMarks.average() == null || record == null || record[1] == null) {
            return marks;
        }
        boolean disagree = withMarks.average().subtract(new BigDecimal(record[1])).abs()
                .compareTo(new BigDecimal("0.05")) >= 0;
        return disagree ? new LinkedHashMap<>() : marks;
    }

    /** Saves the entered marks (blank = not entered yet) and, when every column has a mark, the transcript. */
    @Transactional
    public GradeSheet save(UUID studentId, UUID courseId, Map<String, BigDecimal> scores) {
        return save(studentId, courseId, scores, RecordOptions.NONE);
    }

    /** {@link #save(UUID, UUID, Map)} with where the result goes when it reaches the transcript. */
    @Transactional
    public GradeSheet save(UUID studentId, UUID courseId, Map<String, BigDecimal> scores, RecordOptions options) {
        oneSaveAtATime(studentId);
        CourseRow course = course(courseId.toString());
        GradingScheme scheme = GradingStructureParser.parse(course.gradingStructure());
        Map<String, BigDecimal> clean = new LinkedHashMap<>();
        for (GradeComponent c : scheme.components()) {
            BigDecimal v = scores == null ? null : scores.get(c.key());
            if (v == null) {
                continue;
            }
            if (v.compareTo(BigDecimal.ZERO) < 0 || v.compareTo(BigDecimal.TEN) > 0) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "Marks are between 0 and 10 (" + c.name() + ": " + v.toPlainString() + ")");
            }
            clean.put(c.key(), v.setScale(2, RoundingMode.HALF_UP));
        }
        store(studentId, course.id(), clean);
        String block = rememberBlock(studentId, course.id(), options);
        GradeSheet sheet = build(studentId, course, clean, false);
        if (sheet.complete()) {
            syncTranscript(studentId, course, sheet.average(), sheet.status(), options.termCode(), block);
            return build(studentId, course, clean, true);
        }
        return sheet;
    }

    /**
     * Records only the overall result (the student knows the final mark, not each column): written straight to
     * the transcript. The column marks already entered are kept.
     */
    @Transactional
    public GradeSheet saveOverall(UUID studentId, UUID courseId, BigDecimal finalScore, boolean passed) {
        return saveOverall(studentId, courseId, finalScore, passed, RecordOptions.NONE);
    }

    @Transactional
    public GradeSheet saveOverall(UUID studentId, UUID courseId, BigDecimal finalScore, boolean passed,
            RecordOptions options) {
        oneSaveAtATime(studentId);
        CourseRow course = course(courseId.toString());
        if (finalScore != null && (finalScore.signum() < 0 || finalScore.compareTo(BigDecimal.TEN) > 0)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "The final mark is between 0 and 10");
        }
        String block = rememberBlock(studentId, course.id(), options);
        syncTranscript(studentId, course, finalScore == null ? null : finalScore.setScale(2, RoundingMode.HALF_UP),
                passed ? "PASSED" : "FAILED", options.termCode(), block);
        // Column marks from before no longer add up to the recorded result: clear them.
        store(studentId, course.id(), new LinkedHashMap<>());
        return build(studentId, course, new LinkedHashMap<>(), true);
    }

    /** The marks of {@code scores} laid over what is stored, without saving: what a proposal would lead to. */
    public GradeSheet preview(UUID studentId, UUID courseId, Map<String, BigDecimal> scores) {
        CourseRow course = course(courseId.toString());
        Map<String, BigDecimal> merged = new LinkedHashMap<>(current(studentId, course));
        if (scores != null) {
            merged.putAll(scores);
        }
        return build(studentId, course, merged, false);
    }

    /** Finds a course by code (any letter case), or null. */
    public String courseIdByCode(String code) {
        if (code == null || code.isBlank()) {
            return null;
        }
        List<String> ids = jdbc.query("SELECT id FROM courses WHERE UPPER(code) = ? ORDER BY code LIMIT 1",
                (rs, n) -> rs.getString(1), code.strip().toUpperCase(Locale.ROOT));
        return ids.isEmpty() ? null : ids.get(0);
    }

    // ---------------------------------------------------------------- computation

    private GradeSheet build(UUID studentId, CourseRow course, Map<String, BigDecimal> scores,
            boolean synced) {
        GradingScheme scheme = GradingStructureParser.parse(course.gradingStructure());
        BigDecimal totalWeight = GradingStructureParser.totalWeight(scheme.components());
        List<GradeColumn> columns = new ArrayList<>();
        List<String> issues = new ArrayList<>();
        BigDecimal weighted = BigDecimal.ZERO;
        BigDecimal missingWeight = BigDecimal.ZERO;
        BigDecimal missingFinalWeight = BigDecimal.ZERO;
        BigDecimal finalMin = BigDecimal.ZERO;
        boolean onlyFinalMissing = true;
        int entered = 0;
        for (GradeComponent c : scheme.components()) {
            BigDecimal score = scores.get(c.key());
            boolean meets = score == null || meetsCriteria(c, score);
            if (score != null) {
                entered++;
                weighted = weighted.add(score.multiply(c.weight()));
                if (!meets) {
                    issues.add(c.mustBePositive()
                            ? c.name() + " must be above 0"
                            : c.name() + " needs at least " + c.minScore().stripTrailingZeros().toPlainString());
                }
            } else {
                missingWeight = missingWeight.add(c.weight());
                if (c.finalExam()) {
                    missingFinalWeight = missingFinalWeight.add(c.weight());
                    if (c.minScore() != null && c.minScore().compareTo(finalMin) > 0) {
                        finalMin = c.minScore();
                    }
                } else {
                    onlyFinalMissing = false;
                }
            }
            columns.add(new GradeColumn(c.key(), c.name(), c.category(), c.weight(), c.minScore(),
                    c.mustBePositive(), c.finalExam(), score, meets));
        }
        boolean complete = entered == scheme.components().size();
        BigDecimal average = entered == 0 ? null
                : weighted.divide(totalWeight, 2, RoundingMode.HALF_UP);
        // While columns are missing, the average so far is over the entered weight only (a running mark).
        if (!complete && entered > 0) {
            BigDecimal enteredWeight = totalWeight.subtract(missingWeight);
            average = weighted.divide(enteredWeight, 2, RoundingMode.HALF_UP);
        }

        String status;
        if (entered == 0) {
            status = "NOT_STARTED";
        } else if (complete) {
            boolean passed = issues.isEmpty() && average.compareTo(scheme.passMark()) >= 0;
            status = passed ? "PASSED" : "FAILED";
            if (average.compareTo(scheme.passMark()) < 0) {
                issues.add(0, "Average " + average.toPlainString() + " is below the pass mark "
                        + scheme.passMark().stripTrailingZeros().toPlainString());
            }
        } else {
            status = "IN_PROGRESS";
        }

        BigDecimal neededOnFinal = null;
        if (!complete && entered > 0 && onlyFinalMissing && missingFinalWeight.signum() > 0) {
            BigDecimal need = scheme.passMark().multiply(totalWeight).subtract(weighted)
                    .divide(missingFinalWeight, 2, RoundingMode.UP);
            neededOnFinal = need.max(finalMin).max(BigDecimal.ZERO);
        }

        String[] record = transcript(studentId, course.id());
        String updatedAt = updatedAt(studentId, course.id());
        return new GradeSheet(course.id(), course.code(), course.name(), course.credits(), scheme.passMark(),
                scheme.fromSyllabus(), columns, average, complete, status, issues, neededOnFinal,
                record == null ? null : record[0], record == null || record[1] == null ? null : new BigDecimal(record[1]),
                updatedAt, synced, transcriptIssues(studentId, course.id(), record));
    }

    private static boolean meetsCriteria(GradeComponent c, BigDecimal score) {
        if (c.mustBePositive()) {
            return score.signum() > 0;
        }
        return c.minScore() == null || score.compareTo(c.minScore()) >= 0;
    }

    // ---------------------------------------------------------------- transcript

    /**
     * Writes the result to the transcript: the attempt being studied (or the one already recorded this term, or a
     * passed attempt being corrected) is updated; after a failed attempt in an earlier term, or with no attempt at
     * all, a new attempt is added to the current term.
     */
    /** The attempt a result is written to. */
    private record Target(String courseId, String semesterId, int attempt) {}

    /**
     * The attempt for a result: in {@code termCode} when given (that term's attempt, or a new one); otherwise the
     * attempt being studied, the one already recorded this term, or a passed attempt being corrected; after a
     * failed attempt in an earlier term, or with no attempt at all, a new attempt in the current term.
     */
    private Target target(UUID studentId, CourseRow course, String termCode) {
        List<Object[]> attempts = jdbc.query("""
                SELECT r.course_id, r.semester_id, r.attempt_number, r.status
                FROM student_course_records r JOIN semesters s ON s.id = r.semester_id
                WHERE r.student_id = ? AND (r.course_id = ? OR r.satisfied_via_course_id = ?)
                ORDER BY r.attempt_number DESC, s.start_date DESC
                """, (rs, n) -> new Object[] {rs.getString(1), rs.getString(2), rs.getInt(3), rs.getString(4)},
                studentId.toString(), course.id(), course.id());
        int nextAttempt = attempts.isEmpty() ? 1 : (Integer) attempts.get(0)[2] + 1;
        if (termCode != null && !termCode.isBlank()) {
            List<String> ids = jdbc.query("SELECT id FROM semesters WHERE UPPER(code) = ?", (rs, n) -> rs.getString(1),
                    termCode.strip().toUpperCase(Locale.ROOT));
            if (ids.isEmpty()) {
                throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, termCode + " is not a known term.");
            }
            for (Object[] a : attempts) {
                if (a[1].equals(ids.get(0))) {
                    return new Target((String) a[0], (String) a[1], (Integer) a[2]);
                }
            }
            return new Target(course.id(), ids.get(0), nextAttempt);
        }
        String currentSemester = currentSemesterId();
        if (attempts.isEmpty()) {
            return new Target(course.id(), currentSemester, 1);
        }
        Object[] latest = attempts.get(0);
        String latestStatus = String.valueOf(latest[3]).toUpperCase(Locale.ROOT);
        if ("FAILED".equals(latestStatus) && !latest[1].equals(currentSemester)) {
            return new Target(course.id(), currentSemester, nextAttempt);
        }
        return new Target((String) latest[0], (String) latest[1], (Integer) latest[2]);
    }

    /**
     * Writes the result to the transcript after checking it against the academic rules (prerequisites passed in
     * an earlier term, a real course, a term that has started): a result that breaks one is refused with the reason.
     */
    private void syncTranscript(UUID studentId, CourseRow course, BigDecimal score, String status, String termCode,
            String blockCode) {
        Target target = target(studentId, course, termCode);
        if (target.semesterId() == null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "No term is set up yet to record this result in. Ask an administrator to add the current term.");
        }
        List<CourseCompletionRules.Violation> broken = rules.check(studentId, target.courseId(), target.semesterId(),
                blockCode);
        if (!broken.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                    String.join(" ", broken.stream().map(CourseCompletionRules.Violation::message).toList()));
        }
        String code = jdbc.queryForObject("SELECT code FROM courses WHERE id = ?", String.class, target.courseId());
        String semesterCode = jdbc.queryForObject("SELECT code FROM semesters WHERE id = ?", String.class,
                target.semesterId());
        TranscriptScoreRecalculator.applyRowsAndRecalculate(jdbc, studentId, List.of(new ImportRow(0, code,
                semesterCode, score, status, target.attempt(), target.courseId(), target.semesterId(), null)), false);
    }

    /** The rules the latest recorded attempt breaks; a check that cannot run reports nothing. */
    private List<String> transcriptIssues(UUID studentId, String courseId, String[] record) {
        if (record == null || record[3] == null || record[4] == null) return List.of();
        try {
            return rules.check(studentId, record[4], record[3], storedBlock(studentId, courseId)).stream()
                    .map(CourseCompletionRules.Violation::message).toList();
        } catch (RuntimeException ex) {
            return List.of();
        }
    }

    /** What the rules say about recording a result for the course (where {@code options} puts it), without saving. */
    public List<CourseCompletionRules.Violation> checkResult(UUID studentId, UUID courseId, RecordOptions options) {
        CourseRow course = course(courseId.toString());
        Target target = target(studentId, course, options == null ? null : options.termCode());
        if (target.semesterId() == null) {
            return List.of(new CourseCompletionRules.Violation("TERM", "No term is set up yet to record results in."));
        }
        String block = options != null && options.blockCode() != null ? options.blockCode()
                : storedBlock(studentId, course.id());
        return rules.check(studentId, target.courseId(), target.semesterId(), block);
    }

    /**
     * Two saves of one student touch the same transcript rows and deadlock: the second waits here instead. This must
     * be the first read of the transaction, so that it also sees what the first save stored.
     */
    private void oneSaveAtATime(UUID studentId) {
        jdbc.query("SELECT user_id FROM students WHERE user_id = ? FOR UPDATE", rs -> { }, studentId.toString());
    }

    /** Saves the block the student named for this course (kept for later edits); returns the block in effect. */
    private String rememberBlock(UUID studentId, String courseId, RecordOptions options) {
        if (options != null && options.blockCode() != null && !options.blockCode().isBlank()) {
            ensureTable();
            String block = options.blockCode().strip().toUpperCase(Locale.ROOT);
            jdbc.update("""
                    INSERT INTO student_course_grade_sheets (student_id, course_id, scores_json, block_code, updated_at)
                    VALUES (?, ?, '{}', ?, CURRENT_TIMESTAMP)
                    ON DUPLICATE KEY UPDATE block_code = VALUES(block_code)
                    """, studentId.toString(), courseId, block);
            return block;
        }
        return storedBlock(studentId, courseId);
    }

    private String storedBlock(UUID studentId, String courseId) {
        ensureTable();
        List<String> rows = jdbc.query("""
                SELECT block_code FROM student_course_grade_sheets WHERE student_id = ? AND course_id = ?
                """, (rs, n) -> rs.getString(1), studentId.toString(), courseId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** The term marked current, else the one running today, else the latest that has started. */
    private String currentSemesterId() {
        List<String> ids = jdbc.query("SELECT id FROM semesters WHERE is_current = 1 ORDER BY start_date DESC LIMIT 1",
                (rs, n) -> rs.getString(1));
        if (ids.isEmpty()) {
            LocalDate today = LocalDate.now();
            ids = jdbc.query("""
                    SELECT id FROM semesters WHERE start_date <= ? ORDER BY
                      CASE WHEN end_date >= ? THEN 0 ELSE 1 END, start_date DESC LIMIT 1
                    """, (rs, n) -> rs.getString(1), java.sql.Date.valueOf(today), java.sql.Date.valueOf(today));
        }
        return ids.isEmpty() ? null : ids.get(0);
    }

    /** [status, final score] of the latest attempt, or null. */
    private String[] transcript(UUID studentId, String courseId) {
        List<String[]> rows = jdbc.query("""
                SELECT r.status, r.final_score, r.updated_at, r.semester_id, r.course_id FROM student_course_records r
                JOIN semesters s ON s.id = r.semester_id
                WHERE r.student_id = ? AND (r.course_id = ? OR r.satisfied_via_course_id = ?)
                ORDER BY r.attempt_number DESC, s.start_date DESC LIMIT 1
                """, (rs, n) -> new String[] {rs.getString(1), rs.getString(2),
                        rs.getTimestamp(3) == null ? null : rs.getTimestamp(3).toString(), rs.getString(4),
                        rs.getString(5)}, studentId.toString(), courseId,
                courseId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    // ---------------------------------------------------------------- storage

    private record CourseRow(String id, String code, String name, int credits, String gradingStructure) {}

    private CourseRow course(String courseId) {
        List<CourseRow> rows = jdbc.query("SELECT id, code, name, credits, grading_structure FROM courses WHERE id = ?",
                (rs, n) -> new CourseRow(rs.getString(1), rs.getString(2), rs.getString(3), rs.getInt(4),
                        rs.getString(5)), courseId);
        if (rows.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Course not found");
        }
        return rows.get(0);
    }

    private Map<String, BigDecimal> stored(UUID studentId, String courseId) {
        ensureTable();
        List<String> rows = jdbc.query("""
                SELECT scores_json FROM student_course_grade_sheets WHERE student_id = ? AND course_id = ?
                """, (rs, n) -> rs.getString(1), studentId.toString(), courseId);
        if (rows.isEmpty() || rows.get(0) == null) {
            return new LinkedHashMap<>();
        }
        try {
            return new LinkedHashMap<>(JSON.readValue(rows.get(0), new TypeReference<Map<String, BigDecimal>>() {}));
        } catch (Exception ex) {
            return new LinkedHashMap<>();
        }
    }

    private String updatedAt(UUID studentId, String courseId) {
        ensureTable();
        List<Timestamp> rows = jdbc.query("""
                SELECT updated_at FROM student_course_grade_sheets WHERE student_id = ? AND course_id = ?
                """, (rs, n) -> rs.getTimestamp(1), studentId.toString(), courseId);
        return rows.isEmpty() || rows.get(0) == null ? null : rows.get(0).toLocalDateTime().toString();
    }

    private void store(UUID studentId, String courseId, Map<String, BigDecimal> scores) {
        ensureTable();
        String json;
        try {
            json = JSON.writeValueAsString(scores);
        } catch (Exception ex) {
            throw new IllegalStateException("Could not store the marks", ex);
        }
        // The database clock, like the transcript's own timestamps.
        // One statement: an UPDATE that finds nothing locks the gap and deadlocks with a parallel INSERT.
        jdbc.update("""
                INSERT INTO student_course_grade_sheets (student_id, course_id, scores_json, updated_at)
                VALUES (?, ?, ?, CURRENT_TIMESTAMP)
                ON DUPLICATE KEY UPDATE scores_json = VALUES(scores_json), updated_at = CURRENT_TIMESTAMP
                """, studentId.toString(), courseId, json);
    }

    private void ensureTable() {
        if (ready) {
            return;
        }
        synchronized (this) {
            if (ready) {
                return;
            }
            jdbc.execute("""
                    CREATE TABLE IF NOT EXISTS student_course_grade_sheets (
                        student_id CHAR(36) NOT NULL,
                        course_id CHAR(36) NOT NULL,
                        scores_json TEXT NOT NULL,
                        block_code VARCHAR(32) NULL,
                        updated_at TIMESTAMP NULL,
                        PRIMARY KEY (student_id, course_id)
                    )
                    """);
            try {
                // Tables made before the block was recorded.
                jdbc.execute("ALTER TABLE student_course_grade_sheets ADD COLUMN block_code VARCHAR(32) NULL");
            } catch (RuntimeException alreadyThere) {
                // The column exists.
            }
            ready = true;
        }
    }
}
