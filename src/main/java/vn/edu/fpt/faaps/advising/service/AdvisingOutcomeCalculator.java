package vn.edu.fpt.faaps.advising.service;

import java.math.BigDecimal;

public final class AdvisingOutcomeCalculator {
    private final BigDecimal threshold;

    public AdvisingOutcomeCalculator(BigDecimal threshold) {
        this.threshold = threshold;
    }

    public record Snapshot(BigDecimal semesterGpa, String standing, int failedCourses, int warnings) {}

    public String classify(Snapshot current, Snapshot next) {
        if (current == null || next == null || current.semesterGpa() == null || next.semesterGpa() == null)
            return "INSUFFICIENT_DATA";
        int standingChange = rank(next.standing()) - rank(current.standing());
        BigDecimal gpaChange = next.semesterGpa().subtract(current.semesterGpa());
        if (standingChange < 0 || gpaChange.compareTo(threshold) >= 0) return "IMPROVED";
        if (standingChange > 0 || gpaChange.compareTo(threshold.negate()) <= 0) return "DECLINED";
        return "STABLE";
    }

    private int rank(String standing) {
        if (standing == null) return 0;
        return switch (standing.toUpperCase(java.util.Locale.ROOT)) {
            case "SUSPENDED" -> 2;
            case "PROBATION" -> 1;
            default -> 0;
        };
    }
}
