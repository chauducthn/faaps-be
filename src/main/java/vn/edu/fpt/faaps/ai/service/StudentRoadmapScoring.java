package vn.edu.fpt.faaps.ai.service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import vn.edu.fpt.faaps.ai.dto.StudentAiDtos.JourneyCourseDto;
import vn.edu.fpt.faaps.ai.dto.StudentAiDtos.JourneyTermDto;
import vn.edu.fpt.faaps.ai.dto.StudentAiDtos.RoadmapCourseDto;
import vn.edu.fpt.faaps.ai.dto.StudentAiDtos.RoadmapGoalCheckDto;
import vn.edu.fpt.faaps.ai.dto.StudentAiDtos.RoadmapSemesterDto;
import vn.edu.fpt.faaps.ai.dto.StudentAiDtos.StudyRoadmapDto;

/**
 * Turns the target GPA into a score to aim for in every remaining course.
 *
 * <p>GPA works like FAP: the credit-weighted average of the latest graded attempt of every course with credits
 * (a failed course counts with its score until it is retaken). The courses still to take are the ones in
 * progress plus the planned ones. Each gets an "expected" score — the student's own average in courses of the
 * same family (code prefix), else the same category, else overall — and the gap between that and the average
 * the goal needs is spread over the courses, so stronger subjects carry a higher target than weaker ones. A
 * target is never below 5.0 (the pass mark) nor above 10.
 */
final class StudentRoadmapScoring {

    static final double PASS = 5.0;

    private StudentRoadmapScoring() {}

    /** One row of the transcript, oldest semester first. */
    record TranscriptRow(String courseId, String code, String name, int credits, Double score, String status,
            String semesterCode, String semesterName, String category) {}

    record Item(String id, int credits, double expected) {}

    static StudyRoadmapDto enrich(StudyRoadmapDto roadmap, List<TranscriptRow> transcript, Double targetGpa) {
        return enrich(roadmap, transcript, targetGpa, Map.of());
    }

    /** @param semesterOf course id to the curriculum semester it fills, for the "Sem n" label of each term */
    static StudyRoadmapDto enrich(StudyRoadmapDto roadmap, List<TranscriptRow> transcript, Double targetGpa,
            Map<String, Integer> semesterOf) {
        // Latest graded attempt per course, and the in-progress courses.
        Map<String, TranscriptRow> graded = new LinkedHashMap<>();
        List<TranscriptRow> inProgress = new ArrayList<>();
        for (TranscriptRow row : transcript) {
            String status = row.status() == null ? "" : row.status().toUpperCase(Locale.ROOT);
            if ("IN_PROGRESS".equals(status)) {
                inProgress.add(row);
            } else if (row.score() != null && row.credits() > 0 && ("PASSED".equals(status) || "FAILED".equals(status))) {
                TranscriptRow previous = graded.get(row.courseId());
                // A pass is never replaced by a later failed attempt of the same course.
                if (previous == null || !"PASSED".equalsIgnoreCase(previous.status()) || "PASSED".equals(status)) {
                    graded.put(row.courseId(), row);
                }
            }
        }
        Set<String> inProgressIds = new HashSet<>();
        inProgress.forEach(r -> inProgressIds.add(r.courseId()));
        inProgress.removeIf(r -> graded.containsKey(r.courseId())
                && "PASSED".equalsIgnoreCase(graded.get(r.courseId()).status()));

        Set<String> plannedIds = new HashSet<>();
        roadmap.semesters().forEach(t -> t.courses().forEach(c -> plannedIds.add(c.courseId())));

        // Base: every graded course that will not be retaken.
        double basePoints = 0;
        int baseCredits = 0;
        for (TranscriptRow row : graded.values()) {
            boolean retaken = "FAILED".equalsIgnoreCase(row.status())
                    && (plannedIds.contains(row.courseId()) || inProgressIds.contains(row.courseId()));
            if (!retaken) {
                basePoints += row.score() * row.credits();
                baseCredits += row.credits();
            }
        }

        Habits habits = Habits.of(graded.values());

        // What is left: courses in progress, then the planned terms.
        List<Item> items = new ArrayList<>();
        for (TranscriptRow row : inProgress) {
            if (row.credits() > 0) {
                items.add(new Item("now:" + row.courseId(), row.credits(), habits.expected(row.code(), row.category(), null)));
            }
        }
        for (RoadmapSemesterDto term : roadmap.semesters()) {
            for (RoadmapCourseDto c : term.courses()) {
                if (c.credits() > 0) {
                    Double last = c.retake() ? lastScore(graded, c.courseId()) : null;
                    items.add(new Item(c.courseId(), c.credits(), habits.expected(c.courseCode(), c.categoryName(), last)));
                }
            }
        }
        int remainingCredits = items.stream().mapToInt(Item::credits).sum();
        Double required = targetGpa == null || remainingCredits == 0 ? null
                : (targetGpa * (baseCredits + remainingCredits) - basePoints) / remainingCredits;
        Map<String, Double> targets = allocate(items, required);

        // Running GPA, as FAP shows it: a failed course keeps counting with its score until the term it is retaken.
        Map<String, TranscriptRow> pendingFailed = new HashMap<>();
        double runPoints = basePoints;
        int runCredits = baseCredits;
        for (TranscriptRow row : graded.values()) {
            if ("FAILED".equalsIgnoreCase(row.status())
                    && (plannedIds.contains(row.courseId()) || inProgressIds.contains(row.courseId()))) {
                pendingFailed.put(row.courseId(), row);
                runPoints += row.score() * row.credits();
                runCredits += row.credits();
            }
        }
        for (TranscriptRow row : inProgress) {
            Double t = targets.get("now:" + row.courseId());
            if (t != null) {
                TranscriptRow old = pendingFailed.remove(row.courseId());
                if (old != null) {
                    runPoints -= old.score() * old.credits();
                    runCredits -= old.credits();
                }
                runPoints += t * row.credits();
                runCredits += row.credits();
            }
        }
        Double afterCurrent = runCredits == 0 ? null : round2(runPoints / runCredits);

        boolean keepCustomTargets = "CUSTOM".equalsIgnoreCase(roadmap.modelName());
        List<RoadmapSemesterDto> terms = new ArrayList<>();
        for (RoadmapSemesterDto term : roadmap.semesters()) {
            List<RoadmapCourseDto> courses = new ArrayList<>();
            double termPoints = 0;
            int termCredits = 0;
            for (RoadmapCourseDto c : term.courses()) {
                Double t = (keepCustomTargets && c.targetScore() != null)
                        ? round1(c.targetScore())
                        : targets.get(c.courseId());
                Item item = items.stream().filter(i -> i.id().equals(c.courseId())).findFirst().orElse(null);
                RoadmapCourseDto scoredCourse = c.withScores(t, item == null ? null : round1(item.expected()));
                courses.add(withPersonalTip(scoredCourse, habits));
                if (t != null) {
                    termPoints += t * c.credits();
                    termCredits += c.credits();
                    TranscriptRow old = pendingFailed.remove(c.courseId());
                    if (old != null) {
                        runPoints -= old.score() * old.credits();
                        runCredits -= old.credits();
                    }
                }
            }
            runPoints += termPoints;
            runCredits += termCredits;
            terms.add(new RoadmapSemesterDto(term.semesterNumber(), term.semesterCode(), term.title(),
                    term.totalCredits(), term.status(), courses, term.note(), term.studyMethod(),
                    termCredits == 0 ? null : round2(termPoints / termCredits),
                    runCredits == 0 ? null : round2(runPoints / runCredits),
                    null));
        }

        RoadmapGoalCheckDto check = roadmap.goalCheck();
        if (check != null) {
            check = new RoadmapGoalCheckDto(check.startTerm(), check.targetGraduationTerm(),
                    check.projectedGraduationTerm(), check.onTrack(), check.remainingCredits(),
                    check.recommendedCreditsPerTerm(),
                    check.currentGpa(),
                    targetGpa, required == null ? null : round2(required), check.retakeCount());
        }

        Map<String, String> retakeTermOf = new HashMap<>();
        for (RoadmapSemesterDto term : roadmap.semesters()) {
            term.courses().forEach(c -> retakeTermOf.putIfAbsent(c.courseId(), term.semesterCode()));
        }
        inProgressIds.forEach(id -> retakeTermOf.put(id, "this term"));
        int gradedCredits = graded.values().stream().mapToInt(TranscriptRow::credits).sum();
        Reviewer reviewer = new Reviewer(habits, targetGpa, gradedCredits, graded, retakeTermOf);
        List<JourneyTermDto> completed = completedTerms(transcript, reviewer);
        JourneyTermDto current = currentTerm(inProgress, targets, expectedById(items), afterCurrent, habits);

        // Label every term with its curriculum semester, as the Curriculum page numbers them. Students retake or
        // take courses early, so a term mixes semesters: use the one most of its credits belong to, and never go
        // backwards along the journey.
        Map<String, Integer> creditsOf = new HashMap<>();
        transcript.forEach(r -> creditsOf.put(r.courseId(), r.credits()));
        roadmap.semesters().forEach(t -> t.courses().forEach(c -> creditsOf.put(c.courseId(), c.credits())));
        Map<String, List<String>> completedIds = new LinkedHashMap<>();
        for (TranscriptRow row : transcript) {
            if (!"IN_PROGRESS".equalsIgnoreCase(row.status())) {
                completedIds.computeIfAbsent(row.semesterCode() == null ? "—" : row.semesterCode(), k -> new ArrayList<>())
                        .add(row.courseId());
            }
        }
        int floor = 0;
        List<JourneyTermDto> labelledCompleted = new ArrayList<>();
        for (JourneyTermDto term : completed) {
            Integer sem = dominantSemester(completedIds.getOrDefault(term.semesterCode(), List.of()), semesterOf, creditsOf);
            floor = sem == null ? floor : Math.max(floor, sem);
            labelledCompleted.add(new JourneyTermDto(term.semesterCode(), term.title(), term.status(), term.credits(),
                    term.termGpa(), term.cumulativeGpa(), term.courses(), sem == null ? null : label(floor)));
        }
        if (current != null) {
            Integer sem = dominantSemester(inProgress.stream().map(TranscriptRow::courseId).toList(), semesterOf, creditsOf);
            floor = sem == null ? floor : Math.max(floor, sem);
            current = new JourneyTermDto(current.semesterCode(), current.title(), current.status(), current.credits(),
                    current.termGpa(), current.cumulativeGpa(), current.courses(), sem == null ? null : label(floor));
        }
        List<RoadmapSemesterDto> labelledTerms = new ArrayList<>();
        for (RoadmapSemesterDto t : terms) {
            Integer sem = dominantSemester(t.courses().stream().map(RoadmapCourseDto::courseId).toList(), semesterOf,
                    creditsOf);
            floor = sem == null ? floor : Math.max(floor, sem);
            labelledTerms.add(new RoadmapSemesterDto(t.semesterNumber(), t.semesterCode(), t.title(), t.totalCredits(),
                    t.status(), t.courses(), t.note(), t.studyMethod(), t.targetGpa(), t.projectedCumulativeGpa(),
                    sem == null ? null : label(floor)));
        }

        return new StudyRoadmapDto(roadmap.id(), roadmap.studentId(), roadmap.title(), roadmap.summary(),
                roadmap.generatedAt(), roadmap.modelName(), roadmap.confidenceScore(), roadmap.totalSemesters(),
                roadmap.totalCredits(), labelledTerms, check, roadmap.warnings(), roadmap.studyMethods(),
                labelledCompleted, current);
    }

    /**
     * Spreads the needed average over the courses: target = expected + shift, where the shift is the same for
     * every course, then clamped to [5, 10]. Clamped courses no longer move, so the shift is recomputed for the
     * others until the credit-weighted average matches the need (or nothing can move any more).
     */
    static Map<String, Double> allocate(List<Item> items, Double required) {
        Map<String, Double> result = new HashMap<>();
        if (items.isEmpty()) {
            return result;
        }
        if (required == null) {
            // No goal: aim to keep your usual level, and at least pass.
            items.forEach(i -> result.put(i.id(), ceil1(Math.max(PASS, i.expected()))));
            return result;
        }
        Map<String, Double> value = new HashMap<>();
        items.forEach(i -> value.put(i.id(), i.expected()));
        Set<String> fixed = new HashSet<>();
        for (int round = 0; round < 8; round++) {
            double points = 0;
            int credits = 0;
            double freePoints = 0;
            int freeCredits = 0;
            for (Item i : items) {
                points += value.get(i.id()) * i.credits();
                credits += i.credits();
                if (!fixed.contains(i.id())) {
                    freePoints += value.get(i.id()) * i.credits();
                    freeCredits += i.credits();
                }
            }
            double gap = required * credits - points;
            if (Math.abs(gap) < 0.01 || freeCredits == 0) {
                break;
            }
            double shift = gap / freeCredits;
            boolean clamped = false;
            for (Item i : items) {
                if (fixed.contains(i.id())) {
                    continue;
                }
                double next = value.get(i.id()) + shift;
                if (next >= 10.0 || next <= PASS) {
                    next = Math.max(PASS, Math.min(10.0, next));
                    fixed.add(i.id());
                    clamped = true;
                }
                value.put(i.id(), next);
            }
            if (!clamped) {
                break;
            }
        }
        // Round up to one decimal so meeting every target always meets the goal.
        items.forEach(i -> result.put(i.id(), ceil1(Math.max(PASS, Math.min(10.0, value.get(i.id()))))));
        return result;
    }

    private static List<JourneyTermDto> completedTerms(List<TranscriptRow> transcript, Reviewer reviewer) {
        Map<String, List<TranscriptRow>> byTerm = new LinkedHashMap<>();
        for (TranscriptRow row : transcript) {
            if (!"IN_PROGRESS".equalsIgnoreCase(row.status())) {
                byTerm.computeIfAbsent(row.semesterCode() == null ? "—" : row.semesterCode(), k -> new ArrayList<>())
                        .add(row);
            }
        }
        List<JourneyTermDto> result = new ArrayList<>();
        Map<String, TranscriptRow> latest = new HashMap<>();
        for (Map.Entry<String, List<TranscriptRow>> entry : byTerm.entrySet()) {
            double points = 0;
            int credits = 0;
            int earned = 0;
            List<JourneyCourseDto> courses = new ArrayList<>();
            String title = entry.getKey();
            for (TranscriptRow row : entry.getValue()) {
                title = row.semesterName() == null ? title : row.semesterName();
                String[] review = reviewer.review(row);
                courses.add(new JourneyCourseDto(row.code(), row.name(), row.credits(), row.score(), row.status(),
                        null, null, null, review[1], review[0]));
                if ("PASSED".equalsIgnoreCase(row.status()) || "EXEMPTED".equalsIgnoreCase(row.status())) {
                    earned += row.credits();
                }
                if (row.score() != null && row.credits() > 0
                        && ("PASSED".equalsIgnoreCase(row.status()) || "FAILED".equalsIgnoreCase(row.status()))) {
                    points += row.score() * row.credits();
                    credits += row.credits();
                    TranscriptRow previous = latest.get(row.courseId());
                    if (previous == null || !"PASSED".equalsIgnoreCase(previous.status())
                            || "PASSED".equalsIgnoreCase(row.status())) {
                        latest.put(row.courseId(), row);
                    }
                }
            }
            double cumPoints = 0;
            int cumCredits = 0;
            for (TranscriptRow row : latest.values()) {
                cumPoints += row.score() * row.credits();
                cumCredits += row.credits();
            }
            result.add(new JourneyTermDto(entry.getKey(), title, "COMPLETED", earned,
                    credits == 0 ? null : round2(points / credits),
                    cumCredits == 0 ? null : round2(cumPoints / cumCredits), courses,
                    null));
        }
        return result;
    }

    private static JourneyTermDto currentTerm(List<TranscriptRow> inProgress, Map<String, Double> targets,
            Map<String, Double> expected, Double cumulative, Habits habits) {
        if (inProgress.isEmpty()) {
            return null;
        }
        List<JourneyCourseDto> courses = new ArrayList<>();
        int credits = 0;
        for (TranscriptRow row : inProgress) {
            credits += row.credits();
            Double usual = expected.get("now:" + row.courseId());
            String tip = StudentRoadmapPlanner.courseTip(new StudentRoadmapPlanner.PlannerCourse(
                    row.courseId(), row.code(), row.name(), row.credits(), row.category(), true, 0, false, null,
                    List.of(), List.of()));
            if (tip != null && usual != null && habits.overall() - usual >= 0.4) {
                tip += String.format(Locale.ROOT,
                        " This is a weaker area for you (usually %.1f vs %.1f overall): add two focused hours a week.",
                        usual, habits.overall());
            }
            courses.add(new JourneyCourseDto(row.code(), row.name(), row.credits(), null, "IN_PROGRESS",
                    targets.get("now:" + row.courseId()), usual, tip));
        }
        TranscriptRow first = inProgress.get(0);
        return new JourneyTermDto(first.semesterCode(), first.semesterName() == null ? first.semesterCode()
                : first.semesterName(), "IN_PROGRESS", credits, null, cumulative, courses, null);
    }

    /**
     * Comments on a finished course: whether the result is good for the student's goal, whether it has to be
     * retaken (failed) or is worth re-studying to lift the GPA, or which strength it shows.
     */
    record Reviewer(Habits habits, Double targetGpa, int gradedCredits, Map<String, TranscriptRow> graded,
            Map<String, String> retakeTermOf) {

        /** @return {tone, text} */
        String[] review(TranscriptRow row) {
            String status = row.status() == null ? "" : row.status().toUpperCase(Locale.ROOT);
            if ("EXEMPTED".equals(status)) {
                return new String[] {"EXEMPT", "Exempted: it counts as done and does not affect your GPA."};
            }
            if ("FAILED".equals(status) || "NOT_PASSED".equals(status)) {
                TranscriptRow latest = graded.get(row.courseId());
                if (latest != null && "PASSED".equalsIgnoreCase(latest.status()) && latest != row) {
                    return new String[] {"OK", String.format(Locale.ROOT,
                            "Not passed in this attempt; you passed it later with %.1f.", latest.score())};
                }
                String when = retakeTermOf.get(row.courseId());
                String plan = when == null ? "Register it again as soon as a slot opens."
                        : "this term".equals(when) ? "You are retaking it this term."
                        : "The retake is planned for " + when + ".";
                return new String[] {"RETAKE", String.format(Locale.ROOT,
                        "Not passed%s: you must retake it. %s Go through the old exams and the parts you lost "
                                + "points on, and attend every class to keep the attendance rule.",
                        row.score() == null ? "" : String.format(Locale.ROOT, " (%.1f)", row.score()), plan)};
            }
            if (row.score() == null || row.credits() <= 0) {
                return new String[] {"OK", row.score() == null ? "Pass/fail course: it does not count toward GPA."
                        : String.format(Locale.ROOT, "Scored %.1f. This course does not count toward GPA.",
                                row.score())};
            }
            double score = row.score();
            boolean hasTarget = targetGpa != null;
            double bar = hasTarget ? targetGpa : habits.overall();
            String barName = hasTarget ? "target GPA" : "average";
            if (score >= 8.5) {
                return new String[] {"STRONG", String.format(Locale.ROOT,
                        "Strong result (%.1f). This is a subject you can lean on: take its follow-up courses "
                                + "with confidence and help classmates to keep it fresh.", score)};
            }
            if (score >= bar) {
                return new String[] {"GOOD", String.format(Locale.ROOT,
                        "Good result (%.1f), at or above your %s of %.1f. No need to study it again.", score, barName,
                        bar)};
            }
            double improveTo = Math.min(10.0, ceil1(bar + 0.5));
            double gain = gradedCredits == 0 ? 0 : (improveTo - score) * row.credits() / gradedCredits;
            if (score < bar - 1.0 && row.credits() >= 3 && gain >= 0.03) {
                return new String[] {"IMPROVE", String.format(Locale.ROOT,
                        "Below your %s (%.1f vs %.1f). Re-studying it to reach %.1f would lift your GPA by about "
                                + "+%.2f. Worth doing if a later term has a free slot.",
                        barName, score, bar, improveTo, gain)};
            }
            String follow = score < bar - 0.5 && !prefixOf(row.code()).startsWith("OJT")
                    ? " Review its key topics before the courses that build on it." : "";
            return new String[] {"OK", String.format(Locale.ROOT,
                    "Passed (%.1f), close to your %s of %.1f. Not worth retaking.%s", score, barName, bar, follow)};
        }
    }

    /** Adds a line to the study tip when this kind of course is a weaker area for the student. */
    private static RoadmapCourseDto withPersonalTip(RoadmapCourseDto c, Habits habits) {
        if (c.expectedScore() == null || c.studyTip() == null || c.studyTip().contains("weaker area")) {
            return c;
        }
        double gap = habits.overall() - c.expectedScore();
        if (gap < 0.4) {
            return c;
        }
        String tip = c.studyTip() + String.format(Locale.ROOT,
                " This is a weaker area for you (usually %.1f vs %.1f overall): add two focused hours a week.",
                c.expectedScore(), habits.overall());
        return new RoadmapCourseDto(c.courseId(), c.courseCode(), c.courseName(), c.credits(), c.categoryName(),
                c.isMandatory(), c.priority(), c.status(), c.reason(), c.prerequisites(), c.retake(), tip,
                c.targetScore(), c.expectedScore(), c.guide());
    }

    /** The student's average per course family (code prefix), per category and overall, from passed courses. */
    private record Habits(Map<String, double[]> byPrefix, Map<String, double[]> byCategory, double overall) {
        static Habits of(Iterable<TranscriptRow> graded) {
            Map<String, double[]> prefix = new HashMap<>();
            Map<String, double[]> category = new HashMap<>();
            double points = 0;
            int credits = 0;
            for (TranscriptRow row : graded) {
                if (!"PASSED".equalsIgnoreCase(row.status())) {
                    continue;
                }
                add(prefix, prefixOf(row.code()), row);
                if (row.category() != null) {
                    add(category, row.category().toUpperCase(Locale.ROOT), row);
                }
                points += row.score() * row.credits();
                credits += row.credits();
            }
            return new Habits(prefix, category, credits == 0 ? 6.5 : points / credits);
        }

        private static void add(Map<String, double[]> map, String key, TranscriptRow row) {
            double[] acc = map.computeIfAbsent(key, k -> new double[2]);
            acc[0] += row.score() * row.credits();
            acc[1] += row.credits();
        }

        double expected(String code, String category, Double lastFailedScore) {
            double[] p = byPrefix.get(prefixOf(code));
            double[] c = category == null ? null : byCategory.get(category.toUpperCase(Locale.ROOT));
            double value = p != null ? p[0] / p[1] : c != null ? c[0] / c[1] : overall;
            if (lastFailedScore != null) {
                // A retake usually lands a little under the student's normal level.
                value = Math.max(PASS, value - 0.5);
            }
            return value;
        }
    }

    private static Map<String, Double> expectedById(List<Item> items) {
        Map<String, Double> map = new HashMap<>();
        items.forEach(i -> map.put(i.id(), round1(i.expected())));
        return map;
    }

    private static Double lastScore(Map<String, TranscriptRow> graded, String courseId) {
        TranscriptRow row = graded.get(courseId);
        return row == null ? null : row.score();
    }

    /** The curriculum semester most of these courses' credits belong to (ties: the higher one); null if none. */
    static Integer dominantSemester(List<String> courseIds, Map<String, Integer> semesterOf,
            Map<String, Integer> creditsOf) {
        Map<Integer, Integer> weight = new HashMap<>();
        for (String id : courseIds) {
            Integer sem = semesterOf.get(id);
            if (sem != null) {
                weight.merge(sem, Math.max(1, creditsOf.getOrDefault(id, 1)), Integer::sum);
            }
        }
        return weight.entrySet().stream()
                .max((a, b) -> a.getValue().equals(b.getValue()) ? Integer.compare(a.getKey(), b.getKey())
                        : Integer.compare(a.getValue(), b.getValue()))
                .map(Map.Entry::getKey).orElse(null);
    }

    static String label(int semester) {
        return semester == 0 ? "Prep" : "Sem " + semester;
    }

    static String prefixOf(String code) {
        if (code == null) {
            return "";
        }
        String upper = code.strip().toUpperCase(Locale.ROOT);
        return upper.length() >= 3 ? upper.substring(0, 3) : upper;
    }

    private static double ceil1(double v) {
        return Math.ceil(v * 10 - 1e-9) / 10.0;
    }

    private static double round1(double v) {
        return Math.round(v * 10) / 10.0;
    }

    private static double round2(double v) {
        return Math.round(v * 100) / 100.0;
    }
}
