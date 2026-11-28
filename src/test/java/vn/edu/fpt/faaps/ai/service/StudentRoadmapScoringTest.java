package vn.edu.fpt.faaps.ai.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import vn.edu.fpt.faaps.ai.dto.StudentAiDtos.RoadmapCourseDto;
import vn.edu.fpt.faaps.ai.dto.StudentAiDtos.RoadmapGoalCheckDto;
import vn.edu.fpt.faaps.ai.dto.StudentAiDtos.RoadmapSemesterDto;
import vn.edu.fpt.faaps.ai.dto.StudentAiDtos.StudyRoadmapDto;
import vn.edu.fpt.faaps.ai.service.StudentRoadmapScoring.Item;
import vn.edu.fpt.faaps.ai.service.StudentRoadmapScoring.TranscriptRow;

class StudentRoadmapScoringTest {

    private static TranscriptRow row(String id, String code, double score, String status, String term, String cat) {
        return new TranscriptRow(id, code, code + " name", 3, score, status, term, term, cat);
    }

    private static RoadmapCourseDto planned(String id, String code, String cat, boolean retake) {
        return new RoadmapCourseDto(id, code, code + " name", 3, cat, true, "MEDIUM", "PLANNED", "r", List.of(),
                retake, "tip");
    }

    private static StudyRoadmapDto plan(List<RoadmapCourseDto> courses, double targetGpa) {
        RoadmapSemesterDto term = new RoadmapSemesterDto(1, "SP2027", "Spring 2027", courses.size() * 3, "PLANNED",
                courses, null, "method");
        RoadmapGoalCheckDto check = new RoadmapGoalCheckDto("SP2027", null, "SP2027", null, courses.size() * 3, 18,
                6.0, targetGpa, null, 0);
        return new StudyRoadmapDto("p", "s", "t", "s", "now", "RULE_BASED", null, 1, courses.size() * 3,
                List.of(term), check, List.of(), List.of());
    }

    @Test
    void allocationMeetsTheNeededAverageAndKeepsStrongerSubjectsHigher() {
        Map<String, Double> targets = StudentRoadmapScoring.allocate(
                List.of(new Item("code", 3, 8.0), new Item("theory", 3, 6.0)), 7.5);
        double avg = (targets.get("code") + targets.get("theory")) / 2;
        assertTrue(avg >= 7.5 && avg < 7.6, "average " + avg);
        assertTrue(targets.get("code") > targets.get("theory"));
    }

    @Test
    void targetsStayBetweenPassAndTen() {
        Map<String, Double> high = StudentRoadmapScoring.allocate(
                List.of(new Item("a", 3, 9.5), new Item("b", 3, 6.0)), 9.6);
        assertEquals(10.0, high.get("a"));
        assertTrue(high.get("b") <= 10.0);
        Map<String, Double> low = StudentRoadmapScoring.allocate(List.of(new Item("a", 3, 6.0)), 3.0);
        assertEquals(5.0, low.get("a"));
    }

    @Test
    void enrichUsesTheTranscriptRetakeAndInProgressCourses() {
        List<TranscriptRow> transcript = List.of(
                row("prf", "PRF192", 8.0, "PASSED", "FA2025", "Core"),
                row("mln", "MLN111", 5.5, "PASSED", "FA2025", "General"),
                row("eci", "ECI101", 0.0, "FAILED", "SP2026", "Combo"),
                new TranscriptRow("jpd", "JPD123", "Japanese", 3, null, "IN_PROGRESS", "FA2026", "Fall 2026", "General"));
        StudyRoadmapDto scored = StudentRoadmapScoring.enrich(plan(List.of(
                planned("prm", "PRM393", "Core", false),
                planned("mlx", "MLN122", "General", false),
                planned("eci", "ECI101", "Combo", true)), 7.0), transcript, 7.0);

        // Base excludes the failed ECI101 (it is retaken): (8*3 + 5.5*3) / 6 = 6.75 over 6 credits.
        // Remaining 12 credits (JPD123 now + 3 planned) must average (7*18 - 40.5) / 12 = 7.125.
        assertEquals(7.13, scored.goalCheck().requiredAverageScore());
        RoadmapSemesterDto term = scored.semesters().get(0);
        RoadmapCourseDto prm = term.courses().get(0);
        RoadmapCourseDto mln = term.courses().get(1);
        assertTrue(prm.targetScore() > mln.targetScore(), "coding is the student's stronger area");
        assertNotNull(term.targetGpa());
        assertTrue(term.projectedCumulativeGpa() >= 7.0);

        assertEquals(2, scored.completedTerms().size());
        assertEquals("FA2026", scored.currentTerm().semesterCode());
        assertNotNull(scored.currentTerm().courses().get(0).targetScore());

        // Every finished course gets a comment for the goal.
        var fa = scored.completedTerms().get(0).courses();
        assertEquals("GOOD", fa.get(0).reviewTone());
        assertEquals("IMPROVE", fa.get(1).reviewTone());
        var eci = scored.completedTerms().get(1).courses().get(0);
        assertEquals("RETAKE", eci.reviewTone());
        assertTrue(eci.review().contains("SP2027"), eci.review());
    }

    @Test
    void withoutAGoalTheTargetIsTheUsualLevel() {
        StudyRoadmapDto scored = StudentRoadmapScoring.enrich(plan(List.of(planned("x", "PRM393", "Core", false)), 7),
                List.of(row("prf", "PRF192", 8.0, "PASSED", "FA2025", "Core")), null);
        assertEquals(8.0, scored.semesters().get(0).courses().get(0).targetScore());
        assertNull(scored.goalCheck().requiredAverageScore());
    }
}
