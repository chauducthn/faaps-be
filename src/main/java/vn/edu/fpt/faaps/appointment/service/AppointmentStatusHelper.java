package vn.edu.fpt.faaps.appointment.service;

import java.util.List;
import java.util.Locale;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.server.ResponseStatusException;
import vn.edu.fpt.faaps.appointment.dto.AppointmentDtos.BookedAppointmentDto;
import vn.edu.fpt.faaps.appointment.dto.AppointmentDtos.CancelAppointmentDto;
import vn.edu.fpt.faaps.appointment.dto.AppointmentDtos.UpdateAppointmentStatusDto;
import vn.edu.fpt.faaps.appointment.repository.AppointmentReadRepository;
import vn.edu.fpt.faaps.appointment.google.GoogleMeetProvisioner;

class AppointmentStatusHelper {
    private static final Logger log = LoggerFactory.getLogger(AppointmentStatusHelper.class);
    private static final List<String> ALLOWED_STATUSES =
            List.of("ACCEPTED", "REJECTED", "CANCELLED", "COMPLETED", "NO_SHOW");

    private final JdbcTemplate jdbc;
    private final AppointmentReadRepository reads;
    private final AppointmentBookingHelper booking;
    private GoogleMeetProvisioner meetProvisioner;

    AppointmentStatusHelper(JdbcTemplate jdbc, AppointmentReadRepository reads, AppointmentBookingHelper booking) {
        this.jdbc = jdbc;
        this.reads = reads;
        this.booking = booking;
    }

    void setMeetProvisioner(GoogleMeetProvisioner meetProvisioner) { this.meetProvisioner = meetProvisioner; }

    BookedAppointmentDto updateAppointmentStatus(UUID appointmentId, UUID advisorId, UpdateAppointmentStatusDto body) {
        String meetingLinkSource = null;
        String status = body.status() == null ? "" : body.status().strip().toUpperCase(Locale.ROOT);
        if (!ALLOWED_STATUSES.contains(status)) {
            throw new IllegalArgumentException(
                    "status must be ACCEPTED, REJECTED, CANCELLED, COMPLETED, or NO_SHOW");
        }
        String consultationSummary = body.consultationSummary() != null && !body.consultationSummary().isBlank()
                ? body.consultationSummary().strip() : null;
        String reason = body.reason() != null && !body.reason().isBlank()
                ? body.reason().strip() : null;
        if (body.meetingLink() != null && !body.meetingLink().isBlank()) {
            String link = body.meetingLink().strip();
            if (!isHttpsUrl(link) || link.length() > 500) {
                throw new IllegalArgumentException("meetingLink must be an https:// URL of at most 500 characters");
            }
            body = new UpdateAppointmentStatusDto(body.status(), body.reason(), body.consultationSummary(),
                    link, body.location());
        }
        if ("ACCEPTED".equals(status)) {
            List<String> modes = jdbc.query("""
                    SELECT COALESCE(consultation_mode, 'MEET') FROM advising_sessions
                    WHERE id=? AND advisor_id=? AND status='PENDING' AND scheduled_at>NOW()
                    """, (rs, row) -> rs.getString(1), appointmentId.toString(), advisorId.toString());
            if (modes.isEmpty()) throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Appointment is no longer pending or cannot be confirmed");
            String mode = modes.get(0);
            if ("MEET".equalsIgnoreCase(mode) && (body.meetingLink() == null || body.meetingLink().isBlank())) {
                var provisioned = meetProvisioner == null ? null : meetProvisioner.provision(appointmentId, advisorId);
                if (provisioned == null) throw new ResponseStatusException(HttpStatus.CONFLICT, "MEET_LINK_REQUIRED");
                body = new UpdateAppointmentStatusDto(body.status(), body.reason(), body.consultationSummary(),
                        provisioned.meetingLink(), body.location());
                meetingLinkSource = "GOOGLE";
            }
            if ("MEET".equalsIgnoreCase(mode) && meetingLinkSource == null && body.meetingLink() != null) {
                meetingLinkSource = "MANUAL";
            }
            if ("OFFLINE".equalsIgnoreCase(mode) && (body.location() == null || body.location().isBlank())) {
                String preferred = jdbc.queryForObject("SELECT preferred_location FROM advising_sessions WHERE id = ?",
                        String.class, appointmentId.toString());
                body = new UpdateAppointmentStatusDto(body.status(), body.reason(), body.consultationSummary(),
                        body.meetingLink(), preferred);
            }
        }
        String noteOrSummary = consultationSummary != null ? consultationSummary : reason;

        if (("REJECTED".equals(status) || "CANCELLED".equals(status)) && noteOrSummary == null) {
            throw new IllegalArgumentException("Reason is required when rejecting or cancelling an appointment");
        }
        if ("COMPLETED".equals(status) && noteOrSummary == null) {
            throw new IllegalArgumentException("consultationSummary is required when completing an appointment");
        }

        int updated = applyStatusUpdate(appointmentId, advisorId, status, reason, noteOrSummary,
                body.meetingLink(), body.location(), meetingLinkSource);
        if (updated == 0) {
            boolean exists = !jdbc.queryForList(
                    "SELECT id FROM advising_sessions WHERE id = ?", appointmentId.toString()).isEmpty();
            if (!exists) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Appointment not found");
            }
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Appointment cannot transition to " + status + " or unauthorized");
        }
        if ("CANCELLED".equals(status) && meetProvisioner != null) {
            meetProvisioner.delete(appointmentId, advisorId);
        }

        BookedAppointmentDto appointment = reads.appointment(appointmentId);
        String notifTitle = "Appointment " + status;
        String notifMsg = "Your appointment has been marked as "
                + status.toLowerCase(Locale.ROOT).replace('_', ' ')
                + ". Scheduled for " + SessionText.time(appointment.startTime())
                + (appointment.consultationMode() == null ? "" : " (" + SessionText.mode(appointment.consultationMode()) + ")")
                + (appointment.meetingLink() == null || !"ACCEPTED".equals(status) ? ""
                        : ". The Join button opens 15 minutes before the start")
                + (appointment.location() == null ? "" : ". Location: " + appointment.location());
        booking.notifyAppointmentUser(appointment.studentId(), notifTitle, notifMsg, appointmentId);
        return appointment;
    }

    BookedAppointmentDto cancelAppointment(UUID appointmentId, UUID actorId, CancelAppointmentDto input) {
        BookedAppointmentDto current = reads.appointment(appointmentId);
        if (!current.studentId().equals(actorId.toString()) && !current.advisorId().equals(actorId.toString())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Unauthorized to cancel this appointment");
        }
        if (!List.of("PENDING", "ACCEPTED").contains(current.status())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Appointment cannot be cancelled in this state");
        }
        boolean byStudent = current.studentId().equals(actorId.toString());
        if (byStudent) AppointmentChangeWindow.requireStudentMayCancel(current.status(), current.startTime());

        String reason = input != null && input.reason() != null ? input.reason().strip() : "Cancelled by user";
        // Re-checked in the UPDATE so an accept landing between the read and this write still wins.
        int cancelled = jdbc.update("""
                UPDATE advising_sessions
                SET status = 'CANCELLED', summary = ?, updated_at = CURRENT_TIMESTAMP
                WHERE id = ? AND status IN ('PENDING', ?) AND scheduled_at>NOW()
                """, reason, appointmentId.toString(),
                byStudent ? AppointmentChangeWindow.STUDENT_CANCELLABLE_STATUS : "ACCEPTED");
        if (cancelled == 0) throw new ResponseStatusException(HttpStatus.CONFLICT,
                "Appointment can no longer be cancelled");
        if (meetProvisioner != null) meetProvisioner.delete(appointmentId, current.advisorId() == null
                ? UUID.fromString(current.studentId()) : UUID.fromString(current.advisorId()));

        String notifyRecipient = byStudent
                ? current.advisorId()
                : current.studentId();
        booking.notifyAppointmentUser(notifyRecipient, "Appointment Cancelled", "An appointment was cancelled: " + reason,
                appointmentId);
        return reads.appointment(appointmentId);
    }

    private int applyStatusUpdate(UUID appointmentId, UUID advisorId, String status,
            String reason, String noteOrSummary, String meetingLink, String location, String meetingLinkSource) {
        String idStr = appointmentId.toString();
        String advisorStr = advisorId.toString();
        if ("ACCEPTED".equals(status) || "REJECTED".equals(status)) {
            if ("ACCEPTED".equals(status)) {
                return jdbc.update("""
                    UPDATE advising_sessions
                    SET status = ?, summary = ?, confirmed_at = CURRENT_TIMESTAMP,
                        meeting_link = ?, meeting_link_source = COALESCE(?, meeting_link_source),
                        location = COALESCE(?, location), updated_at = CURRENT_TIMESTAMP
                    WHERE id = ? AND advisor_id = ? AND status = 'PENDING' AND scheduled_at>NOW()
                    """, status, reason != null ? reason : noteOrSummary, meetingLink,
                        meetingLinkSource, location, idStr, advisorStr);
            }
            return jdbc.update("""
                    UPDATE advising_sessions
                    SET status = ?, summary = ?, updated_at = CURRENT_TIMESTAMP
                    WHERE id = ? AND advisor_id = ? AND status = 'PENDING' AND scheduled_at>NOW()
                    """, status, reason != null ? reason : noteOrSummary, idStr, advisorStr);
        }
        if ("COMPLETED".equals(status)) {
            int updated = markCompleted(idStr, advisorStr, reason, noteOrSummary);
            if (updated == 1) saveLegacyReport(idStr, advisorStr, noteOrSummary);
            return updated;
        }
        if ("NO_SHOW".equals(status)) {
            return jdbc.update("""
                    UPDATE advising_sessions
                    SET status = 'NO_SHOW', summary = COALESCE(?, summary), updated_at = CURRENT_TIMESTAMP
                    WHERE id = ? AND advisor_id = ?
                      AND status IN ('ACCEPTED', 'AWAITING_REPORT') AND ended_at<=NOW()
                    """, noteOrSummary, idStr, advisorStr);
        }
        return jdbc.update("""
                UPDATE advising_sessions
                SET status = 'CANCELLED', summary = ?, updated_at = CURRENT_TIMESTAMP
                WHERE id = ? AND advisor_id = ?
                  AND status IN ('PENDING', 'ACCEPTED') AND scheduled_at>NOW()
                """, noteOrSummary, idStr, advisorStr);
    }

    private int markCompleted(String idStr, String advisorStr, String reason, String noteOrSummary) {
        try {
            return jdbc.update("""
                    UPDATE advising_sessions
                    SET status = 'COMPLETED',
                        consultation_summary = COALESCE(?, consultation_summary),
                        summary = COALESCE(?, summary),
                        updated_at = CURRENT_TIMESTAMP
                    WHERE id = ? AND advisor_id = ?
                      AND status IN ('ACCEPTED', 'AWAITING_REPORT', 'COMPLETED') AND ended_at<=NOW()
                    """, noteOrSummary, reason, idStr, advisorStr);
        } catch (org.springframework.jdbc.BadSqlGrammarException ex) {
            log.debug("Falling back to legacy advising_sessions completion update: {}", ex.getMessage());
            return jdbc.update("""
                    UPDATE advising_sessions
                    SET status = 'COMPLETED', summary = COALESCE(?, summary), updated_at = CURRENT_TIMESTAMP
                    WHERE id = ? AND advisor_id = ?
                      AND status IN ('ACCEPTED', 'AWAITING_REPORT', 'COMPLETED') AND ended_at<=NOW()
                    """, noteOrSummary, idStr, advisorStr);
        }
    }

    private void saveLegacyReport(String sessionId, String advisorId, String summary) {
        try {
            jdbc.update("""
                    INSERT INTO appointment_reports(id,session_id,summary,created_by)
                    VALUES(?,?,?,?) ON DUPLICATE KEY UPDATE summary=VALUES(summary),updated_at=CURRENT_TIMESTAMP
                    """, UUID.randomUUID().toString(), sessionId, summary, advisorId);
            String reportId = jdbc.queryForObject("SELECT id FROM appointment_reports WHERE session_id=?",
                    String.class, sessionId);
            jdbc.update("""
                    INSERT INTO appointment_report_revisions(id,report_id,summary,action_items_json,edited_by)
                    VALUES(?,?,?,'[]',?)
                    """, UUID.randomUUID().toString(), reportId, summary, advisorId);
            jdbc.update("UPDATE advising_sessions SET report_submitted_at=COALESCE(report_submitted_at,CURRENT_TIMESTAMP) WHERE id=?",
                    sessionId);
        } catch (org.springframework.jdbc.BadSqlGrammarException ex) {
            log.debug("Legacy appointment database has no report tables: {}", ex.getMessage());
        }
    }

    private static boolean isHttpsUrl(String value) {
        try {
            java.net.URI uri = new java.net.URI(value);
            return "https".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null && !uri.getHost().isBlank();
        } catch (java.net.URISyntaxException ex) {
            return false;
        }
    }
}
