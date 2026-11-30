package vn.edu.fpt.faaps.appointment.controller;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import vn.edu.fpt.faaps.appointment.service.AppointmentFeedbackService;
import vn.edu.fpt.faaps.appointment.service.AppointmentFeedbackService.RatingInput;
import vn.edu.fpt.faaps.appointment.service.AppointmentFeedbackService.ReportInput;
import vn.edu.fpt.faaps.auth.model.AuthSession;

@RestController
public class AppointmentFeedbackController {
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private vn.edu.fpt.faaps.advising.service.AdminAdvisingAnalyticsService adminAnalytics;
    private final AppointmentFeedbackService feedback;
    private final JdbcTemplate jdbc;

    public AppointmentFeedbackController(AppointmentFeedbackService feedback, JdbcTemplate jdbc) {
        this.feedback = feedback;
        this.jdbc = jdbc;
    }

    @PutMapping("/api/advisor/appointments/{id}/report")
    public Map<String, Object> saveReport(@PathVariable UUID id, @RequestBody ReportInput body,
            @AuthenticationPrincipal AuthSession advisor) {
        if (body.summary() == null || body.summary().isBlank()) throw new IllegalArgumentException("summary is required");
        return feedback.saveReport(id, advisor.id(), body);
    }

    @GetMapping("/api/advisor/appointments/{id}/report")
    public Map<String, Object> advisorReport(@PathVariable UUID id, @AuthenticationPrincipal AuthSession advisor) {
        return feedback.reportForAdvisor(id, advisor.id());
    }

    @GetMapping("/api/student/appointments/{id}/report")
    public Map<String, Object> studentReport(@PathVariable UUID id, @AuthenticationPrincipal AuthSession student) {
        return feedback.reportForStudent(id, student.id());
    }

    @PostMapping("/api/advisor/appointments/{id}/rating")
    public Map<String, Object> advisorRating(@PathVariable UUID id, @RequestBody RatingInput body,
            @AuthenticationPrincipal AuthSession advisor) {
        return feedback.rate(id, advisor.id(), "ADVISOR", body);
    }

    @PostMapping("/api/student/appointments/{id}/rating")
    public Map<String, Object> studentRating(@PathVariable UUID id, @RequestBody RatingInput body,
            @AuthenticationPrincipal AuthSession student) {
        return feedback.rate(id, student.id(), "STUDENT", body);
    }

    @GetMapping("/api/advisor/appointments/{id}/ratings")
    public Map<String, Object> advisorRatings(@PathVariable UUID id, @AuthenticationPrincipal AuthSession advisor) {
        return feedback.ratings(id, advisor.id(), "ADVISOR");
    }

    @GetMapping("/api/student/appointments/{id}/ratings")
    public Map<String, Object> studentRatings(@PathVariable UUID id, @AuthenticationPrincipal AuthSession student) {
        return feedback.ratings(id, student.id(), "STUDENT");
    }

    @GetMapping("/api/advisor/appointments/{id}/report/revisions")
    public List<Map<String, Object>> revisions(@PathVariable UUID id, @AuthenticationPrincipal AuthSession advisor) {
        feedback.reportForAdvisor(id, advisor.id());
        return jdbc.query("""
                SELECT r.id,r.summary,r.outcome,r.internal_note,r.action_items_json,r.edited_by,r.edited_at
                FROM appointment_report_revisions r JOIN appointment_reports a ON a.id=r.report_id
                WHERE a.session_id=? ORDER BY r.edited_at DESC
                """, (rs, row) -> Map.of("id", rs.getString("id"), "summary", rs.getString("summary"),
                "outcome", rs.getString("outcome") == null ? "" : rs.getString("outcome"),
                "internalNote", rs.getString("internal_note") == null ? "" : rs.getString("internal_note"),
                "actionItems", rs.getString("action_items_json") == null ? "[]" : rs.getString("action_items_json"),
                "editedBy", rs.getString("edited_by"), "editedAt", rs.getTimestamp("edited_at").toString()), id.toString());
    }

    @GetMapping("/api/admin/advising-reports/sessions/{id}")
    public Map<String, Object> adminReport(@PathVariable UUID id) {
        return adminAnalytics.detail(id.toString());
    }
}
