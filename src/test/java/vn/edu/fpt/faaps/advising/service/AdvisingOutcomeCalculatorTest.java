package vn.edu.fpt.faaps.advising.service;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.math.BigDecimal;
import org.junit.jupiter.api.Test;

class AdvisingOutcomeCalculatorTest {
    private final AdvisingOutcomeCalculator calculator = new AdvisingOutcomeCalculator(new BigDecimal("0.3"));

    @Test
    void classifiesGpaBoundaryAndStanding() {
        var baseline = snapshot("7.00", "GOOD");
        assertEquals("IMPROVED", calculator.classify(baseline, snapshot("7.30", "GOOD")));
        assertEquals("DECLINED", calculator.classify(baseline, snapshot("6.70", "GOOD")));
        assertEquals("STABLE", calculator.classify(baseline, snapshot("7.29", "GOOD")));
        assertEquals("DECLINED", calculator.classify(baseline, snapshot("7.20", "PROBATION")));
        assertEquals("IMPROVED", calculator.classify(snapshot("6.00", "PROBATION"), snapshot("6.10", "GOOD")));
        assertEquals("INSUFFICIENT_DATA", calculator.classify(baseline, null));
    }

    private AdvisingOutcomeCalculator.Snapshot snapshot(String gpa, String standing) {
        return new AdvisingOutcomeCalculator.Snapshot(new BigDecimal(gpa), standing, 0, 0);
    }
}
