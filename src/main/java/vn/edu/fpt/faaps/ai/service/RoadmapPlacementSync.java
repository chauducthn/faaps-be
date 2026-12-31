package vn.edu.fpt.faaps.ai.service;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import org.springframework.jdbc.core.JdbcTemplate;
import vn.edu.fpt.faaps.ai.dto.StudentAiDtos.RoadmapCourseDto;
import vn.edu.fpt.faaps.ai.dto.StudentAiDtos.RoadmapSemesterDto;
import vn.edu.fpt.faaps.ai.dto.StudentAiDtos.StudyRoadmapDto;

/**
 * Makes the roadmap the student follows shape their curriculum plan (Curriculum Courses and the Study Journey
 * terms), so the two never tell different stories.
 *
 * <p>The plan is stored as course placements: the Draft (semester 99) is the next term the student can
 * register for (after the latest term in the transcript, never one that is already over), and the terms after it are curriculum semesters {@code current + 1, + 2 ...} (the "Plan Sem"
 * tabs). Each planned term of the roadmap is written to the matching place; the courses it schedules lose any
 * older placement (a course "removed from the Draft" would otherwise stay in the Course Pool). Passed courses and
 * courses being studied are never touched, and nothing outside the roadmap's planned terms changes.
 */
final class RoadmapPlacementSync {

    static final int DRAFT_SEM = 99;

    /** A curriculum course as the portal shows it: code, curriculum semester, and whether it is passed. */
    record PlanCourse(String code, int semesterNumber, boolean passed) {}

    /** Where each course goes: semester 99 = Draft, otherwise the curriculum semester of a Plan tab. */
    record Placement(String courseCode, int semesterNumber, String term) {}

    private final JdbcTemplate jdbc;
    /** The student's curriculum as the portal shows it (combo and electives resolved); null = stored curriculum. */
    private final Function<UUID, List<PlanCourse>> curriculum;

    private final java.util.function.Supplier<java.time.LocalDate> today;

    RoadmapPlacementSync(JdbcTemplate jdbc, Function<UUID, List<PlanCourse>> curriculum) {
        this(jdbc, curriculum, java.time.LocalDate::now);
    }

    RoadmapPlacementSync(JdbcTemplate jdbc, Function<UUID, List<PlanCourse>> curriculum,
            java.util.function.Supplier<java.time.LocalDate> today) {
        this.jdbc = jdbc;
        this.curriculum = curriculum;
        this.today = today;
    }

    /** What applying {@code roadmap} would write, without writing it. */
    List<Placement> plan(UUID studentId, StudyRoadmapDto roadmap) {
        if (roadmap == null || roadmap.semesters() == null || roadmap.semesters().isEmpty()) return List.of();
        // The planner's own first term. A transcript that is a term or more behind used to put the Draft on a term
        // already over, so the roadmap skipped it and the Draft stayed empty.
        String draftTerm = StudentRoadmapService.startTerm(latestTranscriptTerm(studentId), today.get());
        int currentSem = effectiveCurrentSemester(studentId);
        Set<String> open = openCourseCodes(studentId);
        List<Placement> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (RoadmapSemesterDto term : roadmap.semesters()) {
            String code = StudentRoadmapPlanner.normalizeTerm(term.semesterCode());
            Integer distance = code == null ? null : StudentRoadmapPlanner.termDistance(draftTerm, code);
            if (distance == null || distance < 1) {
                continue; // a term before the Draft (already under way) is not planned here
            }
            int k = distance - 1;
            int sem = k == 0 ? DRAFT_SEM : Math.min(98, currentSem + k);
            for (RoadmapCourseDto c : term.courses()) {
                String course = c.courseCode() == null ? "" : c.courseCode().strip().toUpperCase(Locale.ROOT);
                if (!course.isEmpty() && open.contains(course) && seen.add(course)) {
                    out.add(new Placement(course, sem, code));
                }
            }
        }
        return out;
    }

    /** Writes the roadmap's planned terms as the student's placements; returns what was written. */
    List<Placement> apply(UUID studentId, StudyRoadmapDto roadmap) {
        List<Placement> placements = plan(studentId, roadmap);
        if (placements.isEmpty()) return placements;
        String block = mainBlockCode();
        Timestamp now = Timestamp.valueOf(LocalDateTime.now().withNano(0));
        for (Placement p : placements) {
            jdbc.update("DELETE FROM student_block_placements WHERE student_id = ? AND course_code = ?",
                    studentId.toString(), p.courseCode());
            jdbc.update("""
                    INSERT INTO student_block_placements
                    (student_id, course_code, semester_number, block_code, plan_mode, note, updated_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?)
                    """, studentId.toString(), p.courseCode(), p.semesterNumber(), block,
                    p.semesterNumber() == DRAFT_SEM ? "DRAFT" : "CUSTOM", "From your roadmap (" + p.term() + ")", now);
        }
        return placements;
    }

    private String latestTranscriptTerm(UUID studentId) {
        List<String> codes = jdbc.query("""
                SELECT s.code FROM student_course_records r JOIN semesters s ON s.id = r.semester_id
                WHERE r.student_id = ? ORDER BY s.start_date DESC LIMIT 1
                """, (rs, n) -> rs.getString(1), studentId.toString());
        if (codes.isEmpty()) return null;
        return StudentRoadmapPlanner.normalizeTerm(codes.get(0));
    }

    /**
     * The curriculum semester the student is in, as the portal computes it: the semester after the highest one
     * with every course passed, never below the profile's semester, never above the last semester.
     */
    int effectiveCurrentSemester(UUID studentId) {
        Map<String, String> status = statusByCode(studentId);
        Map<Integer, int[]> bySem = new LinkedHashMap<>();
        for (PlanCourse c : courses(studentId)) {
            if (c.semesterNumber() < 1) continue;
            int[] e = bySem.computeIfAbsent(c.semesterNumber(), k -> new int[2]);
            e[0]++;
            String st = status.get(c.code().toUpperCase(Locale.ROOT));
            if (c.passed() || "PASSED".equals(st) || "EXEMPTED".equals(st)) e[1]++;
        }
        int highestCompleted = 0;
        for (var e : bySem.entrySet()) {
            if (e.getValue()[0] > 0 && e.getValue()[0] == e.getValue()[1]) {
                highestCompleted = Math.max(highestCompleted, e.getKey());
            }
        }
        int maxSem = bySem.keySet().stream().mapToInt(Integer::intValue).max().orElse(1);
        int profile = 1;
        try {
            Integer v = jdbc.queryForObject("SELECT current_semester FROM students WHERE user_id = ?", Integer.class,
                    studentId.toString());
            if (v != null) profile = v;
        } catch (RuntimeException ignored) {
            // No profile semester: use the transcript alone.
        }
        return Math.min(Math.max(1, maxSem), Math.max(profile, highestCompleted + 1));
    }

    /** Curriculum courses not passed and not being studied: the only ones a roadmap may place. */
    /** The latest status of each course in the transcript, by code. */
    private Map<String, String> statusByCode(UUID studentId) {
        Map<String, String> status = new HashMap<>();
        jdbc.query("""
                SELECT UPPER(c.code), UPPER(r.status) FROM student_course_records r JOIN courses c ON c.id = r.course_id
                WHERE r.student_id = ? ORDER BY r.attempt_number
                """, rs -> {
            status.put(rs.getString(1), rs.getString(2));
        }, studentId.toString());
        return status;
    }

    private Set<String> openCourseCodes(UUID studentId) {
        Map<String, String> status = statusByCode(studentId);
        Set<String> out = new HashSet<>();
        for (PlanCourse c : courses(studentId)) {
            String code = c.code().toUpperCase(Locale.ROOT);
            String s = status.get(code);
            boolean done = c.passed() || "PASSED".equals(s) || "EXEMPTED".equals(s) || "IN_PROGRESS".equals(s)
                    || "STUDYING".equals(s);
            if (!done) out.add(code);
        }
        return out;
    }

    private List<PlanCourse> courses(UUID studentId) {
        if (curriculum != null) {
            try {
                List<PlanCourse> list = curriculum.apply(studentId);
                if (list != null && !list.isEmpty()) return list;
            } catch (RuntimeException ignored) {
                // Fall back to the stored curriculum.
            }
        }
        return jdbc.query("""
                SELECT c.code, cc.semester_number,
                       EXISTS (SELECT 1 FROM student_course_records r WHERE r.student_id = s.user_id
                               AND (r.course_id = c.id OR r.satisfied_via_course_id = c.id)
                               AND UPPER(r.status) IN ('PASSED', 'EXEMPTED')) AS passed
                FROM students s JOIN curriculum_courses cc ON cc.curriculum_version_id = s.curriculum_version_id
                JOIN courses c ON c.id = cc.course_id WHERE s.user_id = ?
                """, (rs, n) -> new PlanCourse(rs.getString(1), rs.getInt(2), rs.getBoolean(3)), studentId.toString());
    }

    private String mainBlockCode() {
        try {
            List<String> codes = jdbc.query("""
                    SELECT code FROM academic_blocks WHERE block_type = 'MAIN' AND is_active = 1 ORDER BY sort_order LIMIT 1
                    """, (rs, n) -> rs.getString(1));
            if (!codes.isEmpty()) return codes.get(0);
        } catch (RuntimeException ignored) {
            // No block configuration.
        }
        return "BLOCK_10W";
    }
}
