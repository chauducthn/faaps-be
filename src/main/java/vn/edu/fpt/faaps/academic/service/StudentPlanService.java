package vn.edu.fpt.faaps.academic.service;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import vn.edu.fpt.faaps.academic.dto.StudentPlanDtos.*;
import vn.edu.fpt.faaps.notification.service.AdminNotificationPublisher;

@Service
public class StudentPlanService {
    private final JdbcTemplate jdbc;
    private final CourseLearningPlanService courseLearningPlans;
    private final StudentPlanPrerequisiteValidator prerequisiteValidator;
    private final StudyPlanSubmissionHelper submissionHelper;

    @Autowired
    public StudentPlanService(JdbcTemplate jdbc, CourseLearningPlanService courseLearningPlans,
            AdminNotificationPublisher notifications) {
        this.jdbc = jdbc;
        this.courseLearningPlans = courseLearningPlans;
        this.prerequisiteValidator = new StudentPlanPrerequisiteValidator(jdbc, new StudentElectives(jdbc)::contains);
        this.submissionHelper = new StudyPlanSubmissionHelper(jdbc, notifications);
    }

    public StudentPlanService(JdbcTemplate jdbc, CourseLearningPlanService courseLearningPlans) {
        this(jdbc, courseLearningPlans, null);
    }

    public List<Semester> semesters() {
        return jdbc.query("SELECT id, code, name, start_date, end_date FROM semesters ORDER BY start_date DESC",
                (rs, row) -> new Semester(rs.getString("id"), rs.getString("code"), rs.getString("name"),
                        rs.getDate("start_date").toLocalDate(), rs.getDate("end_date").toLocalDate()));
    }

    public List<CurriculumPlan> curriculumPlans(UUID studentId) {
        return jdbc.query("""
                SELECT id FROM study_plans WHERE student_id = ? AND is_current = TRUE
                ORDER BY created_at DESC, id DESC
                """, (rs, row) -> UUID.fromString(rs.getString(1)), studentId.toString())
                .stream().map(id -> curriculumPlan(studentId, id)).toList();
    }

    public CurriculumPlan curriculumPlan(UUID studentId, UUID planId) {
        String studentNotes = submissionHelper.readStudentNotes(planId.toString());
        PlanHeader h = jdbc.query("""
                SELECT p.id, p.semester_id, sem.code, p.version, p.status, p.plan_type, p.total_credits_planned,
                       p.previous_plan_id, p.submitted_at, p.reviewed_by_user_id, p.reviewed_at,
                       p.review_notes, p.created_at
                FROM study_plans p JOIN semesters sem ON sem.id = p.semester_id
                WHERE p.id = ? AND p.student_id = ?
                """, (rs, row) -> new PlanHeader(rs.getString("id"), rs.getString("semester_id"),
                rs.getString("code"), rs.getInt("version"), rs.getString("status"), rs.getString("plan_type"),
                rs.getInt("total_credits_planned"), rs.getString("previous_plan_id"),
                time(rs, "submitted_at"), rs.getString("reviewed_by_user_id"),
                time(rs, "reviewed_at"), rs.getString("review_notes"), studentNotes,
                rs.getTimestamp("created_at").toLocalDateTime()), planId.toString(), studentId.toString())
                .stream().findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Plan not found"));
        List<PlanCourse> courses = jdbc.query("""
                SELECT c.id, c.code, c.name, pc.planned_credits, pc.priority, pc.notes
                FROM study_plan_courses pc JOIN courses c ON c.id = pc.course_id
                WHERE pc.study_plan_id = ? ORDER BY c.code
                """, (rs, row) -> new PlanCourse(rs.getString("id"), rs.getString("code"), rs.getString("name"),
                rs.getInt("planned_credits"), rs.getString("priority"), rs.getString("notes")), planId.toString());
        List<String> issues = prerequisiteValidator.validateCourses(
                studentId, courses.stream().map(course -> course.id()).toList());
        return new CurriculumPlan(h, courses, issues);
    }

    public List<CurriculumPlan> curriculumVersions(UUID studentId, UUID planId) {
        CurriculumPlan selected = curriculumPlan(studentId, planId);
        return jdbc.query("""
                SELECT id FROM study_plans WHERE student_id = ? AND semester_id = ?
                ORDER BY version DESC, created_at DESC
                """, (rs, row) -> UUID.fromString(rs.getString(1)),
                studentId.toString(), selected.header().semesterId())
                .stream().map(id -> curriculumPlan(studentId, id)).toList();
    }

    @Transactional
    public CurriculumPlan saveCurriculum(UUID studentId, UUID semesterId, String planType, List<UUID> courseIds) {
        return saveCurriculum(studentId, semesterId, planType, courseIds, true);
    }

    private CurriculumPlan saveCurriculum(UUID studentId, UUID semesterId, String planType,
            List<UUID> courseIds, boolean strictCurriculum) {
        prerequisiteValidator.validateCourseIdsList(courseIds);
        lockStudent(studentId);
        if (jdbc.query("SELECT id FROM semesters WHERE id = ?", (rs, r) -> rs.getString(1), semesterId.toString()).isEmpty()) {
            throw new IllegalArgumentException("Semester not found");
        }
        String type = planType == null || planType.isBlank() ? "REGULAR" : planType;
        if (!Set.of("REGULAR", "MAKEUP", "ACCELERATED", "REDUCED").contains(type)) {
            throw new IllegalArgumentException("Invalid plan type");
        }
        String currId = curriculumId(studentId);
        if (strictCurriculum) prerequisiteValidator.validateCurriculumMembership(studentId, currId, courseIds);
        else prerequisiteValidator.validateCoursesExist(courseIds);
        return insertPlanVersion(studentId, semesterId, type, courseIds);
    }

    @Transactional
    public CurriculumPlan submitCurriculum(UUID studentId, UUID planId) {
        curriculumPlan(studentId, planId);
        Integer current = jdbc.queryForObject(
                "SELECT COUNT(*) FROM study_plans WHERE id = ? AND is_current = TRUE",
                Integer.class, planId.toString());
        if (current == null || current == 0) throw new IllegalArgumentException("Only the current version can be submitted");
        jdbc.update("UPDATE study_plans SET status = 'SUBMITTED', submitted_at = CURRENT_TIMESTAMP WHERE id = ?",
                planId.toString());
        CurriculumPlan submitted = curriculumPlan(studentId, planId);
        submissionHelper.notifyAssignedAdvisor(studentId, submitted.header().semesterCode(),
                submitted.courses().size(), submitted.header().totalCredits(), submitted.header().studentNotes());
        return submitted;
    }

    @Transactional
    public CurriculumPlan submitRoadmap(UUID studentId, String semesterCode, String planType,
            List<UUID> courseIds, List<RoadmapTermCourses> terms, String comment) {
        var normalized = submissionHelper.normalizeRoadmap(semesterCode, courseIds, terms);
        UUID semesterId = submissionHelper.resolveOrCreateSemester(normalized.anchorSemesterCode());
        CurriculumPlan draft = saveCurriculum(studentId, semesterId, planType, normalized.courseIds(), false);
        submissionHelper.finalizeRoadmapSubmission(draft.header().id(), normalized.courseTerms(), comment);
        CurriculumPlan submitted = curriculumPlan(studentId, UUID.fromString(draft.header().id()));
        submissionHelper.notifyAssignedAdvisor(studentId, normalized.termLabel(),
                submitted.courses().size(), submitted.header().totalCredits(), comment);
        return submitted;
    }

    public List<CoursePlan> coursePlans(UUID studentId) { return courseLearningPlans.list(studentId); }
    public CoursePlan coursePlan(UUID studentId, UUID planId) { return courseLearningPlans.get(studentId, planId); }
    public List<CoursePlan> courseVersions(UUID studentId, UUID planId) { return courseLearningPlans.versions(studentId, planId); }

    @Transactional
    public CoursePlan saveCourse(UUID studentId, UUID courseId, String goal, List<TaskInput> tasks) {
        return courseLearningPlans.save(studentId, courseId, goal, tasks);
    }

    private CurriculumPlan insertPlanVersion(UUID studentId, UUID semesterId, String type, List<UUID> courseIds) {
        List<String> previous = jdbc.query("""
                SELECT id FROM study_plans WHERE student_id = ? AND semester_id = ? AND is_current = TRUE
                ORDER BY version DESC LIMIT 1 FOR UPDATE
                """, (rs, row) -> rs.getString(1), studentId.toString(), semesterId.toString());
        Integer nextVersion = jdbc.queryForObject("""
                SELECT COALESCE(MAX(version), 0) + 1 FROM study_plans WHERE student_id = ? AND semester_id = ?
                """, Integer.class, studentId.toString(), semesterId.toString());
        Map<UUID, Integer> courseCredits = new LinkedHashMap<>();
        int credits = 0;
        for (UUID cid : courseIds) {
            int cr = jdbc.queryForObject("SELECT credits FROM courses WHERE id = ?", Integer.class, cid.toString());
            courseCredits.put(cid, cr);
            credits += cr;
        }
        String id = UUID.randomUUID().toString();
        if (!previous.isEmpty()) jdbc.update("UPDATE study_plans SET is_current = FALSE WHERE id = ?", previous.get(0));
        jdbc.update("""
                INSERT INTO study_plans(id, student_id, semester_id, version, is_current, previous_plan_id,
                                        plan_type, total_credits_planned, status)
                VALUES (?, ?, ?, ?, TRUE, ?, ?, ?, 'DRAFT')
                """, id, studentId.toString(), semesterId.toString(), nextVersion,
                previous.isEmpty() ? null : previous.get(0), type, credits);
        for (Map.Entry<UUID, Integer> entry : courseCredits.entrySet()) {
            jdbc.update("""
                    INSERT INTO study_plan_courses(id, study_plan_id, course_id, planned_credits, priority)
                    VALUES (?, ?, ?, ?, 'MEDIUM')
                    """, UUID.randomUUID().toString(), id, entry.getKey().toString(), entry.getValue());
        }
        return curriculumPlan(studentId, UUID.fromString(id));
    }

    private String curriculumId(UUID studentId) {
        return jdbc.query("SELECT curriculum_version_id FROM students WHERE user_id = ?",
                (rs, row) -> rs.getString(1), studentId.toString()).stream().filter(java.util.Objects::nonNull).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Choose your curriculum first."));
    }

    private void lockStudent(UUID studentId) {
        if (jdbc.query("SELECT user_id FROM students WHERE user_id = ? FOR UPDATE",
                (rs, row) -> rs.getString(1), studentId.toString()).isEmpty()) {
            throw new IllegalArgumentException("Your academic profile has not been assigned");
        }
    }

    private LocalDateTime time(ResultSet rs, String column) throws SQLException {
        var value = rs.getTimestamp(column);
        return value == null ? null : value.toLocalDateTime();
    }
}
