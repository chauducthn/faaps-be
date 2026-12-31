package vn.edu.fpt.faaps.ai.service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.server.ResponseStatusException;
import vn.edu.fpt.faaps.academic.service.CourseWorkloadService;
import vn.edu.fpt.faaps.ai.dto.StudentAiDtos.StudyGuideDto;
import vn.edu.fpt.faaps.ai.dto.StudentAiDtos.CustomRoadmapTermDto;
import vn.edu.fpt.faaps.ai.dto.StudentAiDtos.GenerateRoadmapDto;
import vn.edu.fpt.faaps.ai.dto.StudentAiDtos.GraduationOutlookDto;
import vn.edu.fpt.faaps.ai.dto.StudentAiDtos.RoadmapCourseDto;
import vn.edu.fpt.faaps.ai.dto.StudentAiDtos.RoadmapSemesterDto;
import vn.edu.fpt.faaps.ai.dto.StudentAiDtos.RoadmapVersionsDto;
import vn.edu.fpt.faaps.ai.dto.StudentAiDtos.SaveCustomRoadmapDto;
import vn.edu.fpt.faaps.ai.dto.StudentAiDtos.StudyRoadmapDto;
import vn.edu.fpt.faaps.ai.service.StudentRoadmapPlanner.PlannerCourse;
import vn.edu.fpt.faaps.ai.service.StudentRoadmapPlanner.PlannerInput;
import vn.edu.fpt.faaps.ai.service.StudentRoadmapPlanner.PlannerResult;
import vn.edu.fpt.faaps.ai.service.StudentRoadmapStore.StudentAcademicState;

/**
 * Flow 2: builds the study plan a student gets after importing their transcript and setting goals
 * (expected graduation term, career orientation, target GPA).
 */
class StudentRoadmapService {

    private static final DateTimeFormatter ISO_DT = DateTimeFormatter.ISO_LOCAL_DATE_TIME;
    private static final String DEFAULT_DESC =
            "Optimal curriculum progression based on prerequisites and university guidelines.";

    private final StudentRoadmapStore store;
    private final StudentRoadmapVersionStore versions;
    private final StudentRoadmapAiRefiner refiner;
    private final JdbcTemplate jdbc;

    StudentRoadmapService(JdbcTemplate jdbc) {
        this(jdbc, null);
    }

    StudentRoadmapService(JdbcTemplate jdbc, StudentRoadmapAiRefiner refiner) {
        this(jdbc, refiner, null);
    }

    /** {@code curriculum}: the student's curriculum as the portal shows it, for placing the followed roadmap. */
    StudentRoadmapService(JdbcTemplate jdbc, StudentRoadmapAiRefiner refiner,
            java.util.function.Function<UUID, List<RoadmapPlacementSync.PlanCourse>> curriculum) {
        this.store = new StudentRoadmapStore(jdbc);
        this.versions = new StudentRoadmapVersionStore(jdbc);
        this.refiner = refiner;
        this.jdbc = jdbc;
        this.placements = new RoadmapPlacementSync(jdbc, curriculum);
    }

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(StudentRoadmapService.class);
    private final RoadmapPlacementSync placements;

    /**
     * The roadmap the student follows drives their curriculum plan (Draft, Plan terms, Course Pool). A failure
     * here never undoes the roadmap: it is logged and the plan keeps its placements.
     */
    private void followInPlan(UUID studentId, StudyRoadmapDto roadmap) {
        try {
            placements.apply(studentId, roadmap);
        } catch (RuntimeException ex) {
            log.warn("Could not apply the followed roadmap to the curriculum plan of {}: {}", studentId, ex.toString());
        }
    }

    /** What following {@code roadmap} would write to the curriculum plan (for checks; writes nothing). */
    List<RoadmapPlacementSync.Placement> planPlacements(UUID studentId, StudyRoadmapDto roadmap) {
        return placements.plan(studentId, roadmap);
    }

    private int defaultMaxCredits() {
        try {
            Integer v = jdbc.queryForObject(
                    "SELECT max_credits_per_semester FROM academic_semester_limits WHERE id = 1", Integer.class);
            return v != null && v > 0 ? v : 21;
        } catch (RuntimeException ignored) {
            return 21;
        }
    }

    StudyRoadmapDto get(UUID studentId) {
        return store.findCurrent(studentId);
    }

    StudyRoadmapDto generate(UUID studentId, GenerateRoadmapDto input) {
        validateInput(input);
        StudentAcademicState state = store.academicState(studentId);
        List<PlannerCourse> open = store.openCourses(state);
        // An empty roadmap looks like a fault: say what is missing and keep the roadmap the student already has.
        if (state.curriculumId() == null) {
            throw new IllegalArgumentException("Choose your curriculum first: the roadmap is built from its courses.");
        }
        if (open.isEmpty()) {
            throw new IllegalArgumentException(state.inProgressCourseIds().isEmpty()
                    ? "You have no courses left to plan. Check the graduation requirements with your advisor."
                    : "Every course left is already in progress, so there is nothing to plan yet. "
                            + "Import your transcript again once grades are out.");
        }
        store.updateExpectedGraduationIfProvided(studentId, input);

        int maxCredits = maxCredits(input);

        Set<String> satisfied = new java.util.HashSet<>(state.satisfiedCourseIds());
        satisfied.addAll(state.inProgressCourseIds());
        String startTerm = startTerm(state.latestRecordTerm(), LocalDate.now());
        String target = targetTerm(studentId, input);
        PlannerResult result = StudentRoadmapPlanner.plan(new PlannerInput(open, satisfied, startTerm, target,
                maxCredits, input == null ? null : input.orientation(), state.currentGpa(),
                input == null ? null : input.targetGpa(), state.passedCredits()));

        List<String> warnings = new ArrayList<>(result.warnings());
        if (!state.inProgressCourseIds().isEmpty()) {
            int count = state.inProgressCourseIds().size();
            warnings.add(0, count + (count == 1 ? " course is" : " courses are")
                    + " in progress: the plan gives each a target score. Import your transcript again once grades are out.");
        }

        int totalCredits = result.semesters().stream().mapToInt(semester -> semester.totalCredits()).sum();
        String planId = UUID.randomUUID().toString();
        StudyRoadmapDto roadmap = new StudyRoadmapDto(planId, studentId.toString(), "Study Roadmap",
                buildDescription(input, result.goalCheck().projectedGraduationTerm()),
                LocalDateTime.now().format(ISO_DT), "RULE_BASED", null, result.semesters().size(), totalCredits,
                result.semesters(), result.goalCheck(), warnings, result.studyMethods());
        roadmap = scored(studentId, roadmap);
        putVersion(studentId, StudentRoadmapVersionStore.SYSTEM, roadmap, null, false);
        return roadmap;
    }

    /** Above this many credits a term counts as heavy (the same limit the goal form uses). */
    private static final int COMFORTABLE_CREDITS = 18;

    GraduationOutlookDto graduationOutlook(UUID studentId) {
        StudentAcademicState state = store.academicState(studentId);
        List<PlannerCourse> open = store.openCourses(state);
        Set<String> satisfied = new HashSet<>(state.satisfiedCourseIds());
        satisfied.addAll(state.inProgressCourseIds());
        String start = startTerm(state.latestRecordTerm(), LocalDate.now());
        int maxCredits = defaultMaxCredits();
        return new GraduationOutlookDto(start,
                StudentRoadmapPlanner.earliestGraduationTerm(open, satisfied, start, maxCredits),
                StudentRoadmapPlanner.earliestGraduationTerm(open, satisfied, start,
                        Math.min(COMFORTABLE_CREDITS, maxCredits)),
                open.stream().mapToInt(PlannerCourse::credits).sum(), maxCredits);
    }

    private int maxCredits(GenerateRoadmapDto input) {
        int configuredLimit = defaultMaxCredits();
        return input != null && input.maxCreditsPerSemester() != null && input.maxCreditsPerSemester() > 0
                ? Math.min(input.maxCreditsPerSemester(), configuredLimit) : configuredLimit;
    }

    // ---- versions: SYSTEM (rule-based), AI (refinement of SYSTEM), CUSTOM (the student's own edit) ------------

    /** Every version the student has, and the one they follow. */
    RoadmapVersionsDto versions(UUID studentId) {
        List<StudentRoadmapVersionStore.Version> all = versions.all(studentId);
        if (all.isEmpty()) {
            // A roadmap generated before versions existed becomes the system version.
            StudyRoadmapDto legacy = store.findCurrent(studentId);
            if (legacy != null) {
                versions.put(studentId, StudentRoadmapVersionStore.SYSTEM, legacy, null);
                versions.activate(studentId, StudentRoadmapVersionStore.SYSTEM);
                all = versions.all(studentId);
            }
        }
        for (StudentRoadmapVersionStore.Version v : all) {
            StudyRoadmapDto dated = StudentRoadmapVersionStore.SYSTEM.equals(v.kind())
                    ? store.dated(studentId, v.roadmap()) : v.roadmap();
            if (dated != v.roadmap()) {
                versions.put(studentId, v.kind(), dated, v.basedOn());
                all = versions.all(studentId);
                break;
            }
        }
        String active = null;
        StudyRoadmapDto system = null;
        StudyRoadmapDto ai = null;
        StudyRoadmapDto custom = null;
        String customBasedOn = null;
        for (StudentRoadmapVersionStore.Version v : all) {
            if (v.active()) {
                active = v.kind();
            }
            switch (v.kind()) {
                case StudentRoadmapVersionStore.SYSTEM -> system = scored(studentId, v.roadmap());
                case StudentRoadmapVersionStore.AI -> ai = scored(studentId, v.roadmap());
                case StudentRoadmapVersionStore.CUSTOM -> {
                    custom = scored(studentId, v.roadmap());
                    customBasedOn = v.basedOn();
                }
                default -> { }
            }
        }
        return new RoadmapVersionsDto(active, system, ai, custom, customBasedOn);
    }

    /**
     * Builds the AI version: the system plan is rebuilt for the current goals, the AI proposes a better
     * arrangement, and the arranger repairs anything that breaks a rule.
     */
    StudyRoadmapDto generateAi(UUID studentId, GenerateRoadmapDto input) {
        if (refiner == null) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "The AI planner is not configured.");
        }
        StudyRoadmapDto system = generate(studentId, input);
        if (system.semesters().isEmpty()) {
            throw new IllegalArgumentException("There are no courses left to plan, so there is nothing for the AI "
                    + "to improve.");
        }
        StudentAcademicState state = store.academicState(studentId);
        List<PlannerCourse> open = store.openCourses(state);
        Set<String> satisfied = new HashSet<>(state.satisfiedCourseIds());
        satisfied.addAll(state.inProgressCourseIds());
        int maxCredits = maxCredits(input);

        String start = StudentRoadmapArranger.startTerm(system);
        String target = system.goalCheck() == null ? null : system.goalCheck().targetGraduationTerm();
        String last = system.semesters().get(system.semesters().size() - 1).semesterCode();
        Integer toTarget = target == null ? null : StudentRoadmapPlanner.termDistance(start, target);
        Integer toLast = StudentRoadmapPlanner.termDistance(start, last);
        int span = Math.max(toTarget == null ? 0 : toTarget, toLast == null ? 1 : toLast) + 1;
        List<String> allowedTerms = new ArrayList<>();
        for (int i = 0; i < Math.min(span, 30); i++) {
            allowedTerms.add(StudentRoadmapArranger.termAt(start, i));
        }

        List<String> ids = system.semesters().stream().flatMap(t -> t.courses().stream())
                .map(RoadmapCourseDto::courseId).toList();
        Map<String, String> workload = new HashMap<>();
        try {
            new CourseWorkloadService(jdbc).evaluateByCourseIds(ids)
                    .forEach((id, w) -> workload.put(id, w == null ? "UNKNOWN" : w.level()));
        } catch (RuntimeException ignored) { /* workload is a hint only */ }

        StudentRoadmapAiRefiner.Goals goals = new StudentRoadmapAiRefiner.Goals(
                input == null ? null : input.orientation(), input == null ? null : input.goal(),
                input == null ? null : input.targetGpa(), state.currentGpa(), target);
        // The per-course study guides are written by a second call, in parallel: they do not depend on the terms.
        Map<String, String> courseInfo = courseInfo(ids);
        java.util.concurrent.CompletableFuture<Map<String, StudyGuideDto>> guides =
                java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                    try {
                        return refiner.guides(system, goals, workload, courseInfo);
                    } catch (RuntimeException ex) {
                        return Map.of();
                    }
                });
        StudentRoadmapAiRefiner.Proposal proposal = refiner.propose(system, goals, workload, maxCredits, allowedTerms);
        StudentRoadmapArranger.Result arranged = StudentRoadmapArranger.arrange(system, proposal.termByCourseId(),
                proposal.reasonByCourseId(), proposal.methodByTerm(), open, satisfied, maxCredits,
                StudentRoadmapArranger.Mode.REPAIR);

        List<String> warnings = new ArrayList<>();
        // Warnings about the system plan's own timeline do not apply to this arrangement.
        system.warnings().stream().filter(w -> !w.startsWith("At up to")).forEach(warnings::add);
        warnings.addAll(proposal.ignored());
        warnings.addAll(arranged.notes());
        StudyRoadmapDto roadmap = new StudyRoadmapDto(UUID.randomUUID().toString(), studentId.toString(),
                "AI Study Roadmap",
                proposal.summary() == null || proposal.summary().isBlank()
                        ? "AI-refined version of the system plan." : proposal.summary(),
                LocalDateTime.now().format(ISO_DT), proposal.modelName(), null, arranged.semesters().size(),
                arranged.semesters().stream().mapToInt(RoadmapSemesterDto::totalCredits).sum(),
                arranged.semesters(), arranged.goalCheck(), warnings,
                proposal.advice().isEmpty() ? system.studyMethods() : proposal.advice());
        roadmap = withGuides(scored(studentId, roadmap), awaitGuides(guides));
        putVersion(studentId, StudentRoadmapVersionStore.AI, roadmap, null, false);
        return roadmap;
    }

    private static Map<String, StudyGuideDto> awaitGuides(
            java.util.concurrent.CompletableFuture<Map<String, StudyGuideDto>> guides) {
        try {
            return guides.get(210, java.util.concurrent.TimeUnit.SECONDS);
        } catch (Exception ex) {
            return Map.of();
        }
    }

    static Map<String, StudyGuideDto> guidesOf(StudyRoadmapDto roadmap) {
        Map<String, StudyGuideDto> out = new HashMap<>();
        for (RoadmapSemesterDto term : roadmap.semesters()) {
            for (RoadmapCourseDto c : term.courses()) {
                if (c.guide() != null) out.put(c.courseId(), c.guide());
            }
        }
        return out;
    }

    /** The roadmap with each course's study guide attached (courses without one keep their short tip). */
    static StudyRoadmapDto withGuides(StudyRoadmapDto roadmap, Map<String, StudyGuideDto> guides) {
        if (guides.isEmpty()) {
            return roadmap;
        }
        List<RoadmapSemesterDto> semesters = roadmap.semesters().stream().map(t -> new RoadmapSemesterDto(
                t.semesterNumber(), t.semesterCode(), t.title(), t.totalCredits(), t.status(),
                t.courses().stream().map(c -> guides.containsKey(c.courseId()) ? c.withGuide(guides.get(c.courseId()))
                        : c).toList(),
                t.note(), t.studyMethod(), t.targetGpa(), t.projectedCumulativeGpa(), t.semesterLabel())).toList();
        return new StudyRoadmapDto(roadmap.id(), roadmap.studentId(), roadmap.title(), roadmap.summary(),
                roadmap.generatedAt(), roadmap.modelName(), roadmap.confidenceScore(), roadmap.totalSemesters(),
                roadmap.totalCredits(), semesters, roadmap.goalCheck(), roadmap.warnings(), roadmap.studyMethods(),
                roadmap.completedTerms(), roadmap.currentTerm());
    }

    /**
     * What the AI coach needs to know about each course: how it is graded (from the syllabus structure) and a
     * short description of what it covers.
     */
    Map<String, String> courseInfo(List<String> courseIds) {
        Map<String, String> out = new HashMap<>();
        for (String id : courseIds) {
            try {
                Map<String, Object> row = jdbc.queryForMap(
                        "SELECT grading_structure, description FROM courses WHERE id = ?", id);
                StringBuilder sb = new StringBuilder();
                var scheme = vn.edu.fpt.faaps.academic.service.GradingStructureParser.parse(
                        (String) row.get("grading_structure"));
                if (scheme.fromSyllabus()) {
                    Map<String, String[]> parts = new java.util.LinkedHashMap<>();
                    for (var c : scheme.components()) {
                        String group = c.key().substring(0, c.key().indexOf('-'));
                        String[] g = parts.computeIfAbsent(group, k -> new String[] {
                                c.name().replaceFirst("\\s+\\d+$", ""), "0", c.mustBePositive() ? ">0"
                                        : c.minScore() == null ? "" : ">=" + c.minScore().stripTrailingZeros().toPlainString()});
                        g[1] = new java.math.BigDecimal(g[1]).add(c.weight()).toPlainString();
                    }
                    List<String> items = new ArrayList<>();
                    for (String[] g : parts.values()) {
                        items.add(g[0] + " " + new java.math.BigDecimal(g[1]).stripTrailingZeros().toPlainString() + "%"
                                + (g[2].isEmpty() || ">0".equals(g[2]) ? "" : " (min " + g[2].substring(2) + ")"));
                    }
                    sb.append("graded by ").append(String.join(", ", items)).append("; pass mark ")
                            .append(scheme.passMark().stripTrailingZeros().toPlainString());
                }
                Object description = row.get("description");
                if (description != null && !description.toString().isBlank()) {
                    String d = description.toString().replaceAll("\\s+", " ").strip();
                    sb.append(sb.length() > 0 ? " | " : "").append(d, 0, Math.min(d.length(), 260));
                }
                if (sb.length() > 0) {
                    out.put(id, sb.toString());
                }
            } catch (RuntimeException ignored) {
                // Unknown course details only make the guide less specific.
            }
        }
        return out;
    }

    /**
     * Saves the student's own arrangement. The placement is kept as the student made it; every broken rule is
     * returned as a warning. The custom version becomes the one the student follows.
     */
    StudyRoadmapDto saveCustom(UUID studentId, SaveCustomRoadmapDto input) {
        if (input == null) {
            throw new IllegalArgumentException("A custom roadmap is required");
        }
        if (input.targetGpa() != null && (input.targetGpa() < 0.0 || input.targetGpa() > 10.0)) {
            throw new IllegalArgumentException("targetGpa must be between 0.00 and 10.00");
        }
        Map<String, Double> customScores = validateCourseTargetScores(input.courseTargetScores());
        String basedOn = StudentRoadmapVersionStore.normalizeKind(input.basedOn());
        StudentRoadmapVersionStore.Version base = versions.find(studentId, basedOn);
        if (base == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Generate the " + basedOn.toLowerCase(Locale.ROOT)
                    + " roadmap before customizing it.");
        }
        String origin = StudentRoadmapVersionStore.CUSTOM.equals(basedOn)
                ? (base.basedOn() == null ? StudentRoadmapVersionStore.SYSTEM : base.basedOn()) : basedOn;
        Map<String, String> wanted = new HashMap<>();
        if (input.terms() != null) {
            for (CustomRoadmapTermDto term : input.terms()) {
                if (term == null || term.courseIds() == null
                        || StudentRoadmapPlanner.normalizeTerm(term.semesterCode()) == null) {
                    continue;
                }
                term.courseIds().forEach(id -> wanted.put(id, term.semesterCode()));
            }
        }
        StudentAcademicState state = store.academicState(studentId);
        Set<String> satisfied = new HashSet<>(state.satisfiedCourseIds());
        satisfied.addAll(state.inProgressCourseIds());
        StudentRoadmapArranger.Result arranged = StudentRoadmapArranger.arrange(base.roadmap(), wanted, Map.of(),
                Map.of(), store.openCourses(state), satisfied, defaultMaxCredits(), StudentRoadmapArranger.Mode.KEEP);
        List<RoadmapSemesterDto> customSemesters = applyCourseTargetScores(arranged.semesters(), customScores);
        var goalCheck = applyCustomTargetGpa(arranged.goalCheck(), input.targetGpa(), state, customSemesters);
        StudyRoadmapDto roadmap = new StudyRoadmapDto(UUID.randomUUID().toString(), studentId.toString(),
                "My Study Roadmap", "Your own arrangement, edited from the " + origin.toLowerCase(Locale.ROOT)
                + " version.", LocalDateTime.now().format(ISO_DT), "CUSTOM", null, customSemesters.size(),
                customSemesters.stream().mapToInt(RoadmapSemesterDto::totalCredits).sum(),
                customSemesters, goalCheck, arranged.notes(), base.roadmap().studyMethods());
        // Keep the AI study guides of the version it was edited from.
        roadmap = withGuides(scored(studentId, roadmap), guidesOf(base.roadmap()));
        putVersion(studentId, StudentRoadmapVersionStore.CUSTOM, roadmap, origin, true);
        return roadmap;
    }

    private static Map<String, Double> validateCourseTargetScores(Map<String, Double> raw) {
        if (raw == null || raw.isEmpty()) {
            return Map.of();
        }
        Map<String, Double> out = new HashMap<>();
        for (Map.Entry<String, Double> entry : raw.entrySet()) {
            if (entry.getKey() == null || entry.getKey().isBlank() || entry.getValue() == null) {
                continue;
            }
            double score = entry.getValue();
            if (Double.isNaN(score) || score < 0.0 || score > 10.0) {
                throw new IllegalArgumentException("Course target score must be between 0.0 and 10.0");
            }
            out.put(entry.getKey().strip(), Math.round(score * 10.0) / 10.0);
        }
        return out;
    }

    private static List<RoadmapSemesterDto> applyCourseTargetScores(
            List<RoadmapSemesterDto> semesters, Map<String, Double> customScores) {
        if (customScores.isEmpty()) {
            return semesters.stream()
                    .map(t -> new RoadmapSemesterDto(t.semesterNumber(), t.semesterCode(), t.title(),
                            t.totalCredits(), t.status(),
                            t.courses().stream().map(c -> c.withScores(null, c.expectedScore())).toList(),
                            t.note(), t.studyMethod(), t.targetGpa(), t.projectedCumulativeGpa(), t.semesterLabel()))
                    .toList();
        }
        return semesters.stream()
                .map(t -> new RoadmapSemesterDto(t.semesterNumber(), t.semesterCode(), t.title(),
                        t.totalCredits(), t.status(),
                        t.courses().stream()
                                .map(c -> c.withScores(customScores.get(c.courseId()), c.expectedScore()))
                                .toList(),
                        t.note(), t.studyMethod(), t.targetGpa(), t.projectedCumulativeGpa(), t.semesterLabel()))
                .toList();
    }

    private static vn.edu.fpt.faaps.ai.dto.StudentAiDtos.RoadmapGoalCheckDto applyCustomTargetGpa(
            vn.edu.fpt.faaps.ai.dto.StudentAiDtos.RoadmapGoalCheckDto base, Double customTargetGpa,
            StudentAcademicState state, List<RoadmapSemesterDto> semesters) {
        if (customTargetGpa == null) {
            return base;
        }
        int remaining = semesters.stream().mapToInt(RoadmapSemesterDto::totalCredits).sum();
        Double required = StudentRoadmapPlanner.requiredAverage(
                state.currentGpa(), state.passedCredits(), remaining, customTargetGpa);
        if (base != null) {
            return new vn.edu.fpt.faaps.ai.dto.StudentAiDtos.RoadmapGoalCheckDto(
                    base.startTerm(), base.targetGraduationTerm(), base.projectedGraduationTerm(), base.onTrack(),
                    base.remainingCredits(), base.recommendedCreditsPerTerm(), base.currentGpa(), customTargetGpa,
                    required, base.retakeCount());
        }
        String start = semesters.isEmpty() ? null : semesters.get(0).semesterCode();
        String projected = semesters.isEmpty() ? null : semesters.get(semesters.size() - 1).semesterCode();
        int perTerm = semesters.isEmpty() ? 0 : (int) Math.ceil((double) remaining / semesters.size());
        return new vn.edu.fpt.faaps.ai.dto.StudentAiDtos.RoadmapGoalCheckDto(
                start, null, projected, null, remaining, perTerm, state.currentGpa(), customTargetGpa, required, 0);
    }

    /** What moving some courses would give, without saving anything; applied later with {@link #saveCustom}. */
    record MovePreview(String basedOn, SaveCustomRoadmapDto request, List<RoadmapSemesterDto> semesters,
            vn.edu.fpt.faaps.ai.dto.StudentAiDtos.RoadmapGoalCheckDto goalCheck, List<String> warnings,
            List<String> changes, List<String> ignored) {}

    /**
     * Moves courses (by code) of the roadmap the student follows to other terms, the way the custom editor does:
     * the placement is kept and every broken rule (prerequisites, credit limit, OJT) comes back as a warning.
     */
    MovePreview previewMoves(UUID studentId, Map<String, String> termByCourseCode) {
        String basedOn = versions.activeKind(studentId);
        StudentRoadmapVersionStore.Version base = basedOn == null ? null : versions.find(studentId, basedOn);
        if (base == null) {
            basedOn = StudentRoadmapVersionStore.SYSTEM;
            base = versions.find(studentId, basedOn);
        }
        if (base == null) {
            throw new IllegalStateException("The student has no roadmap yet: generate one on the Study Journey page.");
        }
        Map<String, String> termById = new java.util.LinkedHashMap<>();
        Map<String, RoadmapCourseDto> byCode = new HashMap<>();
        for (RoadmapSemesterDto semester : base.roadmap().semesters()) {
            for (RoadmapCourseDto course : semester.courses()) {
                if (course.courseId() != null && !"PASSED".equalsIgnoreCase(course.status())) {
                    termById.put(course.courseId(), semester.semesterCode());
                    byCode.put(course.courseCode().toUpperCase(Locale.ROOT), course);
                }
            }
        }
        List<String> changes = new ArrayList<>();
        List<String> ignored = new ArrayList<>();
        termByCourseCode.forEach((code, term) -> {
            RoadmapCourseDto course = code == null ? null : byCode.get(code.strip().toUpperCase(Locale.ROOT));
            String target = StudentRoadmapPlanner.normalizeTerm(term);
            if (course == null) {
                ignored.add(code + " is not a remaining course of the roadmap");
            } else if (target == null) {
                ignored.add(code + ": \"" + term + "\" is not a term code like SP2027");
            } else if (!target.equals(termById.get(course.courseId()))) {
                changes.add(course.courseCode() + " " + course.courseName() + ": "
                        + termById.get(course.courseId()) + " -> " + target);
                termById.put(course.courseId(), target);
            }
        });
        Map<String, List<String>> idsByTerm = new java.util.TreeMap<>((a, b) -> Integer.compare(
                StudentRoadmapArranger.indexOf("SP2000", a, 0), StudentRoadmapArranger.indexOf("SP2000", b, 0)));
        termById.forEach((id, term) -> idsByTerm.computeIfAbsent(term, k -> new ArrayList<>()).add(id));
        List<CustomRoadmapTermDto> terms = new ArrayList<>();
        idsByTerm.forEach((term, ids) -> terms.add(new CustomRoadmapTermDto(term, ids)));
        SaveCustomRoadmapDto request = new SaveCustomRoadmapDto(basedOn, terms);

        StudentAcademicState state = store.academicState(studentId);
        Set<String> satisfied = new HashSet<>(state.satisfiedCourseIds());
        satisfied.addAll(state.inProgressCourseIds());
        StudentRoadmapArranger.Result arranged = StudentRoadmapArranger.arrange(base.roadmap(), termById, Map.of(),
                Map.of(), store.openCourses(state), satisfied, defaultMaxCredits(), StudentRoadmapArranger.Mode.KEEP);
        return new MovePreview(basedOn, request, arranged.semesters(), arranged.goalCheck(), arranged.notes(),
                changes, ignored);
    }

    /** Makes {@code kind} the version the student follows. */
    RoadmapVersionsDto selectVersion(UUID studentId, String kind) {
        String normalized = StudentRoadmapVersionStore.normalizeKind(kind);
        StudentRoadmapVersionStore.Version version = versions.find(studentId, normalized);
        if (version == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "This roadmap version does not exist yet.");
        }
        versions.activate(studentId, normalized);
        store.save(studentId, withNewId(version.roadmap()));
        followInPlan(studentId, version.roadmap());
        return versions(studentId);
    }

    /**
     * Stores a version. The version the student follows is also written as their current study plan, so every
     * screen that reads the current plan (advisor review, portal, AI chat) sees the version they chose.
     */
    private void putVersion(UUID studentId, String kind, StudyRoadmapDto roadmap, String basedOn, boolean activate) {
        versions.put(studentId, kind, roadmap, basedOn);
        String active = versions.activeKind(studentId);
        if (activate || active == null || active.equals(kind)) {
            versions.activate(studentId, kind);
            store.save(studentId, roadmap);
            followInPlan(studentId, roadmap);
        }
    }

    private static StudyRoadmapDto withNewId(StudyRoadmapDto r) {
        return new StudyRoadmapDto(UUID.randomUUID().toString(), r.studentId(), r.title(), r.summary(),
                r.generatedAt(), r.modelName(), r.confidenceScore(), r.totalSemesters(), r.totalCredits(),
                r.semesters(), r.goalCheck(), r.warnings(), r.studyMethods(), r.completedTerms(), r.currentTerm());
    }

    /**
     * Adds the score targets, the term GPAs and the transcript terms. Runs on every save and every read, so the
     * board always reflects the latest imported transcript and the goal the plan was built for.
     */
    private StudyRoadmapDto scored(UUID studentId, StudyRoadmapDto roadmap) {
        if (roadmap == null) {
            return null;
        }
        Double target = roadmap.goalCheck() == null ? null : roadmap.goalCheck().targetGpa();
        try {
            return StudentRoadmapScoring.enrich(roadmap, store.transcript(studentId), target,
                    store.curriculumSemesterByCourse(store.academicState(studentId)));
        } catch (RuntimeException ex) {
            return roadmap;
        }
    }

    /**
     * The first term the plan can fill: the term after the latest one in the transcript, and never a term that
     * is already over or about to end.
     */
    static String startTerm(String latestRecordTerm, LocalDate today) {
        String current = StudentRoadmapPlanner.termOf(today.getYear(), today.getMonthValue());
        // Registration for the current term closes in its first weeks; after that plan from the next one.
        boolean currentStillOpen = switch (today.getMonthValue()) {
            case 1, 5, 9 -> today.getDayOfMonth() <= 21;
            default -> false;
        };
        String earliest = currentStillOpen ? current : StudentRoadmapPlanner.nextTerm(current);
        if (latestRecordTerm == null) {
            return earliest;
        }
        String afterRecords = StudentRoadmapPlanner.nextTerm(latestRecordTerm);
        Integer distance = StudentRoadmapPlanner.termDistance(earliest, afterRecords);
        return distance != null && distance > 1 ? afterRecords : earliest;
    }

    private String targetTerm(UUID studentId, GenerateRoadmapDto input) {
        if (input != null && input.expectedGraduationSemesterId() != null
                && !input.expectedGraduationSemesterId().isBlank()) {
            String code = StudentRoadmapPlanner.normalizeTerm(
                    store.resolveSemesterCode(input.expectedGraduationSemesterId().strip()));
            if (code != null) {
                return code;
            }
        }
        return StudentRoadmapPlanner.normalizeTerm(store.savedGraduationTerm(studentId));
    }

    private void validateInput(GenerateRoadmapDto input) {
        if (input == null) {
            return;
        }
        if (input.maxCreditsPerSemester() != null
                && (input.maxCreditsPerSemester() < 1 || input.maxCreditsPerSemester() > 30)) {
            throw new IllegalArgumentException("maxCreditsPerSemester must be between 1 and 30");
        }
        if (input.targetGpa() != null && (input.targetGpa() < 0.0 || input.targetGpa() > 10.0)) {
            throw new IllegalArgumentException("targetGpa must be between 0.00 and 10.00");
        }
        if (input.orientation() != null && !input.orientation().isBlank()) {
            String orient = input.orientation().strip().toUpperCase();
            if (!Set.of("ACADEMIC", "JOB", "RESEARCH", "ENTREPRENEURIAL").contains(orient)) {
                throw new IllegalArgumentException("orientation must be ACADEMIC, JOB, RESEARCH, or ENTREPRENEURIAL");
            }
        }
    }

    private String buildDescription(GenerateRoadmapDto input, String projectedTerm) {
        List<String> parts = new ArrayList<>();
        if (input != null) {
            if (input.goal() != null && !input.goal().isBlank()) {
                parts.add("Customized for goal: " + input.goal().strip());
            }
            if (input.orientation() != null && !input.orientation().isBlank()) {
                parts.add("Orientation: " + input.orientation().strip().toUpperCase(Locale.ROOT));
            }
            if (input.targetGpa() != null) {
                parts.add(String.format(Locale.ROOT, "Target GPA: %.2f", input.targetGpa()));
            }
            if (input.expectedGraduationSemesterId() != null && !input.expectedGraduationSemesterId().isBlank()) {
                String expId = input.expectedGraduationSemesterId().strip();
                String semCode = store.resolveSemesterCode(expId);
                parts.add("Target graduation: " + (semCode != null ? semCode : expId));
            }
        }
        if (projectedTerm != null) {
            parts.add("Projected graduation: " + projectedTerm);
        }
        return parts.isEmpty() ? DEFAULT_DESC : String.join(" | ", parts);
    }
}
