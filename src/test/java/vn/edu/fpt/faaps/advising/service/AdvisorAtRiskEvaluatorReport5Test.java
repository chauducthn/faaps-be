package vn.edu.fpt.faaps.advising.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import vn.edu.fpt.faaps.advising.service.AdvisorAtRiskQueryHelper.AdviseeRow;
import vn.edu.fpt.faaps.advising.service.AdvisorAtRiskQueryHelper.AttendanceRiskSummary;
import vn.edu.fpt.faaps.advising.service.AdvisorAtRiskQueryHelper.LastContact;
import vn.edu.fpt.faaps.advising.service.AdvisorAtRiskService.AtRiskStudent;

/**
 * Report 5 Unit Tests — BR-18: AdvisorAtRiskEvaluator (Normal, Boundary, Abnormal).
 */
class AdvisorAtRiskEvaluatorReport5Test {

    private AdvisorAtRiskQueryHelper queries;
    private AdvisorAtRiskEvaluator evaluator;

    @BeforeEach
    void setUp() {
        queries = mock(AdvisorAtRiskQueryHelper.class);
        evaluator = new AdvisorAtRiskEvaluator(queries);
        when(queries.checkAttendanceRisk(any(), any()))
                .thenReturn(new AttendanceRiskSummary(false, false, null));
        when(queries.countUnrecoveredFailedCourses(any(), any())).thenReturn(0);
        when(queries.hasUnresolvedWarning(any(), any())).thenReturn(false);
        when(queries.countGradedCourses(any())).thenReturn(5);
        when(queries.lastContact(any())).thenReturn(null);
    }

    private AdviseeRow student(String id, BigDecimal gpa, String status) {
        return new AdviseeRow(id, "SE170001", "Tran Minh Khoa", "SE", "Software Engineering",
                5, gpa, 90, status, Timestamp.from(Instant.now()));
    }

    @Test
    @DisplayName("BR-18 [Normal]: healthy student with GPA >= 5.00 and no attendance/failed risk returns null")
    void healthyStudentIsNotAtRisk() {
        AtRiskStudent result = evaluator.evaluate(student("stu-1", new BigDecimal("5.00"), "ACTIVE"));
        assertNull(result);
    }

    @Test
    @DisplayName("BR-18 [Boundary]: GPA 4.99 triggers MEDIUM LOW_GPA while GPA 3.99 triggers HIGH LOW_GPA")
    void gpaWarningAndHighRiskBoundaries() {
        AtRiskStudent med = evaluator.evaluate(student("stu-med", new BigDecimal("4.99"), "ACTIVE"));
        assertNotNull(med);
        assertEquals("MEDIUM", med.riskLevel());
        assertEquals(List.of("LOW_GPA"), med.reasons());

        AtRiskStudent high = evaluator.evaluate(student("stu-high", new BigDecimal("3.99"), "ACTIVE"));
        assertNotNull(high);
        assertEquals("HIGH", high.riskLevel());
        assertEquals(List.of("LOW_GPA"), high.reasons());
    }

    @Test
    @DisplayName("BR-18 [Boundary]: GPA 0.00 is ignored for ungraded freshmen but flagged when graded courses exist")
    void zeroGpaDependsOnGradedRecords() {
        when(queries.countGradedCourses("stu-new")).thenReturn(0);
        assertNull(evaluator.evaluate(student("stu-new", BigDecimal.ZERO, "ACTIVE")));

        when(queries.countGradedCourses("stu-graded")).thenReturn(2);
        AtRiskStudent flagged = evaluator.evaluate(student("stu-graded", BigDecimal.ZERO, "ACTIVE"));
        assertNotNull(flagged);
        assertEquals("HIGH", flagged.riskLevel());
        assertTrue(flagged.reasons().contains("LOW_GPA"));
    }

    @Test
    @DisplayName("BR-18 [Abnormal]: PROBATION or SUSPENDED academic status always escalates to HIGH risk")
    void probationOrSuspendedEscalatesToHigh() {
        AtRiskStudent prob = evaluator.evaluate(student("stu-prob", null, "PROBATION"));
        assertNotNull(prob);
        assertEquals("HIGH", prob.riskLevel());
        assertTrue(prob.reasonDetails().contains("Academic status: PROBATION"));

        AtRiskStudent susp = evaluator.evaluate(student("stu-susp", null, "SUSPENDED"));
        assertNotNull(susp);
        assertEquals("HIGH", susp.riskLevel());
    }

    @Test
    @DisplayName("BR-18 [Normal/Boundary]: attendance WARNING is MEDIUM; attendance FAIL or 2+ reasons escalates to HIGH")
    void attendanceAndCombinedReasonsEscalateRisk() {
        when(queries.checkAttendanceRisk(eq("stu-att-w"), any()))
                .thenReturn(new AttendanceRiskSummary(true, false, "SWP391: 10% absent"));
        AtRiskStudent warn = evaluator.evaluate(student("stu-att-w", new BigDecimal("7.50"), "ACTIVE"));
        assertNotNull(warn);
        assertEquals("MEDIUM", warn.riskLevel());
        assertEquals(List.of("HIGH_ABSENCE"), warn.reasons());

        when(queries.checkAttendanceRisk(eq("stu-att-f"), any()))
                .thenReturn(new AttendanceRiskSummary(true, true, "SWP391: 25% absent (FAIL)"));
        AtRiskStudent fail = evaluator.evaluate(student("stu-att-f", new BigDecimal("7.50"), "ACTIVE"));
        assertNotNull(fail);
        assertEquals("HIGH", fail.riskLevel());

        when(queries.countUnrecoveredFailedCourses(eq("stu-multi"), any())).thenReturn(1);
        when(queries.lastContact("stu-multi"))
                .thenReturn(new LastContact("CHAT", "COMPLETED", Timestamp.from(Instant.now()), 2));
        AtRiskStudent multi = evaluator.evaluate(student("stu-multi", new BigDecimal("4.80"), "ACTIVE"));
        assertNotNull(multi);
        assertEquals("HIGH", multi.riskLevel());
        assertEquals(List.of("LOW_GPA", "FAILED_COURSES"), multi.reasons());
        assertEquals(2, multi.contactCount());
    }

    @Test
    @DisplayName("BR-18 [Boundary]: riskRank orders HIGH > MEDIUM > default")
    void riskRankOrdering() {
        assertEquals(3, AdvisorAtRiskEvaluator.riskRank("HIGH"));
        assertEquals(2, AdvisorAtRiskEvaluator.riskRank("MEDIUM"));
        assertEquals(1, AdvisorAtRiskEvaluator.riskRank("LOW"));
    }
}
