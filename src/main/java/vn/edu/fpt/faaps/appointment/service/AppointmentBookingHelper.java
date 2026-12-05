package vn.edu.fpt.faaps.appointment.service;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.server.ResponseStatusException;
import vn.edu.fpt.faaps.appointment.dto.AppointmentDtos.BookAppointmentDto;
import vn.edu.fpt.faaps.appointment.dto.AppointmentDtos.BookedAppointmentDto;
import vn.edu.fpt.faaps.appointment.dto.AppointmentDtos.RescheduleAppointmentDto;
import vn.edu.fpt.faaps.appointment.repository.AppointmentReadRepository;
import vn.edu.fpt.faaps.infrastructure.mail.EmailService;
import vn.edu.fpt.faaps.notification.service.AdminNotificationPublisher;

class AppointmentBookingHelper {
    private final JdbcTemplate jdbc;
    private final AppointmentReadRepository reads;
    private AdminNotificationPublisher publisher;
    private EmailService mailer;
    private String frontendUrl = "http://localhost:5173";

    AppointmentBookingHelper(JdbcTemplate jdbc, AppointmentReadRepository reads) {
        this.jdbc = jdbc;
        this.reads = reads;
    }

    void setDelivery(AdminNotificationPublisher publisher, EmailService mailer, String frontendUrl) {
        this.publisher = publisher;
        this.mailer = mailer;
        this.frontendUrl = frontendUrl.replaceAll("/$", "");
    }

    /** The slot must sit inside one of the advisor's active weekly availability windows. */
    private void requireWithinAvailability(String advisorId, LocalDateTime start, LocalDateTime end) {
        int isoDay = start.getDayOfWeek().getValue();
        if (!start.toLocalDate().equals(end.toLocalDate())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "The advisor is not available at that time");
        }
        java.util.List<java.util.Map<String, Object>> windows = jdbc.queryForList("""
                SELECT start_time, end_time FROM advisor_availability
                WHERE advisor_id = ? AND is_active = TRUE AND (day_of_week = ? OR day_of_week = ?)
                """, advisorId, java.time.DayOfWeek.of(isoDay).name(), String.valueOf(isoDay));
        java.time.LocalTime from = start.toLocalTime();
        java.time.LocalTime to = end.toLocalTime();
        boolean inside = windows.stream().anyMatch(w ->
                !from.isBefore(java.time.LocalTime.parse(String.valueOf(w.get("start_time"))))
                        && !to.isAfter(java.time.LocalTime.parse(String.valueOf(w.get("end_time")))));
        if (!inside) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "The advisor is not available at that time");
        }
    }

    BookedAppointmentDto bookAppointment(UUID studentId, BookAppointmentDto input) {
        String mode = input.consultationMode() == null ? "" : input.consultationMode().strip().toUpperCase();
        if (!java.util.Set.of("CHAT", "MEET", "OFFLINE").contains(mode)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "consultationMode must be CHAT, MEET, or OFFLINE");
        }
        String location = input.preferredLocation() == null ? null : input.preferredLocation().strip();
        if ("OFFLINE".equals(mode) && (location == null || location.isBlank())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "preferredLocation is required for OFFLINE appointments");
        }
        UUID advisorId = input.advisorId() != null ? input.advisorId() : reads.assignedAdvisor(studentId);
        if (advisorId == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "No advisor assigned. Please specify an advisor.");
        }

        LocalDateTime start = parseDateTime(input.startTime());
        LocalDateTime end = (input.endTime() != null && !input.endTime().isBlank())
                ? parseDateTime(input.endTime())
                : start.plusMinutes(30);
        long durationMinutes = java.time.Duration.between(start, end).toMinutes();
        if (durationMinutes < 15 || durationMinutes > 120) {
            throw new IllegalArgumentException("You can book at most 4 contiguous slots (120 minutes) per appointment");
        }
        if (start.isBefore(AppointmentChangeWindow.earliestBookableStart())) {
            throw new IllegalArgumentException("Appointments must be booked at least 30 minutes in advance");
        }

        // Temporarily disabled for testing: allow students to book multiple appointments per day.
        /*
        LocalDateTime dayStart = start.toLocalDate().atStartOfDay();
        LocalDateTime dayEnd = dayStart.plusDays(1);
        Integer sameDayCount = jdbc.queryForObject("""
                SELECT COUNT(*) FROM advising_sessions
                WHERE student_id = ?
                  AND status IN ('PENDING', 'ACCEPTED', 'SCHEDULED', 'IN_PROGRESS', 'AWAITING_REPORT', 'COMPLETED')
                  AND scheduled_at >= ? AND scheduled_at < ?
                """, Integer.class, studentId.toString(), Timestamp.valueOf(dayStart), Timestamp.valueOf(dayEnd));
        if (sameDayCount != null && sameDayCount > 0) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "You can only book 1 appointment per day");
        }
        */

        requireWithinAvailability(advisorId.toString(), start, end);

        Integer conflict = jdbc.queryForObject("""
                SELECT COUNT(*) FROM advising_sessions
                WHERE (advisor_id = ? OR student_id = ?)
                  AND status IN ('PENDING', 'ACCEPTED', 'SCHEDULED', 'IN_PROGRESS')
                  AND scheduled_at < ? AND (ended_at > ? OR (ended_at IS NULL AND scheduled_at > ?))
                """, Integer.class, advisorId.toString(), studentId.toString(),
                Timestamp.valueOf(end), Timestamp.valueOf(start), Timestamp.valueOf(start.minusMinutes(30)));
        if (conflict != null && conflict > 0) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Slot is no longer available");
        }

        String sessionId = UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO advising_sessions (id, student_id, advisor_id, session_type, consultation_mode,
                                               preferred_location, scheduled_at, ended_at, duration_minutes, status,
                                               agenda, summary, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 'PENDING', ?, NULL, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)
                """, sessionId, studentId.toString(), advisorId.toString(),
                "OFFLINE".equals(mode) ? "SCHEDULED" : "VIRTUAL", mode, location,
                Timestamp.valueOf(start), Timestamp.valueOf(end), (int) durationMinutes, input.reason().strip());
        if (input.advisingRequestId() != null) {
            linkAdvisingRequest(sessionId, studentId, input.advisingRequestId());
        }

        notifyAppointmentUser(advisorId.toString(), "New Appointment Request",
                "A student booked a " + durationMinutes + "-minute appointment.", UUID.fromString(sessionId));
        return reads.appointment(UUID.fromString(sessionId));
    }

    BookedAppointmentDto rescheduleAppointment(UUID appointmentId, UUID actorId, RescheduleAppointmentDto input) {
        BookedAppointmentDto current = reads.appointment(appointmentId);
        if (!current.studentId().equals(actorId.toString()) && !current.advisorId().equals(actorId.toString())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Unauthorized to reschedule this appointment");
        }
        if (!"PENDING".equals(current.status()) && !"ACCEPTED".equals(current.status())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Cannot reschedule a closed appointment");
        }
        if (current.studentId().equals(actorId.toString())) {
            if (!AppointmentChangeWindow.STUDENT_CANCELLABLE_STATUS.equals(current.status())) {
                throw new ResponseStatusException(HttpStatus.CONFLICT,
                        "Confirmed appointments can no longer be rescheduled by the student");
            }
            AppointmentChangeWindow.requireStudentMayChange(current.startTime(), "rescheduled");
        }
        LocalDateTime newStart = parseDateTime(input.startTime());
        LocalDateTime newEnd = (input.endTime() != null && !input.endTime().isBlank())
                ? parseDateTime(input.endTime())
                : newStart.plusMinutes(30);
        long durationMinutes = java.time.Duration.between(newStart, newEnd).toMinutes();
        if (durationMinutes < 15 || durationMinutes > 120) {
            throw new IllegalArgumentException("You can book at most 4 contiguous slots (120 minutes) per appointment");
        }
        if (newStart.isBefore(AppointmentChangeWindow.earliestBookableStart())) {
            throw new IllegalArgumentException("Appointments must be rescheduled at least 30 minutes in advance");
        }

        requireWithinAvailability(current.advisorId(), newStart, newEnd);

        Integer conflict = jdbc.queryForObject("""
                SELECT COUNT(*) FROM advising_sessions
                WHERE (advisor_id = ? OR student_id = ?)
                  AND id <> ?
                  AND status IN ('PENDING', 'ACCEPTED', 'SCHEDULED', 'IN_PROGRESS')
                  AND scheduled_at < ? AND (ended_at > ? OR (ended_at IS NULL AND scheduled_at > ?))
                """, Integer.class, current.advisorId(), current.studentId(), appointmentId.toString(),
                Timestamp.valueOf(newEnd), Timestamp.valueOf(newStart),
                Timestamp.valueOf(newStart.minusMinutes(30)));
        if (conflict != null && conflict > 0) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Target slot is not available");
        }

        String reason = input.reason() != null ? input.reason().strip() : current.reason();
        jdbc.update("""
                UPDATE advising_sessions
                SET scheduled_at = ?, ended_at = ?, duration_minutes = ?, agenda = ?, status = 'PENDING', updated_at = CURRENT_TIMESTAMP
                WHERE id = ?
                """, Timestamp.valueOf(newStart), Timestamp.valueOf(newEnd), (int) durationMinutes, reason, appointmentId.toString());

        String notifyRecipient = current.studentId().equals(actorId.toString())
                ? current.advisorId()
                : current.studentId();
        notifyAppointmentUser(notifyRecipient, "Appointment Rescheduled",
                "An appointment was rescheduled to " + newStart, appointmentId);
        return reads.appointment(appointmentId);
    }

    void notifyUser(String recipientUserId, String title, String message) {
        notifyAppointmentUser(recipientUserId, title, message, null);
    }

    void notifyAppointmentUser(String recipientUserId, String title, String message, UUID appointmentId) {
        boolean advisor = !jdbc.queryForList("SELECT 1 FROM advisors WHERE user_id=?", recipientUserId).isEmpty();
        String actionUrl = appointmentId == null ? null : frontendUrl + (advisor
                ? "/advisor/advising-requests?appointment=" : "/student/appointments?appointment=") + appointmentId;
        jdbc.update("""
                INSERT INTO notifications (id, recipient_user_id, notification_type, title, message, action_url, is_read)
                VALUES (?, ?, 'APPOINTMENT', ?, ?, ?, FALSE)
                """, UUID.randomUUID().toString(), recipientUserId, title, message, actionUrl);
        if (publisher != null) {
            var event = java.util.Map.of("type", "APPOINTMENT", "title", title, "message", message,
                    "actionUrl", actionUrl == null ? "" : actionUrl);
            if (advisor) publisher.notifyAdvisor(recipientUserId, event);
            else publisher.notifyStudent(recipientUserId, event);
        }
        if (mailer != null) {
            String email = jdbc.queryForList("SELECT email FROM users WHERE id=?", String.class, recipientUserId)
                    .stream().findFirst().orElse(null);
            String link = actionUrl == null ? frontendUrl : actionUrl;
            mailer.sendHtmlEmail(email, "[FAAPS] " + title,
                    "<div style=\"font-family:Arial,sans-serif\"><h2>Academic advising</h2><p>" + escapeHtml(message)
                            + "</p><p><a href=\"" + escapeHtml(link) + "\">Open appointment</a></p></div>");
        }
    }

    private String escapeHtml(String value) {
        return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&#39;");
    }

    LocalDateTime parseRangeBoundary(String value, boolean endOfDay) {
        if (value.length() == 10) {
            LocalDate date = LocalDate.parse(value);
            return endOfDay ? date.plusDays(1).atStartOfDay().minusNanos(1) : date.atStartOfDay();
        }
        return parseDateTime(value);
    }

    private LocalDateTime parseDateTime(String str) {
        if (str.endsWith("Z")) {
            return Instant.parse(str).atZone(ZoneId.systemDefault()).toLocalDateTime();
        }
        if (str.contains("+") || (str.lastIndexOf('-') > 10)) {
            return OffsetDateTime.parse(str).toLocalDateTime();
        }
        return LocalDateTime.parse(str);
    }

    /** Links the appointment to one of the student's own advising requests; another student's is rejected. */
    private void linkAdvisingRequest(String sessionId, UUID studentId, UUID requestId) {
        Integer owned = jdbc.queryForObject("SELECT COUNT(*) FROM advising_requests WHERE id = ? AND student_id = ?",
                Integer.class, requestId.toString(), studentId.toString());
        if (owned == null || owned == 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Advising request not found");
        }
        jdbc.update("UPDATE advising_sessions SET advising_request_id = ? WHERE id = ?", requestId.toString(), sessionId);
    }
}
