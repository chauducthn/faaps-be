package vn.edu.fpt.faaps.academic.service;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reads the free-text "Prerequisites" cell of a course import (FLM exports and hand-made sheets).
 *
 * <p>The cell is written by people, so it comes in many shapes: {@code ECI101},
 * {@code ECI101 (Introduction to Electronic Components and Circuits)}, {@code PRO192 or PRF192, MAE101},
 * {@code CSD201/CSD202}, {@code Đạt ECI101 hoặc IOT102}, {@code None}. Only splitting on commas and matching the
 * whole piece against a course code (what the import did before) silently drops most of them.
 *
 * <p>The result is a list of groups: every group is required, and the codes inside one group are alternatives
 * (any one of them satisfies it). That is exactly how {@code course_prerequisites.group_no} is read by the
 * planner. Codes that match no course are returned separately so the preview can say so.
 */
final class PrerequisiteTextParser {

    /** A course code: 2-4 letters, 3 digits, an optional delivery suffix ({@code SWE201c}, {@code IOT102t}). */
    private static final Pattern CODE = Pattern.compile("(?<![\\p{L}\\p{N}])(\\p{L}{2,4}\\d{3}[a-zA-Z]{0,2})(?![\\p{L}\\p{N}])");
    /** A cell that says "no prerequisite". */
    private static final Pattern NONE = Pattern.compile(
            "^(none|n/?a|no|nil|null|-+|—|0|không|khong|không có|khong co)\\.?$", Pattern.CASE_INSENSITIVE);
    /** Separators between required groups. */
    private static final Pattern AND = Pattern.compile(
            "[,;\\n\\r+&]|\\band\\b|\\bvà\\b", Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CHARACTER_CLASS);
    /** Separators between alternatives inside one group. */
    private static final Pattern OR = Pattern.compile(
            "/|\\||\\bor\\b|\\bhoặc\\b|\\bhoac\\b", Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CHARACTER_CLASS);
    /** A bracketed note without any course code, such as a course name. */
    private static final Pattern NOTE = Pattern.compile("\\(([^()]*)\\)");

    private PrerequisiteTextParser() {}

    /**
     * @param groups required groups of alternative course codes, as the catalog spells them
     * @param unknownCodes codes written in the cell that match no course
     * @param noCodeText true when the cell has text but no course code at all (worth a look in the preview)
     */
    record Parsed(List<List<String>> groups, List<String> unknownCodes, boolean noCodeText) {
        boolean isEmpty() {
            return groups.isEmpty();
        }

        /** {@code PRO192 or PRF192; MAE101}: how the import understood the cell. */
        String summary() {
            List<String> parts = new ArrayList<>();
            for (List<String> group : groups) {
                parts.add(String.join(" or ", group));
            }
            return String.join("; ", parts);
        }
    }

    /**
     * @param raw the cell text
     * @param resolve maps an upper-case code to the catalog's code, or {@code null} when no course matches
     */
    static Parsed parse(String raw, Function<String, String> resolve) {
        if (raw == null || raw.isBlank() || NONE.matcher(raw.strip()).matches()) {
            return new Parsed(List.of(), List.of(), false);
        }
        // Drop bracketed notes that hold no code (usually the course name, which may contain "and" / "or").
        String text = NOTE.matcher(raw).replaceAll(m -> CODE.matcher(m.group(1)).find() ? " " + m.group(1) + " " : " ");

        List<List<String>> groups = new ArrayList<>();
        Set<String> unknown = new LinkedHashSet<>();
        boolean anyCode = false;
        for (String andPart : AND.split(text)) {
            String[] alternatives = OR.split(andPart);
            if (alternatives.length > 1) {
                // "A or B": one group holding every code written on either side.
                Set<String> group = new LinkedHashSet<>();
                for (String alt : alternatives) {
                    anyCode |= collect(alt, resolve, group, unknown);
                }
                if (!group.isEmpty()) groups.add(new ArrayList<>(group));
            } else {
                // No "or": each code written here is required on its own.
                Set<String> codes = new LinkedHashSet<>();
                anyCode |= collect(andPart, resolve, codes, unknown);
                for (String code : codes) groups.add(List.of(code));
            }
        }
        return new Parsed(dedupe(groups), new ArrayList<>(unknown), !anyCode);
    }

    private static boolean collect(String text, Function<String, String> resolve, Set<String> into, Set<String> unknown) {
        boolean found = false;
        Matcher m = CODE.matcher(text);
        while (m.find()) {
            found = true;
            String written = m.group(1).toUpperCase(Locale.ROOT);
            String code = resolve.apply(written);
            if (code == null) unknown.add(m.group(1));
            else into.add(code);
        }
        return found;
    }

    /** A code required on its own makes any group that also offers it as an alternative redundant. */
    private static List<List<String>> dedupe(List<List<String>> groups) {
        Set<String> required = new LinkedHashSet<>();
        for (List<String> g : groups) {
            if (g.size() == 1) required.add(g.get(0));
        }
        List<List<String>> out = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (List<String> g : groups) {
            if (g.size() > 1 && g.stream().anyMatch(required::contains)) continue;
            if (seen.add(String.join("|", g))) out.add(g);
        }
        return out;
    }
}
