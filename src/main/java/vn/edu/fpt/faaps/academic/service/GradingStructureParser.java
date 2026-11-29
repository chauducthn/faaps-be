package vn.edu.fpt.faaps.academic.service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reads the grading structure that the FLM syllabus export stores on a course, for example:
 *
 * <pre>
 * Pass criteria: Min Avg Mark &gt;= 5 / 10
 * • Assignment / Lab (on-going, 3 parts): 30.0% | Criteria: &gt;0 • Duration: 135'
 * • Progress test (on-going, 2 parts): 20.0% | Criteria: &gt;0 • Duration: 30'
 * • Final exam (Final exam, 1 part): 30.0% | Criteria: 4 • Duration: 60'
 * </pre>
 *
 * <p>Every component is split into its parts (Progress test 1, Progress test 2), each carrying an equal share of
 * the component weight, because that is how the marks are entered at FPTU. "Criteria: &gt;0" means the part must be
 * taken (a zero fails the course); a number is the minimum mark of that part.
 *
 * <p>Courses imported without a structure (or with one this cannot read) get a single "Final score" column, so a
 * student can still record the result.
 */
public final class GradingStructureParser {

    static final BigDecimal DEFAULT_PASS_MARK = BigDecimal.valueOf(5);

    private static final Pattern PASS_MARK = Pattern.compile("Min\\s+Avg\\s+Mark\\s*>=?\\s*(\\d+(?:\\.\\d+)?)",
            Pattern.CASE_INSENSITIVE);
    /** "<name> (<category>, <n> part[s]): <w>% | Criteria: <c>": the last bracket before the colon is the category. */
    private static final Pattern COMPONENT = Pattern.compile(
            "^(.*)\\(([^()]*),\\s*(\\d+)\\s*parts?\\)\\s*:\\s*(\\d+(?:\\.\\d+)?)\\s*%\\s*(?:\\|\\s*Criteria\\s*:\\s*([^|•·\\n]*))?",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern CRITERIA_NUMBER = Pattern.compile("^(>=?|≥)?\\s*(\\d+(?:\\.\\d+)?)");

    private GradingStructureParser() {}

    /**
     * One mark to enter.
     *
     * @param minScore the lowest mark that keeps the course passable; {@code null} when there is none
     * @param mustBePositive "Criteria: &gt;0": a zero fails the course
     */
    public record GradeComponent(String key, String name, String category, BigDecimal weight, BigDecimal minScore,
            boolean mustBePositive, boolean finalExam) {}

    public record GradingScheme(BigDecimal passMark, List<GradeComponent> components, boolean fromSyllabus) {}

    public static GradingScheme parse(String raw) {
        BigDecimal passMark = DEFAULT_PASS_MARK;
        List<GradeComponent> components = new ArrayList<>();
        if (raw != null && !raw.isBlank()) {
            String text = raw.replace("\\n", "\n");
            Matcher pm = PASS_MARK.matcher(text);
            if (pm.find()) {
                passMark = new BigDecimal(pm.group(1));
            }
            List<Entry> entries = new ArrayList<>();
            for (String line : text.split("\\r?\\n")) {
                // Bullets come as "•", "-" or mangled characters: strip whatever precedes the name.
                String cleaned = line.replaceFirst("^[^\\p{L}\\p{N}]+", "").strip();
                Matcher m = COMPONENT.matcher(cleaned);
                if (m.find()) {
                    entries.add(new Entry(m.group(1).strip(), m.group(2).strip(),
                            Math.max(1, Integer.parseInt(m.group(3))), new BigDecimal(m.group(4)),
                            m.group(5) == null ? "" : m.group(5).strip()));
                }
            }
            int index = 0;
            for (Entry e : withoutGroupHeaders(entries)) {
                index++;
                boolean finalExam = e.category().toLowerCase(Locale.ROOT).contains("final")
                        || e.name().toLowerCase(Locale.ROOT).contains("final exam");
                boolean mustBePositive = e.criteria().startsWith(">0") || e.criteria().startsWith("> 0");
                BigDecimal minScore = null;
                if (!mustBePositive) {
                    Matcher cm = CRITERIA_NUMBER.matcher(e.criteria());
                    if (cm.find()) {
                        BigDecimal n = new BigDecimal(cm.group(2));
                        if (n.signum() > 0 && n.compareTo(BigDecimal.TEN) <= 0) {
                            minScore = n;
                        }
                    }
                }
                BigDecimal partWeight = e.weight().divide(BigDecimal.valueOf(e.parts()), 4, RoundingMode.HALF_UP)
                        .stripTrailingZeros();
                for (int p = 1; p <= e.parts(); p++) {
                    String partName = e.parts() > 1 ? e.name() + " " + p : e.name();
                    components.add(new GradeComponent("c" + index + "-" + p, partName, e.category(), partWeight,
                            minScore, mustBePositive, finalExam));
                }
            }
        }
        if (components.isEmpty() || totalWeight(components).signum() == 0) {
            return new GradingScheme(passMark, List.of(new GradeComponent("final", "Final score", "Total",
                    BigDecimal.valueOf(100), null, false, false)), false);
        }
        return new GradingScheme(passMark, List.copyOf(components), true);
    }

    private record Entry(String name, String category, int parts, BigDecimal weight, String criteria) {}

    /**
     * FLM often writes a component twice: a summary row ("Final exam (Final exam, 2 parts): 55%") followed by one row
     * per part ("Practical Exam: 25%", "Theoretical exam: 30%"). When the next {@code parts} rows are single parts
     * adding up to the summary weight, the summary row is dropped and the detailed rows are kept, so nothing is
     * counted twice and every part keeps its own name and criteria.
     */
    private static List<Entry> withoutGroupHeaders(List<Entry> entries) {
        // Only a structure that adds up to more than 100% repeats something; leave the others alone.
        BigDecimal total = entries.stream().map(Entry::weight).reduce(BigDecimal.ZERO, BigDecimal::add);
        if (total.compareTo(new BigDecimal("100.01")) <= 0) {
            return entries;
        }
        // Candidates: rows whose parts are listed right after them, or (sorted exports) right before them.
        List<Integer> candidates = new ArrayList<>();
        for (int i = 0; i < entries.size(); i++) {
            Entry e = entries.get(i);
            if (e.parts() > 1 && (detailsMatch(entries, i + 1, e) || detailsMatch(entries, i - e.parts(), e))) {
                candidates.add(i);
            }
        }
        // Two ordinary rows can add up to a third by chance, so drop the set of candidates whose weights are
        // exactly the excess over 100% (the fewest rows when several fit); if none fits, keep everything.
        BigDecimal excess = total.subtract(BigDecimal.valueOf(100));
        int n = Math.min(candidates.size(), 12);
        int best = -1;
        for (int mask = 1; mask < (1 << n); mask++) {
            BigDecimal sum = BigDecimal.ZERO;
            for (int b = 0; b < n; b++) {
                if ((mask & (1 << b)) != 0) {
                    sum = sum.add(entries.get(candidates.get(b)).weight());
                }
            }
            if (sum.subtract(excess).abs().compareTo(new BigDecimal("0.01")) <= 0
                    && (best < 0 || Integer.bitCount(mask) < Integer.bitCount(best))) {
                best = mask;
            }
        }
        if (best < 0) {
            return entries;
        }
        java.util.Set<Integer> drop = new java.util.HashSet<>();
        for (int b = 0; b < n; b++) {
            if ((best & (1 << b)) != 0) {
                drop.add(candidates.get(b));
            }
        }
        List<Entry> out = new ArrayList<>();
        for (int i = 0; i < entries.size(); i++) {
            if (!drop.contains(i)) {
                out.add(entries.get(i));
            }
        }
        return out;
    }

    /** Whether the {@code header.parts()} rows from {@code from} are single parts adding up to its weight. */
    private static boolean detailsMatch(List<Entry> entries, int from, Entry header) {
        int to = from + header.parts();
        if (from < 0 || to > entries.size()) {
            return false;
        }
        BigDecimal sum = BigDecimal.ZERO;
        for (int j = from; j < to; j++) {
            if (entries.get(j).parts() != 1) {
                return false;
            }
            sum = sum.add(entries.get(j).weight());
        }
        return sum.subtract(header.weight()).abs().compareTo(new BigDecimal("0.01")) <= 0;
    }

    static BigDecimal totalWeight(List<GradeComponent> components) {
        return components.stream().map(GradeComponent::weight).reduce(BigDecimal.ZERO, BigDecimal::add);
    }
}
