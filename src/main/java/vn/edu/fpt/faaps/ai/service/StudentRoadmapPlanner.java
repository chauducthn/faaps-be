package vn.edu.fpt.faaps.ai.service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import vn.edu.fpt.faaps.ai.dto.StudentAiDtos.RoadmapCourseDto;
import vn.edu.fpt.faaps.ai.dto.StudentAiDtos.RoadmapGoalCheckDto;
import vn.edu.fpt.faaps.ai.dto.StudentAiDtos.RoadmapSemesterDto;

/**
 * Turns the courses a student still has to take into a term-by-term plan.
 *
 * <p>The planner is pure logic so it can be tested without a database. It
 * <ul>
 *   <li>schedules failed courses first, so the retake does not block later courses;</li>
 *   <li>only schedules a course once its prerequisites are passed or planned in an earlier term
 *       (rows in the same prerequisite group are alternatives, different groups are all required);</li>
 *   <li>spreads the remaining credits over the terms left until the target graduation term, never above the
 *       credit limit;</li>
 *   <li>when that misses the target, starts the longest prerequisite chain first and fills the terms;</li>
 *   <li>gives OJT a term of its own, as FPT University does;</li>
 *   <li>labels every term with a real code (SP, SU, FA) and suggests a study method per course and per term.</li>
 * </ul>
 */
final class StudentRoadmapPlanner {

    private static final Pattern TERM_CODE = Pattern.compile("^(SP|SU|FA)(\\d{2}|\\d{4})$");
    private static final List<String> SEASONS = List.of("SP", "SU", "FA");
    private static final int MAX_TERMS = 30;
    /** A course may be pulled at most this many curriculum semesters ahead of the earliest one still open. */
    private static final int LOOKAHEAD = 2;

    private static final Set<String> CODING_PREFIXES = Set.of("PRF", "PRO", "PRJ", "PRN", "PRM", "CSD", "DBI",
            "SWT", "SWE", "WED", "WEB", "LAB", "AIL", "AIP", "DAP", "DPL", "CPV", "MMA", "PRU", "JIS", "JIT", "WDP");
    private static final Set<String> MATH_PREFIXES = Set.of("MAE", "MAS", "MAI", "MAA", "MAC", "MAT", "MAD");
    private static final Set<String> LANGUAGE_PREFIXES = Set.of("ENT", "ENW", "ENM", "TRS", "JPD", "JPS",
            "KOR", "CHN", "EAP", "EAW", "PEN");
    private static final Set<String> HARDWARE_PREFIXES = Set.of("DCD", "MIP", "ACD", "ECI", "EEA", "ESD", "IOT",
            "CEA", "PHY", "ELE");
    private static final Set<String> PROJECT_PREFIXES = Set.of("EXE", "PMG", "SWP", "SWR", "SWD", "SWM", "SSG",
            "WDU", "SSL", "OBE");
    private static final Set<String> POLITICS_PREFIXES = Set.of("MLN", "VNR", "HCM", "PHE");
    private static final Set<String> THEORY_PREFIXES = Set.of("SSC", "ECO", "ACC", "MKT", "LAW", "ITE", "NWC",
            "OSG", "SEC", "IAO", "CSI");
    private static final Set<String> SPORT_PREFIXES = Set.of("VOV", "PES", "TMI", "OTP");

    private StudentRoadmapPlanner() {}

    /** A course the student still has to complete. */
    record PlannerCourse(
            String id,
            String code,
            String name,
            int credits,
            String category,
            boolean mandatory,
            int curriculumSemester,
            boolean retake,
            Double lastScore,
            /** Prerequisite course ids, grouped: any id inside a group satisfies it, every group is required. */
            List<List<String>> prerequisiteGroups,
            List<String> prerequisiteCodes) {}

    record PlannerInput(
            List<PlannerCourse> courses,
            /** Course ids that already count as done (passed, exempted or still in progress). */
            Set<String> satisfiedCourseIds,
            String startTerm,
            String targetGraduationTerm,
            int maxCreditsPerTerm,
            String orientation,
            Double currentGpa,
            Double targetGpa,
            int passedCredits) {}

    record PlannerResult(List<RoadmapSemesterDto> semesters, RoadmapGoalCheckDto goalCheck,
            List<String> warnings, List<String> studyMethods) {}

    /** The last term of the shortest valid plan at the given credit limit; null when nothing is left to plan. */
    static String earliestGraduationTerm(List<PlannerCourse> courses, Set<String> satisfied, String startTerm,
            int maxCreditsPerTerm) {
        return plan(new PlannerInput(courses, satisfied, startTerm, null, maxCreditsPerTerm, null, null, null, 0))
                .goalCheck().projectedGraduationTerm();
    }

    static PlannerResult plan(PlannerInput input) {
        List<String> warnings = new ArrayList<>();
        List<PlannerCourse> open = new ArrayList<>(input.courses());
        int remainingCredits = open.stream().mapToInt(PlannerCourse::credits).sum();
        int maxCredits = Math.max(1, input.maxCreditsPerTerm());

        Integer termsUntilTarget = input.targetGraduationTerm() == null ? null
                : termDistance(input.startTerm(), input.targetGraduationTerm());
        if (termsUntilTarget != null && termsUntilTarget < 1 && !open.isEmpty()) {
            warnings.add("Your target graduation term " + input.targetGraduationTerm()
                    + " is before the next term you can register (" + input.startTerm() + ").");
        }
        int load = recommendedLoad(remainingCredits, termsUntilTarget, maxCredits);

        Map<String, Integer> unlocks = unlockCounts(open);
        Arrangement best = bestArrangement(open, unlocks, input.satisfiedCourseIds(), termsUntilTarget, maxCredits);
        List<List<PlannerCourse>> terms = best.terms();
        Set<String> forced = best.forced();
        if (!forced.isEmpty()) {
            warnings.add("Prerequisites for " + String.join(", ", forced)
                    + " are not met by any passed or planned course. Check them with your advisor.");
        }

        List<RoadmapSemesterDto> semesters = new ArrayList<>();
        String term = input.startTerm();
        for (int i = 0; i < terms.size(); i++) {
            semesters.add(toSemester(i + 1, term, terms.get(i), unlocks, maxCredits, input));
            term = nextTerm(term);
        }

        String projected = semesters.isEmpty() ? null : semesters.get(semesters.size() - 1).semesterCode();
        Boolean onTrack = null;
        if (input.targetGraduationTerm() != null && projected != null) {
            Integer distance = termDistance(projected, input.targetGraduationTerm());
            onTrack = distance != null && distance >= 1;
            if (!onTrack) {
                warnings.add("At up to " + maxCredits + " credits per term, " + projected + " is the earliest you can "
                        + "graduate because of prerequisites and the OJT term: later than your target "
                        + input.targetGraduationTerm() + ". Choose " + projected + " or later in your goals.");
            }
        }

        Double required = requiredAverage(input.currentGpa(), input.passedCredits(), remainingCredits,
                input.targetGpa());
        if (required != null && required > 10.0) {
            warnings.add(String.format(Locale.ROOT,
                    "A GPA of %.2f is out of reach: even 10/10 on every remaining course is not enough. "
                            + "Set a target you can reach to keep the plan useful.", input.targetGpa()));
        } else if (required != null && required >= 8.5) {
            warnings.add(String.format(Locale.ROOT,
                    "To reach GPA %.2f you need about %.2f on every remaining course. Keep a lighter load "
                            + "in heavy terms.", input.targetGpa(), required));
        }

        int retakes = (int) input.courses().stream().filter(PlannerCourse::retake).count();
        RoadmapGoalCheckDto check = new RoadmapGoalCheckDto(input.startTerm(), input.targetGraduationTerm(),
                projected, onTrack, remainingCredits, load, input.currentGpa(), input.targetGpa(),
                required == null ? null : Math.round(Math.min(required, 99.0) * 100.0) / 100.0, retakes);
        return new PlannerResult(semesters, check, warnings, studyMethods(input, retakes, required));
    }

    /** One way to spread the courses over terms; {@code forced} lists courses placed without their prerequisites. */
    private record Arrangement(List<List<PlannerCourse>> terms, Set<String> forced) {}

    /**
     * Tries the gentlest plan first (curriculum order, credits spread evenly) and only trades comfort for speed
     * when it is needed: longest prerequisite chain first, then full terms. The first plan that meets the target
     * wins; without a target, or when none meets it, the shortest one does.
     */
    private static Arrangement bestArrangement(List<PlannerCourse> open, Map<String, Integer> unlocks,
            Set<String> satisfied, Integer termsUntilTarget, int maxCredits) {
        Map<String, Integer> chains = chainLengths(open, satisfied);
        List<Integer> targets = new ArrayList<>();
        if (termsUntilTarget != null && termsUntilTarget >= 1) {
            targets.add(termsUntilTarget);
        }
        targets.add(null);
        Arrangement best = null;
        for (Integer spreadOver : targets) {
            for (boolean chainFirst : new boolean[] {false, true}) {
                Arrangement next = arrange(open, unlocks, chains, chainFirst, satisfied, spreadOver, maxCredits);
                if (next.forced().isEmpty() && termsUntilTarget != null && next.terms().size() <= termsUntilTarget) {
                    return next;
                }
                if (best == null || next.forced().size() < best.forced().size()
                        || (next.forced().size() == best.forced().size()
                                && next.terms().size() < best.terms().size())) {
                    best = next;
                }
            }
        }
        return best;
    }

    private static Arrangement arrange(List<PlannerCourse> courses, Map<String, Integer> unlocks,
            Map<String, Integer> chains, boolean chainFirst, Set<String> satisfied, Integer spreadOver,
            int maxCredits) {
        List<PlannerCourse> open = new ArrayList<>(courses);
        Set<String> planIds = new HashSet<>();
        open.forEach(course -> planIds.add(course.id()));
        open.sort(chainFirst ? chainOrder(chains, unlocks) : priorityOrder(unlocks));
        Map<String, Integer> plannedTerm = new HashMap<>();
        List<List<PlannerCourse>> terms = new ArrayList<>();
        Set<String> forced = new LinkedHashSet<>();
        while (!open.isEmpty() && terms.size() < MAX_TERMS) {
            int termIndex = terms.size();
            // Re-balance every term so a light term (blocked by prerequisites) is caught up later.
            int openCredits = open.stream().mapToInt(PlannerCourse::credits).sum();
            int termLoad = spreadOver == null ? maxCredits
                    : recommendedLoad(openCredits, spreadOver - termIndex, maxCredits);
            List<PlannerCourse> picked = pickTerm(open, termIndex, termLoad, maxCredits, satisfied, planIds,
                    plannedTerm, chainFirst);
            if (picked.isEmpty()) {
                // Nothing is unlocked: the prerequisites can never be met inside this plan. Schedule the first open
                // course anyway so the plan finishes, and tell the student.
                PlannerCourse first = open.get(0);
                picked = List.of(first);
                forced.add(first.code());
            }
            for (PlannerCourse course : picked) {
                plannedTerm.put(course.id(), termIndex);
                open.remove(course);
            }
            terms.add(picked);
        }
        return new Arrangement(terms, forced);
    }

    /** Number of terms the longest prerequisite chain starting at each course still needs, the course included. */
    private static Map<String, Integer> chainLengths(List<PlannerCourse> courses, Set<String> satisfied) {
        Map<String, List<String>> dependents = new HashMap<>();
        for (PlannerCourse course : courses) {
            for (List<String> group : course.prerequisiteGroups()) {
                if (group.stream().noneMatch(satisfied::contains)) {
                    group.forEach(p -> dependents.computeIfAbsent(p, k -> new ArrayList<>()).add(course.id()));
                }
            }
        }
        Map<String, Integer> lengths = new HashMap<>();
        for (PlannerCourse course : courses) {
            chainLength(course.id(), dependents, lengths, new HashSet<>());
        }
        return lengths;
    }

    private static int chainLength(String id, Map<String, List<String>> dependents, Map<String, Integer> lengths,
            Set<String> path) {
        Integer known = lengths.get(id);
        if (known != null) {
            return known;
        }
        if (!path.add(id)) {
            return 0; // A prerequisite loop in the data: stop here.
        }
        int longest = 0;
        for (String next : dependents.getOrDefault(id, List.of())) {
            longest = Math.max(longest, chainLength(next, dependents, lengths, path));
        }
        path.remove(id);
        lengths.put(id, longest + 1);
        return longest + 1;
    }

    /** OJT goes in its curriculum place: once no course of an earlier semester is left. */
    private static boolean ojtIsDue(PlannerCourse ojt, List<PlannerCourse> open) {
        return open.stream().noneMatch(c -> !isOjt(c) && c.curriculumSemester() < ojt.curriculumSemester());
    }

    private static List<PlannerCourse> pickTerm(List<PlannerCourse> open, int termIndex, int load, int maxCredits,
            Set<String> satisfied, Set<String> planIds, Map<String, Integer> plannedTerm, boolean chainFirst) {
        int earliestOpen = open.stream().mapToInt(PlannerCourse::curriculumSemester).min().orElse(0);
        List<PlannerCourse> picked = new ArrayList<>();
        int[] credits = {0};
        if (chainFirst) {
            for (PlannerCourse course : open) {
                if (isOjt(course) && ojtIsDue(course, open)
                        && prerequisitesMet(course, termIndex, satisfied, planIds, plannedTerm)) {
                    return List.of(course);
                }
            }
        }
        PlannerCourse ojt = null;
        // First pass keeps the curriculum order (a short look-ahead); the second fills the spare credits.
        for (int pass = 0; pass < 2; pass++) {
            for (PlannerCourse course : open) {
                if (picked.contains(course) || !prerequisitesMet(course, termIndex, satisfied, planIds, plannedTerm)) {
                    continue;
                }
                if (pass == 0 && !chainFirst && !course.retake()
                        && course.curriculumSemester() > earliestOpen + LOOKAHEAD) {
                    continue;
                }
                if (isOjt(course)) {
                    if (picked.isEmpty() && !chainFirst) {
                        return List.of(course);
                    }
                    ojt = course;
                    continue;
                }
                if (!picked.isEmpty()
                        && (credits[0] + course.credits() > load || credits[0] + course.credits() > maxCredits)) {
                    continue;
                }
                picked.add(course);
                credits[0] += course.credits();
            }
        }
        if (picked.isEmpty() && ojt != null) {
            return List.of(ojt);
        }
        return picked;
    }

    private static boolean prerequisitesMet(PlannerCourse course, int termIndex, Set<String> satisfied,
            Set<String> planIds, Map<String, Integer> plannedTerm) {
        for (List<String> group : course.prerequisiteGroups()) {
            boolean groupMet = false;
            boolean groupReachable = false;
            for (String prerequisite : group) {
                Integer term = plannedTerm.get(prerequisite);
                if (satisfied.contains(prerequisite) || (term != null && term < termIndex)) {
                    groupMet = true;
                    break;
                }
                if (planIds.contains(prerequisite)) {
                    groupReachable = true;
                }
            }
            // A prerequisite outside the curriculum and the transcript cannot be planned; do not let it block.
            if (!groupMet && groupReachable) {
                return false;
            }
        }
        return true;
    }

    private static Comparator<PlannerCourse> priorityOrder(Map<String, Integer> unlocks) {
        return Comparator.comparing((PlannerCourse c) -> c.retake() ? 0 : 1)
                .thenComparingInt(PlannerCourse::curriculumSemester)
                .thenComparing(c -> c.mandatory() ? 0 : 1)
                .thenComparing(c -> -unlocks.getOrDefault(c.id(), 0))
                .thenComparing(PlannerCourse::code, Comparator.nullsLast(String::compareTo));
    }

    /** The course that starts the longest prerequisite chain first, so the chain does not delay graduation. */
    private static Comparator<PlannerCourse> chainOrder(Map<String, Integer> chains, Map<String, Integer> unlocks) {
        return Comparator.comparing((PlannerCourse c) -> -chains.getOrDefault(c.id(), 1))
                .thenComparing(priorityOrder(unlocks));
    }

    private static Map<String, Integer> unlockCounts(List<PlannerCourse> courses) {
        Map<String, Integer> counts = new HashMap<>();
        for (PlannerCourse course : courses) {
            for (List<String> group : course.prerequisiteGroups()) {
                for (String prerequisite : group) {
                    counts.merge(prerequisite, 1, Integer::sum);
                }
            }
        }
        return counts;
    }

    private static int recommendedLoad(int remainingCredits, Integer termsUntilTarget, int maxCredits) {
        if (remainingCredits <= 0) {
            return maxCredits;
        }
        if (termsUntilTarget == null || termsUntilTarget < 1) {
            return maxCredits;
        }
        int balanced = (int) Math.ceil(remainingCredits / (double) termsUntilTarget);
        // A very light term wastes a semester's fees; keep at least a normal part-time load when it fits.
        return Math.max(Math.min(10, maxCredits), Math.min(balanced, maxCredits));
    }

    private static RoadmapSemesterDto toSemester(int number, String term, List<PlannerCourse> courses,
            Map<String, Integer> unlocks, int maxCredits, PlannerInput input) {
        List<RoadmapCourseDto> dtos = new ArrayList<>();
        int credits = 0;
        for (PlannerCourse course : courses) {
            credits += course.credits();
            dtos.add(toCourse(course, unlocks.getOrDefault(course.id(), 0), input.orientation()));
        }
        String note = credits + " credits · " + courses.size() + (courses.size() == 1 ? " course" : " courses")
                + " · limit " + maxCredits;
        return new RoadmapSemesterDto(number, term, termTitle(term), credits, number == 1 ? "PLANNED" : "SUGGESTED",
                dtos, note, termMethod(courses, input));
    }

    private static RoadmapCourseDto toCourse(PlannerCourse course, int unlockCount, String orientation) {
        String priority = course.retake() || unlockCount >= 2 ? "HIGH" : course.mandatory() ? "MEDIUM" : "LOW";
        List<String> reasons = new ArrayList<>();
        if (course.retake()) {
            reasons.add(course.lastScore() == null ? "Retake: you did not pass this course yet."
                    : String.format(Locale.ROOT, "Retake: last score %.1f.", course.lastScore()));
        }
        if (isSlot(course)) {
            reasons.add("Elective slot of your curriculum (semester " + course.curriculumSemester()
                    + "): pick the course for it in Curriculum Courses, e.g. the capstone project.");
        } else {
            reasons.add(course.mandatory() ? "Mandatory course of your curriculum (semester "
                    + course.curriculumSemester() + ")." : "Elective that counts toward your specialization.");
        }
        if (unlockCount > 0) {
            reasons.add("Prerequisite for " + unlockCount + (unlockCount == 1 ? " later course." : " later courses."));
        }
        if (orientation != null && !orientation.isBlank()) {
            reasons.add("Fits your " + orientation.toUpperCase(Locale.ROOT).replace('_', ' ') + " track.");
        }
        return new RoadmapCourseDto(course.id(), course.code(), course.name(), course.credits(), course.category(),
                course.mandatory(), priority, "PLANNED", String.join(" ", reasons), course.prerequisiteCodes(),
                course.retake(), courseTip(course));
    }

    static String courseTip(PlannerCourse course) {
        String tip;
        String prefix = prefixOf(course.code());
        if (isOjt(course)) {
            tip = "Treat OJT as a real job: update your CV and portfolio one term ahead and keep a weekly work log.";
        } else if (isCapstone(course)) {
            tip = "Form your team early, freeze the scope by week 2 and demo working software every sprint.";
        } else if (CODING_PREFIXES.contains(prefix)) {
            tip = "Code every day: redo each lab without looking at the sample, push to Git, and practise the PE "
                    + "(practical exam) format under time limits.";
        } else if (HARDWARE_PREFIXES.contains(prefix)) {
            tip = "Rebuild every circuit or lab yourself, keep a lab notebook, and simulate (Proteus, Logisim) before "
                    + "each lab session.";
        } else if (MATH_PREFIXES.contains(prefix)) {
            tip = "Solve a problem set each week and redo past progress tests under time limits; formulas on one sheet.";
        } else if (LANGUAGE_PREFIXES.contains(prefix)) {
            tip = "Practise 20 minutes a day (vocabulary app + speaking); attendance and in-class speaking weigh a lot.";
        } else if (PROJECT_PREFIXES.contains(prefix)) {
            tip = "Meet your team every week, keep the deliverables (backlog, report, slides) up to date, and rehearse "
                    + "each presentation: they make most of the grade.";
        } else if (POLITICS_PREFIXES.contains(prefix)) {
            tip = "One mind map per chapter, do the online quizzes, and review with past multiple-choice finals.";
        } else if (SPORT_PREFIXES.contains(prefix)) {
            tip = "Attend every session; the grade comes from attendance and the practical test.";
        } else if (THEORY_PREFIXES.contains(prefix)) {
            tip = "Summarise each lesson in short notes, review weekly, and practise past exam questions.";
        } else if (isSlot(course)) {
            tip = "Pick the course for this slot first (Curriculum Courses), then plan it like a project course.";
        } else {
            tip = "Review the slides after each class, keep attendance above 80% and start assignments in week 1.";
        }
        if (course.retake()) {
            tip += " For the retake, find which assessment cost you the pass and practise that format first.";
        }
        return tip;
    }

    private static String termMethod(List<PlannerCourse> courses, PlannerInput input) {
        if (courses.size() == 1 && isOjt(courses.get(0))) {
            return "OJT term: no other courses. Use the evenings to prepare for the capstone topic.";
        }
        long coding = courses.stream().filter(c -> CODING_PREFIXES.contains(prefixOf(c.code()))).count();
        boolean hasRetake = courses.stream().anyMatch(PlannerCourse::retake);
        List<String> parts = new ArrayList<>();
        if (hasRetake) {
            parts.add("Clear the retake first; give it your best study hours.");
        }
        if (coding >= 3) {
            parts.add("Heavy coding term: block two hours a day for labs and start assignments in week 1.");
        } else if (courses.stream().anyMatch(StudentRoadmapPlanner::isCapstone)) {
            parts.add("Capstone term: meet your team twice a week and keep other courses light.");
        } else {
            parts.add("Balanced term: plan a weekly review for each course and track deadlines in one calendar.");
        }
        if (input.targetGpa() != null && input.targetGpa() >= 8.0) {
            parts.add("Aim for 8+ on progress tests; they are cheaper to win than the final exam.");
        }
        return String.join(" ", parts);
    }

    private static List<String> studyMethods(PlannerInput input, int retakes, Double required) {
        List<String> methods = new ArrayList<>();
        String orientation = input.orientation() == null ? "" : input.orientation().strip().toUpperCase(Locale.ROOT);
        methods.add(switch (orientation) {
            case "JOB" -> "Job track: favour project work, build one portfolio project per term and prepare OJT early.";
            case "ACADEMIC" -> "Academic track: master the theory of core courses and review past exams weekly.";
            case "RESEARCH" -> "Research track: pair core courses with seminars and join a lecturer's research group.";
            case "ENTREPRENEURIAL" -> "Entrepreneur track: use EXE and capstone to validate a real product idea.";
            default -> "Clear prerequisites early and balance heavy coding courses with general subjects.";
        });
        if (retakes > 0) {
            methods.add("You have " + retakes + (retakes == 1 ? " course" : " courses")
                    + " to retake. They are planned first because later courses depend on them.");
        }
        if (required != null && required <= 10.0) {
            methods.add(String.format(Locale.ROOT,
                    "Average %.2f or more on the remaining courses to reach your target GPA.", Math.max(0, required)));
        }
        methods.add("Keep attendance above 80% in every course; missing more fails the course regardless of scores.");
        methods.add("Book a session with your advisor before each registration window to review this plan.");
        return methods;
    }

    static Double requiredAverage(Double currentGpa, int passedCredits, int remainingCredits, Double targetGpa) {
        if (targetGpa == null || remainingCredits <= 0) {
            return null;
        }
        double earned = currentGpa == null ? 0.0 : currentGpa * Math.max(0, passedCredits);
        return (targetGpa * (passedCredits + remainingCredits) - earned) / remainingCredits;
    }

    // ---- term codes -------------------------------------------------------------------------------------------

    /** Normalizes SP26 / SP2026 / sp2026 to SP2026, or returns null when the code is not a term code. */
    static String normalizeTerm(String code) {
        if (code == null) {
            return null;
        }
        Matcher matcher = TERM_CODE.matcher(code.strip().toUpperCase(Locale.ROOT));
        if (!matcher.matches()) {
            return null;
        }
        String year = matcher.group(2);
        return matcher.group(1) + (year.length() == 2 ? "20" + year : year);
    }

    static String nextTerm(String term) {
        String normalized = normalizeTerm(term);
        if (normalized == null) {
            return term;
        }
        int season = SEASONS.indexOf(normalized.substring(0, 2));
        int year = Integer.parseInt(normalized.substring(2));
        return season == 2 ? "SP" + (year + 1) : SEASONS.get(season + 1) + year;
    }

    /** Number of terms from {@code from} to {@code to}, both included; null when either is not a term code. */
    static Integer termDistance(String from, String to) {
        Integer a = termOrdinal(from);
        Integer b = termOrdinal(to);
        return a == null || b == null ? null : b - a + 1;
    }

    private static Integer termOrdinal(String term) {
        String normalized = normalizeTerm(term);
        if (normalized == null) {
            return null;
        }
        return Integer.parseInt(normalized.substring(2)) * 3 + SEASONS.indexOf(normalized.substring(0, 2));
    }

    /** The term that contains the given month: January–April spring, May–August summer, otherwise fall. */
    static String termOf(int year, int month) {
        return (month <= 4 ? "SP" : month <= 8 ? "SU" : "FA") + year;
    }

    static String termTitle(String term) {
        String normalized = normalizeTerm(term);
        if (normalized == null) {
            return term;
        }
        String season = switch (normalized.substring(0, 2)) {
            case "SP" -> "Spring";
            case "SU" -> "Summer";
            default -> "Fall";
        };
        return season + " " + normalized.substring(2);
    }

    private static String prefixOf(String code) {
        if (code == null) {
            return "";
        }
        String upper = code.strip().toUpperCase(Locale.ROOT);
        return upper.length() >= 3 ? upper.substring(0, 3) : upper;
    }

    /** A curriculum placeholder the student still has to choose a course for (e.g. SE_GRA_ELE, XX_COM*2). */
    static boolean isSlot(PlannerCourse course) {
        String code = course.code() == null ? "" : course.code().toUpperCase(Locale.ROOT);
        return code.contains("*") || code.endsWith("_ELE") || code.contains("_ELE_") || code.contains("_COM");
    }

    static boolean isOjt(PlannerCourse course) {
        return prefixOf(course.code()).equals("OJT")
                || (course.category() != null && course.category().toUpperCase(Locale.ROOT).contains("OJT"));
    }

    private static boolean isCapstone(PlannerCourse course) {
        String code = course.code() == null ? "" : course.code().toUpperCase(Locale.ROOT);
        String category = course.category() == null ? "" : course.category().toUpperCase(Locale.ROOT);
        // "Specialization & Capstone" is a category of ordinary electives; only the project itself counts.
        return code.endsWith("490") || code.endsWith("491") || code.contains("_GRA")
                || category.equals("CAP") || category.contains("CAPSTONE PROJECT");
    }
}
