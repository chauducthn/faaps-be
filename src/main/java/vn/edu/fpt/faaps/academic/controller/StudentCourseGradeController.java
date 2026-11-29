package vn.edu.fpt.faaps.academic.controller;

import java.math.BigDecimal;
import java.util.Map;
import java.util.UUID;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import vn.edu.fpt.faaps.academic.service.StudentCourseGradeService;
import vn.edu.fpt.faaps.academic.service.StudentCourseGradeService.GradeSheet;
import vn.edu.fpt.faaps.auth.model.AuthSession;

/** The student's own marks per course, column by column, used by the Course Learning Plan. */
@RestController
@RequestMapping("/api/student/course-grades")
public class StudentCourseGradeController {
    private final StudentCourseGradeService grades;

    public StudentCourseGradeController(StudentCourseGradeService grades) {
        this.grades = grades;
    }

    /**
     * @param term the term the course was taken in (SU2026), when it is not the attempt being studied
     * @param block the block it ran in (BLOCK_3W), when it shares a term with one of its prerequisites
     */
    public record SaveGrades(Map<String, BigDecimal> scores, String term, String block) {}

    @GetMapping("/{courseId}")
    public GradeSheet sheet(@AuthenticationPrincipal AuthSession student, @PathVariable UUID courseId) {
        return grades.sheet(student.id(), courseId);
    }

    @PutMapping("/{courseId}")
    public GradeSheet save(@AuthenticationPrincipal AuthSession student, @PathVariable UUID courseId,
            @RequestBody SaveGrades body) {
        return grades.save(student.id(), courseId, body == null ? Map.of() : body.scores(),
                body == null ? StudentCourseGradeService.RecordOptions.NONE
                        : new StudentCourseGradeService.RecordOptions(body.term(), body.block()));
    }
}
