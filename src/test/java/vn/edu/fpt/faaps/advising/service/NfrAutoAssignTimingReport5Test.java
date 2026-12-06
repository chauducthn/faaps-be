package vn.edu.fpt.faaps.advising.service;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import vn.edu.fpt.faaps.advising.service.SmartAutoAssignPlanner.AdvisorSlot;
import vn.edu.fpt.faaps.advising.service.SmartAutoAssignPlanner.Plan;
import vn.edu.fpt.faaps.advising.service.SmartAutoAssignPlanner.StudentCandidate;

/**
 * Report 5 NFR-06 Automated Performance Test:
 * Cohort auto-assign of 500 students must complete in <= 5,000 ms.
 */
class NfrAutoAssignTimingReport5Test {

    @Test
    @DisplayName("NFR-06 [Performance]: Cohort auto-assign of 500 students across 20 advisors completes in <= 5,000 ms")
    void autoAssign500StudentsCompletesUnderFiveSeconds() {
        List<AdvisorSlot> advisors = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            advisors.add(new AdvisorSlot(UUID.randomUUID(), 30, i % 5, i % 2));
        }
        List<StudentCandidate> students = new ArrayList<>();
        for (int i = 0; i < 500; i++) {
            students.add(new StudentCandidate(UUID.randomUUID(), i % 5 == 0)); // 100 at-risk, 400 regular
        }

        long startNs = System.nanoTime();
        Plan plan = SmartAutoAssignPlanner.plan(advisors, students, false);
        long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;

        System.out.println("[NFR-06] SmartAutoAssignPlanner 500 students / 20 advisors elapsed: " + elapsedMs + " ms");
        assertEquals(500, plan.assigned());
        assertEquals(0, plan.unassignedRemaining());
        assertEquals(100, plan.atRiskAssigned());
        assertFalse(plan.warning());
        assertTrue(elapsedMs <= 5_000L, "Expected <= 5000 ms, took " + elapsedMs + " ms");
    }
}
