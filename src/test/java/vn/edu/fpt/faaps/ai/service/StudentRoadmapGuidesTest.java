package vn.edu.fpt.faaps.ai.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import vn.edu.fpt.faaps.ai.dto.StudentAiDtos.RoadmapCourseDto;
import vn.edu.fpt.faaps.ai.dto.StudentAiDtos.RoadmapSemesterDto;
import vn.edu.fpt.faaps.ai.dto.StudentAiDtos.StudyRoadmapDto;

/** The AI planner's per-course study guides: asked with the course's grading, read back, attached to the plan. */
class StudentRoadmapGuidesTest {
    private static final StudyRoadmapDto PLAN = new StudyRoadmapDto("r", "s", "t", "sum", "now", "m", null, 1, 6,
            List.of(new RoadmapSemesterDto(1, "SP2027", "SP2027", 6, "PLANNED", List.of(
                    new RoadmapCourseDto("id-prj", "PRJ301", "Java Web", 3, "Core", true, "HIGH", "PLANNED", null,
                            List.of(), false, "tip", 7.5, 6.8),
                    new RoadmapCourseDto("id-mln", "MLN122", "Political economics", 3, "General", true, "HIGH",
                            "PLANNED", null, List.of(), false, null, null, null)), null)));

    @Test
    void thePromptCarriesEachCoursesGradingTargetAndUsualScore() {
        String prompt = StudentRoadmapAiRefiner.guidePrompt(PLAN,
                new StudentRoadmapAiRefiner.Goals("SE", "Backend developer", 7.0, 6.5, "FA2027"), Map.of(),
                Map.of("id-prj", "graded by Assignment 40%, Final exam 30% (min 4); pass mark 5"));
        assertTrue(prompt.contains("PRJ301 | Java Web | 3 | UNKNOWN | - | 7.5 | 6.8 | graded by Assignment 40%"), prompt);
        assertTrue(prompt.contains("Backend developer"));
        assertTrue(prompt.contains("MLN122 | Political economics | 3 | UNKNOWN | - | - | - | not known"));
    }

    @Test
    void guidesAreReadBackAndAttachedToTheirCourses() {
        String raw = "```json\n{\"courses\":[{\"code\":\"prj301\",\"approach\":\"Build the servlet labs yourself.\","
                + "\"focus\":[\"MVC\",\"JDBC\"],\"scorePlan\":\"8 on labs, 6.5 on FE\",\"weeklyHours\":6,"
                + "\"resources\":[{\"title\":\"Head First Servlets & JSP\",\"kind\":\"book\",\"note\":\"basics\"}]},"
                + "{\"code\":\"XYZ999\",\"approach\":\"ignored\"}]}\n```";
        var guides = StudentRoadmapAiRefiner.parseGuides(raw, PLAN);
        assertEquals(1, guides.size());
        assertEquals(List.of("MVC", "JDBC"), guides.get("id-prj").focus());
        assertEquals(6, guides.get("id-prj").weeklyHours());
        assertEquals("Head First Servlets & JSP", guides.get("id-prj").resources().get(0).title());

        var withGuides = StudentRoadmapService.withGuides(PLAN, guides);
        var courses = withGuides.semesters().get(0).courses();
        assertEquals("Build the servlet labs yourself.", courses.get(0).guide().approach());
        assertEquals(7.5, courses.get(0).targetScore(), "Scores and tips are kept");
        assertNull(courses.get(1).guide());
        assertEquals(Map.of("id-prj", guides.get("id-prj")), StudentRoadmapService.guidesOf(withGuides));
    }

    @Test
    void anAnswerWithoutGuidesIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> StudentRoadmapAiRefiner.parseGuides("{\"courses\":[]}", PLAN));
        assertThrows(IllegalArgumentException.class, () -> StudentRoadmapAiRefiner.parseGuides("{\"courses\":[{\"code\"", PLAN));
    }
}
