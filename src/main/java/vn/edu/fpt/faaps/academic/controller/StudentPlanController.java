package vn.edu.fpt.faaps.academic.controller;

import vn.edu.fpt.faaps.academic.service.StudentPlanService;
import vn.edu.fpt.faaps.academic.service.CourseLearningTaskService;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import java.util.List;
import java.util.UUID;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import vn.edu.fpt.faaps.auth.model.AuthSession;
import vn.edu.fpt.faaps.academic.dto.StudentPlanDtos.*;

@RestController
@RequestMapping("/api/student")
public class StudentPlanController {
    private final StudentPlanService plans;
    private final CourseLearningTaskService tasks;

    public StudentPlanController(StudentPlanService plans, CourseLearningTaskService tasks) {
        this.plans = plans; this.tasks = tasks;
    }

    @GetMapping("/semesters")
    public List<Semester> semesters() { return plans.semesters(); }

    @GetMapping("/study-plans")
    public List<CurriculumPlan> studyPlans(@AuthenticationPrincipal AuthSession student) {
        return plans.curriculumPlans(student.id());
    }

    @PostMapping("/study-plans")
    public CurriculumPlan saveStudyPlan(@AuthenticationPrincipal AuthSession student,
            @Valid @RequestBody SaveStudyPlan request) {
        return plans.saveCurriculum(student.id(), request.semesterId(), request.planType(), request.courseIds());
    }

    @GetMapping("/study-plans/{id}")
    public CurriculumPlan studyPlan(@AuthenticationPrincipal AuthSession student,
            @PathVariable UUID id) { return plans.curriculumPlan(student.id(), id); }

    @GetMapping("/study-plans/{id}/versions")
    public List<CurriculumPlan> studyPlanVersions(@AuthenticationPrincipal AuthSession student,
            @PathVariable UUID id) { return plans.curriculumVersions(student.id(), id); }

    @GetMapping("/study-plans/{id}/validate")
    public List<String> validate(@AuthenticationPrincipal AuthSession student, @PathVariable UUID id) {
        return plans.curriculumPlan(student.id(), id).issues();
    }

    @PostMapping("/study-plans/{id}/submit")
    public CurriculumPlan submit(@AuthenticationPrincipal AuthSession student,
            @PathVariable UUID id) { return plans.submitCurriculum(student.id(), id); }

    @PostMapping("/study-plans/submit-roadmap")
    public CurriculumPlan submitRoadmap(@AuthenticationPrincipal AuthSession student,
            @Valid @RequestBody SubmitRoadmapPlan request) {
        List<RoadmapTermCourses> terms = request.terms() == null ? List.of()
                : request.terms().stream()
                        .map(t -> new RoadmapTermCourses(t.semesterCode(), t.courseIds())).toList();
        return plans.submitRoadmap(student.id(), request.semesterCode(), request.planType(),
                request.courseIds(), terms, request.comment());
    }

    @GetMapping("/course-learning-plans")
    public List<CoursePlan> coursePlans(@AuthenticationPrincipal AuthSession student) {
        return plans.coursePlans(student.id());
    }

    @PostMapping("/course-learning-plans")
    public CoursePlan saveCoursePlan(@AuthenticationPrincipal AuthSession student,
            @Valid @RequestBody SaveCoursePlan request) {
        return plans.saveCourse(student.id(), request.courseId(), request.learningGoal(), request.tasks());
    }

    @GetMapping("/course-learning-plans/{id}")
    public CoursePlan coursePlan(@AuthenticationPrincipal AuthSession student,
            @PathVariable UUID id) { return plans.coursePlan(student.id(), id); }

    @GetMapping("/course-learning-plans/{id}/versions")
    public List<CoursePlan> courseVersions(@AuthenticationPrincipal AuthSession student,
            @PathVariable UUID id) { return plans.courseVersions(student.id(), id); }

    @PatchMapping("/course-learning-plans/{planId}/tasks/{taskId}")
    public CoursePlan updateTask(@AuthenticationPrincipal AuthSession student,
            @PathVariable UUID planId, @PathVariable UUID taskId,
            @Valid @RequestBody TaskProgress request) {
        return tasks.update(student.id(), planId, taskId, request.completed());
    }

    public record SaveStudyPlan(@NotNull UUID semesterId, String planType, @NotEmpty List<UUID> courseIds) {}
    public record RoadmapTerm(@NotNull String semesterCode, @NotEmpty List<UUID> courseIds) {}
    public record SubmitRoadmapPlan(String semesterCode, String planType, List<UUID> courseIds,
            List<@Valid RoadmapTerm> terms, String comment) {}
    public record SaveCoursePlan(@NotNull UUID courseId, String learningGoal,
            @NotEmpty List<TaskInput> tasks) {}
    public record TaskProgress(boolean completed) {}
}


