package vn.edu.fpt.faaps.dashboard.controller;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import vn.edu.fpt.faaps.common.dto.ApiError;

@RestController
@RequestMapping("/api/admin")
public class AdminOverviewController {
    private final JdbcTemplate jdbc;
    private final AdminAppointmentQuery appointmentQuery;

    public AdminOverviewController(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        this.appointmentQuery = new AdminAppointmentQuery(jdbc);
    }

    @GetMapping("/majors")
    public List<Major> majors() {
        return jdbc.query("SELECT id, code, name FROM majors ORDER BY name, code",
                (result, row) -> new Major(UUID.fromString(result.getString("id")),
                        result.getString("code"), result.getString("name")));
    }

    @GetMapping("/dashboard/accounts")
    public Map<String, Long> accountCounts() {
        return Map.of(
                "students", count("STUDENT"),
                "advisors", count("ADVISOR"),
                "cohorts", jdbc.queryForObject("SELECT COUNT(DISTINCT id) FROM curriculum_versions", Long.class));
    }

    @GetMapping("/dashboard/new-students")
    public List<MonthlyCount> newStudents(@RequestParam String startMonth,
            @RequestParam String endMonth, @RequestParam(required = false) UUID majorId) {
        LocalDate start;
        LocalDate end;
        try {
            start = LocalDate.parse(startMonth + "-01");
            end = LocalDate.parse(endMonth + "-01").plusMonths(1);
        } catch (RuntimeException exception) {
            throw new IllegalArgumentException("months must use yyyy-MM");
        }
        if (!start.isBefore(end) || start.plusYears(3).isBefore(end)) {
            throw new IllegalArgumentException("month range must be 1-36 months");
        }
        String majorFilter = majorId == null ? "" : " AND s.major_id = ?";
        Object[] parameters = majorId == null
                ? new Object[] {start, end}
                : new Object[] {start, end, majorId.toString()};
        return jdbc.query("""
                SELECT DATE_FORMAT(u.created_at, '%Y-%m') AS month, COUNT(*) AS student_count
                FROM users u JOIN roles r ON r.id = u.role_id
                LEFT JOIN students s ON s.user_id = u.id
                WHERE r.code = 'STUDENT' AND u.created_at >= ? AND u.created_at < ?
                """ + majorFilter + " GROUP BY DATE_FORMAT(u.created_at, '%Y-%m') ORDER BY month",
                (result, row) -> new MonthlyCount(result.getString("month"), result.getLong("student_count")),
                parameters);
    }

    public Page<Appointment> appointments(String status, String search, int page, int size) {
        return appointments(status, search, null, null, null, page, size);
    }

    @GetMapping("/appointments")
    public Page<Appointment> appointments(@RequestParam(required = false) String status,
            @RequestParam(required = false) String search,
            @RequestParam(required = false) UUID advisorId,
            @RequestParam(required = false) String fromDate,
            @RequestParam(required = false) String toDate,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        return appointmentQuery.list(status, search, advisorId, fromDate, toDate, page, size);
    }

    @GetMapping("/appointments/{id}")
    public Appointment appointment(@PathVariable UUID id) {
        return appointmentQuery.findById(id).orElseThrow(NotFound::new);
    }

    @PatchMapping("/appointments/{id}/status")
    public Appointment updateAppointmentStatus(@PathVariable UUID id, @RequestBody UpdateAppointmentStatus body) {
        if (body == null) {
            throw new IllegalArgumentException("request body is required");
        }
        String next = body.status() == null ? "" : body.status().strip().toUpperCase();
        if (!List.of("SCHEDULED", "COMPLETED", "CANCELLED", "NO_SHOW").contains(next)) {
            throw new IllegalArgumentException("status must be SCHEDULED, COMPLETED, CANCELLED, or NO_SHOW");
        }
        String note = body.note() == null || body.note().isBlank() ? null : body.note().strip();

        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT status, scheduled_at, student_id, advisor_id FROM advising_sessions WHERE id = ?", id.toString());
        if (rows.isEmpty()) {
            throw new NotFound();
        }
        Map<String, Object> row = rows.get(0);
        String current = String.valueOf(row.get("status"));
        java.sql.Timestamp scheduledAt = (java.sql.Timestamp) row.get("scheduled_at");
        boolean started = scheduledAt != null && !scheduledAt.toLocalDateTime().isAfter(LocalDateTime.now());

        List<String> open = List.of("PENDING", "ACCEPTED", "SCHEDULED", "IN_PROGRESS", "AWAITING_REPORT");
        List<String> allowedFrom = switch (next) {
            case "SCHEDULED" -> List.of("PENDING", "ACCEPTED");
            case "CANCELLED" -> open;
            default -> List.of("ACCEPTED", "SCHEDULED", "IN_PROGRESS", "AWAITING_REPORT");
        };
        if (!allowedFrom.contains(current)) {
            throw new IllegalStateException("An appointment that is " + current + " cannot be changed to " + next);
        }
        if ("CANCELLED".equals(next) && note == null) {
            throw new IllegalArgumentException("A reason is required to cancel an appointment");
        }
        if ("COMPLETED".equals(next) && note == null) {
            throw new IllegalArgumentException("A consultation summary is required to complete an appointment");
        }
        if (("COMPLETED".equals(next) || "NO_SHOW".equals(next)) && !started) {
            throw new IllegalStateException("The appointment has not started yet");
        }

        int updated = jdbc.update("""
                UPDATE advising_sessions
                SET status = ?, summary = COALESCE(?, summary), updated_at = CURRENT_TIMESTAMP
                WHERE id = ?
                """, next, note, id.toString());
        if (updated == 0) {
            throw new NotFound();
        }
        String message = "An administrator changed your appointment to " + next.replace('_', ' ').toLowerCase()
                + (note == null ? "." : ": " + note);
        for (String column : List.of("student_id", "advisor_id")) {
            jdbc.update("""
                    INSERT INTO notifications (id, recipient_user_id, notification_type, title, message, is_read)
                    VALUES (?, ?, 'APPOINTMENT', 'Appointment updated by admin', ?, FALSE)
                    """, UUID.randomUUID().toString(), String.valueOf(row.get(column)), message);
        }
        return appointmentQuery.findById(id).orElseThrow(NotFound::new);
    }

    public record UpdateAppointmentStatus(String status, String note) {}

    @GetMapping("/appointments/summary")
    public Map<String, Long> appointmentSummary() {
        return Map.of(
                "total", jdbc.queryForObject("SELECT COUNT(*) FROM advising_sessions", Long.class),
                "scheduled", statusCount("SCHEDULED") + statusCount("ACCEPTED"),
                "completed", statusCount("COMPLETED"),
                "cancelled", statusCount("CANCELLED"),
                "noShow", statusCount("NO_SHOW"));
    }

    private long count(String role) {
        return jdbc.queryForObject("""
                SELECT COUNT(*) FROM users u JOIN roles r ON r.id = u.role_id WHERE r.code = ?
                """, Long.class, role);
    }

    private long statusCount(String status) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM advising_sessions WHERE status = ?", Long.class, status);
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<ApiError> invalid(IllegalArgumentException exception) {
        return ResponseEntity.badRequest().body(ApiError.of("INVALID_REQUEST", exception.getMessage()));
    }

    @ExceptionHandler(IllegalStateException.class)
    public ResponseEntity<ApiError> conflict(IllegalStateException exception) {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(ApiError.of("CONFLICT", exception.getMessage()));
    }

    @ExceptionHandler(NotFound.class)
    public ResponseEntity<ApiError> notFound() {
        return ResponseEntity.status(HttpStatus.NOT_FOUND)
                .body(ApiError.of("APPOINTMENT_NOT_FOUND", "Appointment not found"));
    }

    public record MonthlyCount(String month, long students) {}

    public record Major(UUID id, String code, String name) {}

    public record Appointment(String id, String studentId, String studentName,
            String advisorId, String advisorName, LocalDateTime scheduledAt,
            LocalDateTime endedAt, String location, String agenda,
            String decisionNote, String consultationSummary, String status) {
        public Appointment(String id, String studentId, String studentName,
                String advisorId, String advisorName, LocalDateTime scheduledAt,
                LocalDateTime endedAt, String location, String agenda, String status) {
            this(id, studentId, studentName, advisorId, advisorName, scheduledAt, endedAt,
                    location, agenda, null, null, status);
        }
    }

    public record Page<T>(List<T> items, int page, int size, long totalElements, long totalPages) {}

    private static class NotFound extends RuntimeException {}
}
