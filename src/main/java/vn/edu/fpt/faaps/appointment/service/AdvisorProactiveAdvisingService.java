package vn.edu.fpt.faaps.appointment.service;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import vn.edu.fpt.faaps.appointment.google.GoogleMeetProvisioner;
import vn.edu.fpt.faaps.infrastructure.mail.EmailService;

@Service
public class AdvisorProactiveAdvisingService {
    private static final Set<String> BOOKING_TYPES = Set.of("SCHEDULED", "VIRTUAL", "WALK_IN");
    private static final long DEFAULT_DURATION_MINUTES = 30L;

    private final JdbcTemplate jdbc;
    private final EmailService emailService;
    private final GoogleMeetProvisioner meetProvisioner;

    @Autowired
    public AdvisorProactiveAdvisingService(JdbcTemplate jdbc, EmailService emailService,
            GoogleMeetProvisioner meetProvisioner) {
        this.jdbc = jdbc;
        this.emailService = emailService;
        this.meetProvisioner = meetProvisioner;
    }

    public AdvisorProactiveAdvisingService(JdbcTemplate jdbc, EmailService emailService) {
        this(jdbc, emailService, null);
    }

    @Transactional
    public ProactiveSessionResult createProactiveAppointment(UUID advisorId, ProactiveAppointmentRequest request) {
        UserContact student = requireStudent(request.studentId());
        String advisorName = advisorName(advisorId);
        String type = normalizeBookingType(request.sessionType());
        LocalDateTime scheduledAt = parseScheduledAt(request.scheduledAt());
        LocalDateTime endedAt = resolveEndedAt(scheduledAt, request.endTime());
        String sessionId = UUID.randomUUID().toString();
        String agenda = request.agenda().strip();
        String location = trimOrNull(request.location());
        String meetingLink = trimOrNull(request.meetingLink());
        String mode = normalizeConsultationMode(request.consultationMode(), type);

        insertProactiveSession(sessionId, student.id(), advisorId.toString(), type, mode,
                scheduledAt, endedAt, location, meetingLink, agenda);

        if ("MEET".equals(mode) && meetingLink == null && meetProvisioner != null) {
            var provisioned = meetProvisioner.tryProvision(UUID.fromString(sessionId), advisorId);
            if (provisioned != null) meetingLink = provisioned.meetingLink();
        }

        notifyStudent(student.id(),
                "New Advising Appointment Scheduled",
                advisorName + " scheduled an advising session (" + SessionText.mode(mode) + ") on "
                        + SessionText.time(scheduledAt) + ": " + agenda,
                "/student/appointments");

        String details = "Session type: " + SessionText.mode(mode) + "\nScheduled time: " + SessionText.time(scheduledAt)
                + (location != null ? "\nLocation: " + location : "")
                + (meetingLink != null ? "\nGoogle Meet: open the appointment in FAAPS. The Join button opens 15 minutes before the start." : "")
                + "\nAgenda: " + agenda;
        emailService.sendAdvisingMessage(student.email(), student.fullName(), advisorName, "Advising Appointment Scheduled", details);

        return new ProactiveSessionResult(sessionId, student.id(), type, "SCHEDULED", scheduledAt, meetingLink);
    }

    private void insertProactiveSession(String sessionId, String studentId, String advisorId, String type, String mode,
            LocalDateTime scheduledAt, LocalDateTime endedAt, String location, String meetingLink, String agenda) {
        String source = "VIRTUAL".equals(type) && meetingLink != null ? "MANUAL" : null;
        jdbc.update("""
                INSERT INTO advising_sessions
                (id, student_id, advisor_id, session_type, consultation_mode, scheduled_at, ended_at,
                 location, meeting_link, meeting_link_source, agenda, status)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'SCHEDULED')
                """,
                sessionId, studentId, advisorId, type, mode,
                Timestamp.valueOf(scheduledAt), Timestamp.valueOf(endedAt),
                location, meetingLink, source, agenda);
    }

    @Transactional
    public ProactiveSessionResult sendEmailAdvising(UUID advisorId, EmailAdvisingRequest request) {
        UserContact student = requireStudent(request.studentId());
        String advisorName = advisorName(advisorId);
        String sessionId = UUID.randomUUID().toString();
        LocalDateTime now = LocalDateTime.now();
        String subject = request.subject().strip();
        String body = request.message().strip();

        // The message is its own record. Without report_submitted_at the web app would treat
        // the email as a finished meeting and lock the advisor out until a report is filed.
        jdbc.update("""
                INSERT INTO advising_sessions
                (id, student_id, advisor_id, session_type, scheduled_at, started_at, ended_at, report_submitted_at,
                 agenda, summary, status)
                VALUES (?, ?, ?, 'EMAIL', ?, ?, ?, ?, ?, ?, 'COMPLETED')
                """, sessionId, student.id(), advisorId.toString(), Timestamp.valueOf(now),
                Timestamp.valueOf(now), Timestamp.valueOf(now), Timestamp.valueOf(now), subject, body);

        notifyStudent(student.id(), "Advising Email Sent: " + subject,
                advisorName + " sent you academic advising guidance via email.", "/student/appointments");

        emailService.sendAdvisingMessage(student.email(), student.fullName(), advisorName, subject, body);
        return new ProactiveSessionResult(sessionId, student.id(), "EMAIL", "COMPLETED", now, null);
    }

    private UserContact requireStudent(UUID studentId) {
        if (studentId == null) throw new IllegalArgumentException("studentId is required");
        List<UserContact> rows = jdbc.query("""
                SELECT u.id, u.full_name, u.email
                FROM users u JOIN students s ON s.user_id = u.id
                WHERE u.id = ?
                """, (rs, row) -> new UserContact(rs.getString("id"), rs.getString("full_name"), rs.getString("email")),
                studentId.toString());
        if (rows.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Student not found");
        return rows.get(0);
    }

    private String advisorName(UUID advisorId) {
        List<String> rows = jdbc.query(
                "SELECT full_name FROM users WHERE id = ?", (rs, row) -> rs.getString(1), advisorId.toString());
        return rows.isEmpty() ? "Academic Advisor" : rows.get(0);
    }

    private void notifyStudent(String studentId, String title, String message, String actionUrl) {
        jdbc.update("""
                INSERT INTO notifications
                (id, recipient_user_id, notification_type, title, message, action_url, related_student_id)
                VALUES (?, ?, 'REMINDER', ?, ?, ?, ?)
                """, UUID.randomUUID().toString(), studentId, title, message, actionUrl, studentId);
    }

    private static String normalizeBookingType(String raw) {
        String type = raw == null || raw.isBlank() ? "VIRTUAL" : raw.strip().toUpperCase(Locale.ROOT);
        if (!BOOKING_TYPES.contains(type)) {
            throw new IllegalArgumentException("sessionType must be SCHEDULED, VIRTUAL, or WALK_IN");
        }
        return type;
    }

    private static LocalDateTime parseScheduledAt(String raw) {
        if (raw == null || raw.isBlank()) throw new IllegalArgumentException("scheduledAt is required");
        try {
            return LocalDateTime.parse(raw.strip().replace(" ", "T"));
        } catch (RuntimeException ex) {
            throw new IllegalArgumentException("scheduledAt must be a valid ISO date-time", ex);
        }
    }

    private static LocalDateTime resolveEndedAt(LocalDateTime scheduledAt, String rawEndTime) {
        if (rawEndTime == null || rawEndTime.isBlank()) {
            return scheduledAt.plusMinutes(DEFAULT_DURATION_MINUTES);
        }
        LocalDateTime parsed = parseScheduledAt(rawEndTime);
        return parsed.isAfter(scheduledAt) ? parsed : scheduledAt.plusMinutes(DEFAULT_DURATION_MINUTES);
    }

    private static String normalizeConsultationMode(String rawMode, String type) {
        if (rawMode != null && !rawMode.isBlank()) {
            String upper = rawMode.strip().toUpperCase(Locale.ROOT);
            if ("CHAT".equals(upper) || "MEET".equals(upper) || "OFFLINE".equals(upper)) {
                return upper;
            }
        }
        return "VIRTUAL".equals(type) ? "MEET" : "OFFLINE";
    }

    private static String trimOrNull(String value) {
        return value == null || value.isBlank() ? null : value.strip();
    }

    private record UserContact(String id, String fullName, String email) {}

    public record ProactiveAppointmentRequest(UUID studentId, String sessionType, String scheduledAt,
            String endTime, String consultationMode, String location, String meetingLink, String agenda) {
        public ProactiveAppointmentRequest(UUID studentId, String sessionType, String scheduledAt,
                String location, String meetingLink, String agenda) {
            this(studentId, sessionType, scheduledAt, null, null, location, meetingLink, agenda);
        }
    }

    public record EmailAdvisingRequest(UUID studentId, String subject, String message) {}

    public record ProactiveSessionResult(String sessionId, String studentId, String sessionType,
            String status, LocalDateTime scheduledAt, String meetingLink) {}
}
