package vn.edu.fpt.faaps.ai.service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import vn.edu.fpt.faaps.academic.dto.StudentPlanDtos.CoursePlan;
import vn.edu.fpt.faaps.academic.dto.StudentPlanDtos.TaskInput;
import vn.edu.fpt.faaps.academic.service.CourseLearningPlanService;
import vn.edu.fpt.faaps.academic.service.StudentCourseGradeService;
import vn.edu.fpt.faaps.academic.service.StudentCourseGradeService.GradeColumn;
import vn.edu.fpt.faaps.academic.service.StudentCourseGradeService.GradeSheet;

/**
 * The two student-data changes the AI advisor can prepare besides roadmap moves: putting courses into (or taking
 * them out of) the Draft term of Curriculum Courses, and recording marks for a course. Each is previewed first
 * (what changes, what to check) and applied only when the student presses Apply on the card.
 */
final class AiStudentActions {

    /** The Draft term of Curriculum Courses (student_block_placements.semester_number). */
    static final int DRAFT_SEM = 99;

    private final JdbcTemplate jdbc;
    private final StudentCourseGradeService grades;
    private final CourseLearningPlanService plans;

    /** The student's curriculum as the portal shows it (chosen combo and electives included), when available. */
    private final java.util.function.Function<UUID, Set<String>> effectiveCurriculum;

    AiStudentActions(JdbcTemplate jdbc, StudentCourseGradeService grades) {
        this(jdbc, grades, null);
    }

    AiStudentActions(JdbcTemplate jdbc, StudentCourseGradeService grades,
            java.util.function.Function<UUID, Set<String>> effectiveCurriculum) {
        this.jdbc = jdbc;
        this.grades = grades;
        this.plans = new CourseLearningPlanService(jdbc);
        this.effectiveCurriculum = effectiveCurriculum;
    }

    // ------------------------------------------------------------------ learning tasks

    /** A task the advisor wants to add; {@code dueDate} is ISO (2027-02-14) or null. */
    record TaskDraft(String title, String description, String dueDate, String resourceUrl) {}

    record TaskPreview(String courseId, String courseCode, List<TaskDraft> tasks, List<String> goals,
            List<String> changes, List<String> warnings) {}

    /** What adding {@code drafts} (and {@code goals}) to a course's learning plan would do; null when unknown. */
    TaskPreview previewTasks(UUID studentId, String courseCode, List<TaskDraft> drafts, List<String> goals) {
        Course c = course(courseCode);
        if (c == null) {
            return null;
        }
        List<String> warnings = new ArrayList<>();
        Set<String> curriculum = curriculumCodes(studentId);
        if (!curriculum.isEmpty() && !curriculum.contains(c.code().toUpperCase(Locale.ROOT))) {
            warnings.add(c.code() + " is not in your curriculum, so it has no learning plan.");
            return new TaskPreview(c.id(), c.code(), List.of(), List.of(), List.of(), warnings);
        }
        CoursePlan plan = latestPlan(studentId, c.id());
        Set<String> existing = new LinkedHashSet<>();
        if (plan != null) plan.tasks().forEach(t -> existing.add(t.title().strip().toLowerCase(Locale.ROOT)));
        List<TaskDraft> tasks = new ArrayList<>();
        List<String> changes = new ArrayList<>();
        int room = 100 - existing.size();
        for (TaskDraft d : drafts == null ? List.<TaskDraft>of() : drafts) {
            if (d == null || d.title() == null || d.title().isBlank()) continue;
            String title = d.title().strip();
            if (title.length() > 255) title = title.substring(0, 255);
            if (!existing.add(title.toLowerCase(Locale.ROOT))) {
                warnings.add("\"" + title + "\" is already in the plan: skipped.");
                continue;
            }
            if (tasks.size() >= room) {
                warnings.add("A plan holds at most 100 tasks: the rest were skipped.");
                break;
            }
            String due = null;
            if (d.dueDate() != null && !d.dueDate().isBlank()) {
                try {
                    due = java.time.LocalDate.parse(d.dueDate().strip()).toString();
                } catch (java.time.format.DateTimeParseException ex) {
                    warnings.add(title + ": \"" + d.dueDate() + "\" is not a date, so it has no deadline.");
                }
            }
            String url = d.resourceUrl() != null && d.resourceUrl().strip().matches("https?://\\S{3,995}")
                    ? d.resourceUrl().strip() : null;
            String description = d.description() == null || d.description().isBlank() ? null : d.description().strip();
            tasks.add(new TaskDraft(title, description, due, url));
            changes.add(c.code() + " + " + title + (due == null ? "" : " (due " + due + ")"));
        }
        List<String> currentGoals = plan == null ? List.of() : splitGoals(plan.header().learningGoal());
        List<String> newGoals = new ArrayList<>();
        for (String g : goals == null ? List.<String>of() : goals) {
            if (g != null && !g.isBlank() && currentGoals.stream().noneMatch(x -> x.equalsIgnoreCase(g.strip()))
                    && newGoals.size() < 12) {
                newGoals.add(g.strip());
                changes.add(c.code() + " goal + " + g.strip());
            }
        }
        if (plan == null && !tasks.isEmpty()) {
            warnings.add("This starts the learning plan of " + c.code() + ".");
        }
        if (plan == null && tasks.isEmpty() && !newGoals.isEmpty()) {
            warnings.add("Goals need at least one task in the plan: add a task too.");
            newGoals.clear();
            changes.removeIf(ch -> ch.contains(" goal + "));
        }
        return new TaskPreview(c.id(), c.code(), tasks, newGoals, changes, warnings);
    }

    /** Adds the tasks and goals to the course's learning plan (a new plan version; ticked tasks stay ticked). */
    CoursePlan applyTasks(UUID studentId, String courseId, List<TaskDraft> tasks, List<String> goals) {
        CoursePlan plan = latestPlan(studentId, courseId);
        List<TaskInput> all = new ArrayList<>();
        Set<String> titles = new LinkedHashSet<>();
        if (plan != null) {
            for (var t : plan.tasks()) {
                all.add(new TaskInput(t.title(), t.description(), t.dueDate(), t.resourceUrl()));
                titles.add(t.title().strip().toLowerCase(Locale.ROOT));
            }
        }
        for (TaskDraft d : tasks) {
            if (titles.add(d.title().strip().toLowerCase(Locale.ROOT)) && all.size() < 100) {
                all.add(new TaskInput(d.title(), d.description(),
                        d.dueDate() == null ? null : java.time.LocalDate.parse(d.dueDate()), d.resourceUrl()));
            }
        }
        List<String> allGoals = new ArrayList<>(plan == null ? List.of() : splitGoals(plan.header().learningGoal()));
        for (String g : goals) {
            if (allGoals.stream().noneMatch(x -> x.equalsIgnoreCase(g))) allGoals.add(g);
        }
        return plans.save(studentId, UUID.fromString(courseId), String.join("\n", allGoals), all);
    }

    private CoursePlan latestPlan(UUID studentId, String courseId) {
        return plans.list(studentId).stream().filter(p -> courseId.equals(p.header().courseId())).findFirst()
                .orElse(null);
    }

    private static List<String> splitGoals(String text) {
        List<String> out = new ArrayList<>();
        if (text != null) {
            for (String line : text.split("\\r?\\n")) {
                if (!line.isBlank()) out.add(line.strip());
            }
        }
        return out;
    }

    // ------------------------------------------------------------------ Draft

    /** What a Draft change would do. {@code add}/{@code remove} hold the course codes that will be applied. */
    record DraftPreview(List<String> add, List<String> remove, List<String> changes, List<String> warnings) {}

    DraftPreview previewDraft(UUID studentId, List<String> addCodes, List<String> removeCodes) {
        List<String> add = new ArrayList<>();
        List<String> remove = new ArrayList<>();
        List<String> changes = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        Set<String> curriculum = curriculumCodes(studentId);
        for (String raw : distinct(addCodes)) {
            Course c = course(raw);
            if (c == null) {
                warnings.add(raw + " is not a course in FAAPS: skipped.");
                continue;
            }
            if (!curriculum.isEmpty() && !curriculum.contains(c.code().toUpperCase(Locale.ROOT))) {
                warnings.add(c.code() + " is not in your curriculum, so it cannot go into the Draft: skipped.");
                continue;
            }
            String status = latestStatus(studentId, c.id());
            if ("PASSED".equals(status) || "EXEMPTED".equals(status)) {
                warnings.add(c.code() + " is already passed: skipped.");
                continue;
            }
            if ("IN_PROGRESS".equals(status)) {
                warnings.add(c.code() + " is being studied this term: skipped.");
                continue;
            }
            warnings.addAll(missingPrerequisites(studentId, c));
            add.add(c.code());
            changes.add(c.code() + " " + c.name() + ": " + ("FAILED".equals(status) ? "Retake" : "Course Pool")
                    + " -> Draft");
        }
        for (String raw : distinct(removeCodes)) {
            Course c = course(raw);
            if (c == null) {
                warnings.add(raw + " is not a course in FAAPS: skipped.");
                continue;
            }
            remove.add(c.code());
            changes.add(c.code() + " " + c.name() + ": Draft -> Course Pool");
        }
        return new DraftPreview(add, remove, changes, warnings);
    }

    void applyDraft(UUID studentId, List<String> add, List<String> remove) {
        String block = mainBlockCode();
        Timestamp now = Timestamp.valueOf(LocalDateTime.now().withNano(0));
        for (String code : add) {
            String upper = code.toUpperCase(Locale.ROOT);
            jdbc.update("DELETE FROM student_block_placements WHERE student_id = ? AND course_code = ?",
                    studentId.toString(), upper);
            jdbc.update("""
                    INSERT INTO student_block_placements
                    (student_id, course_code, semester_number, block_code, plan_mode, note, updated_at)
                    VALUES (?, ?, ?, ?, 'DRAFT', 'Added by the AI advisor', ?)
                    """, studentId.toString(), upper, DRAFT_SEM, block, now);
        }
        for (String code : remove) {
            String upper = code.toUpperCase(Locale.ROOT);
            int removed = jdbc.update("""
                    DELETE FROM student_block_placements
                    WHERE student_id = ? AND course_code = ? AND semester_number = ? AND plan_mode = 'DRAFT'
                    """, studentId.toString(), upper, DRAFT_SEM);
            if (removed == 0) {
                // The course is in the Draft by default (its curriculum semester is the next one): keep it out.
                jdbc.update("DELETE FROM student_block_placements WHERE student_id = ? AND course_code = ?",
                        studentId.toString(), upper);
                jdbc.update("""
                        INSERT INTO student_block_placements
                        (student_id, course_code, semester_number, block_code, plan_mode, note, updated_at)
                        VALUES (?, ?, ?, 'NONE', 'EXCLUDED', 'Removed by the AI advisor', ?)
                        """, studentId.toString(), upper, DRAFT_SEM, now);
            }
        }
    }

    // ------------------------------------------------------------------ grades

    /** The marks a grade update would record, keyed by column. */
    /** {@code refused}: the academic rules do not allow it; {@code warnings} then holds the reasons. */
    record GradePreview(String courseId, String courseCode, Map<String, BigDecimal> scores, BigDecimal finalScore,
            Boolean passed, List<String> changes, List<String> warnings, boolean refused, String term,
            String block) {}

    /** Read-only view of a course's columns and marks, for the advisor to see before it proposes anything. */
    Map<String, Object> gradeSheet(UUID studentId, String courseCode) {
        Course c = course(courseCode);
        if (c == null) {
            return Map.of("error", courseCode + " is not a course in FAAPS");
        }
        GradeSheet sheet = grades.sheet(studentId, UUID.fromString(c.id()));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("course", c.code() + " " + c.name());
        out.put("pass_mark", sheet.passMark());
        out.put("columns", sheet.columns().stream().map(col -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("key", col.key());
            m.put("name", col.name());
            m.put("weight_percent", col.weight());
            m.put("criteria", criteria(col));
            m.put("mark", col.score() == null ? "not entered" : col.score());
            return m;
        }).toList());
        out.put("columns_without_marks", sheet.columns().stream().filter(col -> col.score() == null)
                .map(col -> col.name() + " (" + col.weight().stripTrailingZeros().toPlainString() + "%)").toList());
        out.put("average", sheet.average() == null ? "none yet" : sheet.average());
        out.put("status", sheet.status());
        if (sheet.neededOnFinal() != null) {
            out.put("needed_on_final_exam", sheet.neededOnFinal());
        }
        out.put("transcript_status", sheet.transcriptStatus() == null ? "not recorded" : sheet.transcriptStatus());
        out.put("transcript_mark", sheet.transcriptScore() == null ? "none" : sheet.transcriptScore());
        if (sheet.columns().stream().anyMatch(col -> col.score() != null)) {
            out.put("note", "Recording only an overall mark (final_score) clears the column marks above: ask the "
                    + "student first.");
        }
        return out;
    }

    /**
     * @param named marks by column key or column name (any case; a unique partial name also matches)
     * @return null when the course is unknown
     */
    GradePreview previewGrades(UUID studentId, String courseCode, Map<String, BigDecimal> named,
            BigDecimal finalScore, Boolean passed) {
        return previewGrades(studentId, courseCode, named, finalScore, passed, null, null);
    }

    /**
     * @param term the term the student says they took the course in, or null
     * @param block the block they say it ran in, or null
     */
    GradePreview previewGrades(UUID studentId, String courseCode, Map<String, BigDecimal> named,
            BigDecimal finalScore, Boolean passed, String term, String block) {
        var options = new StudentCourseGradeService.RecordOptions(blankToNull(term), blankToNull(block));
        Course c = course(courseCode);
        if (c == null) {
            return null;
        }
        UUID courseId = UUID.fromString(c.id());
        GradeSheet current = grades.sheet(studentId, courseId);
        List<String> changes = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        Map<String, BigDecimal> scores = new LinkedHashMap<>();
        for (Map.Entry<String, BigDecimal> e : named.entrySet()) {
            GradeColumn col = match(current.columns(), e.getKey());
            BigDecimal v = e.getValue();
            if (col == null) {
                warnings.add("\"" + e.getKey() + "\" is not a grade column of " + c.code() + ": skipped.");
            } else if (v == null || v.signum() < 0 || v.compareTo(BigDecimal.TEN) > 0) {
                warnings.add(col.name() + ": marks are between 0 and 10, skipped.");
            } else {
                BigDecimal mark = v.setScale(2, RoundingMode.HALF_UP);
                scores.put(col.key(), mark);
                changes.add(c.code() + " " + col.name() + ": " + mark(col.score()) + " -> " + mark(mark));
            }
        }
        if (!scores.isEmpty()) {
            GradeSheet after = grades.preview(studentId, courseId, scores);
            changes.add(c.code() + " result: " + result(current) + " -> " + result(after));
            if (!after.complete()) {
                long missing = after.columns().stream().filter(col -> col.score() == null).count();
                warnings.add(missing + " column(s) still have no mark: the transcript is updated once every "
                        + "column is entered.");
                if (after.neededOnFinal() != null) {
                    warnings.add("To pass, the final exam needs at least " + after.neededOnFinal().toPlainString()
                            + (after.neededOnFinal().compareTo(BigDecimal.TEN) > 0 ? " (no longer reachable)." : "."));
                }
            }
            warnings.addAll(after.issues());
            if (after.complete()) {
                // Every column has a mark: the result reaches the transcript, so the academic rules apply.
                List<String> refused = refusals(studentId, courseId, options);
                if (!refused.isEmpty()) {
                    return new GradePreview(c.id(), c.code(), Map.of(), null, null, List.of(), refused, true,
                            options.termCode(), options.blockCode());
                }
            }
            return new GradePreview(c.id(), c.code(), scores, null, null, changes, warnings, false,
                    options.termCode(), options.blockCode());
        }
        if (finalScore != null) {
            if (finalScore.signum() < 0 || finalScore.compareTo(BigDecimal.TEN) > 0) {
                warnings.add("The final mark must be between 0 and 10.");
                return new GradePreview(c.id(), c.code(), Map.of(), null, null, List.of(), warnings, false, null, null);
            }
            List<String> refused = refusals(studentId, courseId, options);
            if (!refused.isEmpty()) {
                return new GradePreview(c.id(), c.code(), Map.of(), null, null, List.of(), refused, true,
                        options.termCode(), options.blockCode());
            }
            boolean isPassed = passed != null ? passed : finalScore.compareTo(current.passMark()) >= 0;
            BigDecimal mark = finalScore.setScale(2, RoundingMode.HALF_UP);
            changes.add(c.code() + " final mark: " + mark(current.transcriptScore()) + " -> " + mark(mark)
                    + (isPassed ? " (PASSED)" : " (FAILED)"));
            // Recording only the overall mark clears the column marks (they would no longer add up to it).
            List<String> entered = current.columns().stream().filter(col -> col.score() != null)
                    .map(col -> col.name() + " " + mark(col.score())).toList();
            warnings.add(entered.isEmpty()
                    ? "Recorded as the overall result in the transcript; the grade columns stay empty."
                    : "Recorded as the overall result in the transcript. This clears your current column marks: "
                            + String.join(", ", entered) + ".");
            if (options.termCode() != null) {
                changes.set(changes.size() - 1, changes.get(changes.size() - 1) + " in " + options.termCode());
            }
            return new GradePreview(c.id(), c.code(), Map.of(), mark, isPassed, changes, warnings, false,
                    options.termCode(), options.blockCode());
        }
        return new GradePreview(c.id(), c.code(), Map.of(), null, null, List.of(), warnings, false, null, null);
    }

    private List<String> refusals(UUID studentId, UUID courseId, StudentCourseGradeService.RecordOptions options) {
        try {
            return grades.checkResult(studentId, courseId, options).stream()
                    .map(vn.edu.fpt.faaps.academic.service.CourseCompletionRules.Violation::message).toList();
        } catch (org.springframework.web.server.ResponseStatusException ex) {
            return List.of(ex.getReason() == null ? "This result cannot be recorded." : ex.getReason());
        }
    }

    private static String blankToNull(String v) {
        return v == null || v.isBlank() ? null : v.strip();
    }

    GradeSheet applyGrades(UUID studentId, String courseId, Map<String, BigDecimal> scores, BigDecimal finalScore,
            Boolean passed) {
        return applyGrades(studentId, courseId, scores, finalScore, passed, null, null);
    }

    GradeSheet applyGrades(UUID studentId, String courseId, Map<String, BigDecimal> scores, BigDecimal finalScore,
            Boolean passed, String term, String block) {
        UUID id = UUID.fromString(courseId);
        var options = new StudentCourseGradeService.RecordOptions(blankToNull(term), blankToNull(block));
        if (scores != null && !scores.isEmpty()) {
            Map<String, BigDecimal> merged = new LinkedHashMap<>();
            for (GradeColumn col : grades.sheet(studentId, id).columns()) {
                if (col.score() != null) {
                    merged.put(col.key(), col.score());
                }
            }
            merged.putAll(scores);
            return grades.save(studentId, id, merged, options);
        }
        return grades.saveOverall(studentId, id, finalScore, passed == null || passed, options);
    }

    // ------------------------------------------------------------------ helpers

    private record Course(String id, String code, String name) {}

    private Course course(String code) {
        if (code == null || code.isBlank()) {
            return null;
        }
        List<Course> rows = jdbc.query("SELECT id, code, name FROM courses WHERE UPPER(code) = ? ORDER BY code LIMIT 1",
                (rs, n) -> new Course(rs.getString(1), rs.getString(2), rs.getString(3)),
                code.strip().toUpperCase(Locale.ROOT));
        return rows.isEmpty() ? null : rows.get(0);
    }

    Set<String> curriculumCodes(UUID studentId) {
        if (effectiveCurriculum != null) {
            try {
                Set<String> codes = effectiveCurriculum.apply(studentId);
                if (codes != null && !codes.isEmpty()) return codes;
            } catch (RuntimeException ignored) {
                // Fall back to the curriculum as stored.
            }
        }
        try {
            return new LinkedHashSet<>(jdbc.query("""
                    SELECT UPPER(c.code) FROM curriculum_courses cc
                    JOIN students s ON s.curriculum_version_id = cc.curriculum_version_id
                    JOIN courses c ON c.id = cc.course_id WHERE s.user_id = ?
                    """, (rs, n) -> rs.getString(1), studentId.toString()));
        } catch (RuntimeException ex) {
            return Set.of();
        }
    }

    private String latestStatus(UUID studentId, String courseId) {
        List<String> rows = jdbc.query("""
                SELECT status FROM student_course_records
                WHERE student_id = ? AND (course_id = ? OR satisfied_via_course_id = ?)
                ORDER BY attempt_number DESC LIMIT 1
                """, (rs, n) -> rs.getString(1), studentId.toString(), courseId, courseId);
        return rows.isEmpty() || rows.get(0) == null ? null : rows.get(0).toUpperCase(Locale.ROOT);
    }

    private List<String> missingPrerequisites(UUID studentId, Course c) {
        List<String> out = new ArrayList<>();
        try {
            List<Integer> groups = jdbc.query("""
                    SELECT DISTINCT group_no FROM course_prerequisites WHERE course_id = ? AND type = 'PREREQUISITE'
                    ORDER BY group_no
                    """, (rs, n) -> rs.getInt(1), c.id());
            for (int group : groups) {
                Integer met = jdbc.queryForObject("""
                        SELECT COUNT(*) FROM course_prerequisites p
                        JOIN student_course_records r ON r.course_id = p.prerequisite_course_id
                        WHERE p.course_id = ? AND p.group_no = ? AND p.type = 'PREREQUISITE'
                          AND r.student_id = ? AND r.status IN ('PASSED', 'EXEMPTED')
                        """, Integer.class, c.id(), group, studentId.toString());
                if (met == null || met == 0) {
                    List<String> codes = jdbc.query("""
                            SELECT pc.code FROM course_prerequisites p JOIN courses pc ON pc.id = p.prerequisite_course_id
                            WHERE p.course_id = ? AND p.group_no = ? AND p.type = 'PREREQUISITE' ORDER BY pc.code
                            """, (rs, n) -> rs.getString(1), c.id(), group);
                    out.add(c.code() + " needs " + String.join(" or ", codes)
                            + " passed first; it cannot be studied in the same term.");
                }
            }
        } catch (RuntimeException ignored) {
            // No prerequisite data: nothing to warn about.
        }
        return out;
    }

    private String mainBlockCode() {
        try {
            List<String> codes = jdbc.query("""
                    SELECT code FROM academic_blocks WHERE block_type = 'MAIN' AND is_active = 1
                    ORDER BY sort_order LIMIT 1
                    """, (rs, n) -> rs.getString(1));
            if (!codes.isEmpty()) {
                return codes.get(0);
            }
        } catch (RuntimeException ignored) {
            // Block configuration not set up: use the standard main block.
        }
        return "BLOCK_10W";
    }

    /** A column by key, exact name, or the only column whose name contains (or is contained in) the given text. */
    static GradeColumn match(List<GradeColumn> columns, String given) {
        if (given == null) {
            return null;
        }
        // The advisor often repeats a column as get_grade_sheet listed it, with its weight: "Small test 1 (20%)".
        String g = given.strip().replaceFirst("\\s*\\(\\s*\\d+(?:[.,]\\d+)?\\s*%\\s*\\)\\s*$", "").toLowerCase(Locale.ROOT);
        for (GradeColumn col : columns) {
            if (col.key().equalsIgnoreCase(g) || col.name().equalsIgnoreCase(g)) {
                return col;
            }
        }
        GradeColumn found = null;
        for (GradeColumn col : columns) {
            String name = col.name().toLowerCase(Locale.ROOT);
            if (name.contains(g) || g.contains(name)) {
                if (found != null) {
                    return null;
                }
                found = col;
            }
        }
        return found;
    }

    private static String criteria(GradeColumn col) {
        if (col.mustBePositive()) {
            return "must be above 0";
        }
        return col.minScore() == null ? "none" : "at least " + col.minScore().stripTrailingZeros().toPlainString();
    }

    private static String mark(BigDecimal v) {
        return v == null ? "—" : v.stripTrailingZeros().toPlainString();
    }

    private static String result(GradeSheet sheet) {
        String avg = sheet.average() == null ? "" : " " + sheet.average().toPlainString();
        return switch (sheet.status()) {
            case "PASSED" -> "Passed" + avg;
            case "FAILED" -> "Failed" + avg;
            case "IN_PROGRESS" -> "In progress" + avg;
            default -> "No marks";
        };
    }

    private static List<String> distinct(List<String> codes) {
        Set<String> out = new LinkedHashSet<>();
        if (codes != null) {
            for (String c : codes) {
                if (c != null && !c.isBlank()) {
                    out.add(c.strip());
                }
            }
        }
        return new ArrayList<>(out);
    }
}
