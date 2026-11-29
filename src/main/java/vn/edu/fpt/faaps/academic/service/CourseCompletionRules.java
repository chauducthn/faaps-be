package vn.edu.fpt.faaps.academic.service;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * The academic rules a course result must respect before it is written to a student's transcript, whoever writes
 * it (the Grades page, the AI advisor). They come from the catalog and the transcript, never from hard-coded
 * courses:
 *
 * <ul>
 *   <li><b>Real course</b>: an elective slot of the curriculum ({@code SE_GRA_ELE}, {@code SE_COM*4_ELE}) is not a
 *       course; the course actually taken must be named.</li>
 *   <li><b>Term</b>: the term exists, has started, and is not before the student's first term.</li>
 *   <li><b>Prerequisites</b>: every prerequisite group of the course has one course passed (or exempted, with
 *       its minimum mark when one is set) in an earlier term. Passed in the same term is only possible when this
 *       course ran in a block that starts after the main block (the 3-week intensive block); the student has to
 *       say so.</li>
 * </ul>
 */
public final class CourseCompletionRules {

    private final JdbcTemplate jdbc;

    public CourseCompletionRules(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** A rule the result would break, with the reason in plain words. */
    public record Violation(String rule, String message) {}

    /**
     * @param courseId the course the result is for
     * @param semesterId the term it is recorded in
     * @param blockCode the block the course ran in (BLOCK_3W ...), or null when not stated
     */
    public List<Violation> check(UUID studentId, String courseId, String semesterId, String blockCode) {
        List<Violation> out = new ArrayList<>();
        Map<String, Object> course = jdbc.queryForMap("SELECT code, name FROM courses WHERE id = ?", courseId);
        String code = String.valueOf(course.get("code"));
        if (CourseMatchRules.parse(code) == null) {
            out.add(new Violation("ELECTIVE_SLOT", code + " is an elective slot of the curriculum, not a course. "
                    + "Record the course actually taken for it (its own code, e.g. SEP490), so its rules can be checked."));
            return out;
        }
        Term term = term(semesterId);
        if (term == null) {
            out.add(new Violation("TERM", "The term to record " + code + " in does not exist."));
            return out;
        }
        if (term.start().isAfter(LocalDate.now())) {
            out.add(new Violation("TERM", term.code() + " has not started yet, so " + code
                    + " cannot have a result in it."));
        }
        Term first = firstTerm(studentId);
        if (first != null && term.start().isBefore(first.start())) {
            out.add(new Violation("TERM", term.code() + " is before your first term (" + first.code() + ")."));
        }
        out.addAll(prerequisites(studentId, courseId, code, term, blockCode));
        return out;
    }

    private List<Violation> prerequisites(UUID studentId, String courseId, String code, Term term, String blockCode) {
        List<Violation> out = new ArrayList<>();
        Map<Integer, List<String[]>> groups = new LinkedHashMap<>();
        jdbc.query("""
                SELECT p.group_no, p.prerequisite_course_id, pc.code, p.minimum_score
                FROM course_prerequisites p JOIN courses pc ON pc.id = p.prerequisite_course_id
                WHERE p.course_id = ? AND p.type = 'PREREQUISITE' ORDER BY p.group_no, pc.code
                """, rs -> {
            groups.computeIfAbsent(rs.getInt(1), k -> new ArrayList<>()).add(new String[] {rs.getString(2),
                    rs.getString(3), rs.getBigDecimal(4) == null ? null : rs.getBigDecimal(4).toPlainString()});
        }, courseId);
        boolean laterBlock = runsAfterMainBlock(blockCode);
        for (List<String[]> group : groups.values()) {
            boolean metBefore = false;
            String sameTerm = null;
            for (String[] p : group) {
                for (Pass pass : passes(studentId, p[0])) {
                    if (p[2] != null && pass.score() != null && pass.score().compareTo(new BigDecimal(p[2])) < 0) {
                        continue;
                    }
                    if (pass.start().isBefore(term.start())) {
                        metBefore = true;
                    } else if (pass.start().isEqual(term.start())) {
                        sameTerm = p[1];
                    }
                }
            }
            if (metBefore) {
                continue;
            }
            String needed = String.join(" or ", group.stream().map(p -> p[1]).toList());
            if (sameTerm != null && laterBlock) {
                continue;
            }
            if (sameTerm != null) {
                out.add(new Violation("PREREQUISITE_SAME_TERM", code + " needs " + needed + " passed first. "
                        + sameTerm + " was passed in " + term.code() + ", the same term: that is only possible if "
                        + code + " ran in the 3-week block after it. Say which block " + code + " was in."));
            } else {
                out.add(new Violation("PREREQUISITE", code + " needs " + needed + " passed before "
                        + term.code() + ", and the transcript has no such pass, so " + code
                        + " cannot have been studied then."));
            }
        }
        return out;
    }

    private record Pass(LocalDate start, BigDecimal score) {}

    /** Passed (or exempted) attempts of a course, also through a course taken in its place. */
    private List<Pass> passes(UUID studentId, String courseId) {
        return jdbc.query("""
                SELECT s.start_date, r.final_score FROM student_course_records r JOIN semesters s ON s.id = r.semester_id
                WHERE r.student_id = ? AND (r.course_id = ? OR r.satisfied_via_course_id = ?)
                  AND UPPER(r.status) IN ('PASSED', 'EXEMPTED')
                """, (rs, n) -> new Pass(rs.getDate(1).toLocalDate(), rs.getBigDecimal(2)),
                studentId.toString(), courseId, courseId);
    }

    /** The 3-week intensive block runs after the main block of the same term; nothing else does. */
    private boolean runsAfterMainBlock(String blockCode) {
        if (blockCode == null || blockCode.isBlank()) return false;
        try {
            List<String> types = jdbc.query("SELECT block_type FROM academic_blocks WHERE UPPER(code) = ?",
                    (rs, n) -> rs.getString(1), blockCode.strip().toUpperCase(Locale.ROOT));
            if (!types.isEmpty()) {
                return "INTENSIVE".equalsIgnoreCase(types.get(0));
            }
        } catch (RuntimeException ignored) {
            // No block configuration: fall back to the code.
        }
        return blockCode.toUpperCase(Locale.ROOT).contains("3W");
    }

    private record Term(String code, LocalDate start) {}

    private Term term(String semesterId) {
        List<Term> rows = jdbc.query("SELECT code, start_date FROM semesters WHERE id = ?",
                (rs, n) -> new Term(rs.getString(1), rs.getDate(2).toLocalDate()), semesterId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** The student's first term: the enrollment term, else the earliest term in the transcript. */
    private Term firstTerm(UUID studentId) {
        try {
            List<Term> rows = jdbc.query("""
                    SELECT s.code, s.start_date FROM students st JOIN semesters s ON s.id = st.enrollment_semester_id
                    WHERE st.user_id = ?
                    """, (rs, n) -> new Term(rs.getString(1), rs.getDate(2).toLocalDate()), studentId.toString());
            if (!rows.isEmpty()) return rows.get(0);
        } catch (RuntimeException ignored) {
            // No enrollment term column: use the transcript.
        }
        List<Term> rows = jdbc.query("""
                SELECT s.code, s.start_date FROM student_course_records r JOIN semesters s ON s.id = r.semester_id
                WHERE r.student_id = ? ORDER BY s.start_date LIMIT 1
                """, (rs, n) -> new Term(rs.getString(1), rs.getDate(2).toLocalDate()), studentId.toString());
        return rows.isEmpty() ? null : rows.get(0);
    }
}
