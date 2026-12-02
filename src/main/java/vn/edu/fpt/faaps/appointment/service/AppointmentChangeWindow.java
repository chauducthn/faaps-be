package vn.edu.fpt.faaps.appointment.service;

import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/**
 * One lead time governs every student-driven change: a slot must be booked, rescheduled into, cancelled or moved
 * away from at least MIN_LEAD_MINUTES before it starts. Close to the start and during the session the booking is
 * locked for the student, so the advisor never loses a slot they are about to (or already) serve.
 */
final class AppointmentChangeWindow {
    static final long MIN_LEAD_MINUTES = 30L;

    private AppointmentChangeWindow() {}

    /** Earliest start a new or moved booking may have right now. */
    static LocalDateTime earliestBookableStart() {
        return LocalDateTime.now().plusMinutes(MIN_LEAD_MINUTES);
    }

    /** True while the student may still cancel or reschedule an appointment starting at {@code start}. */
    static boolean studentMayChange(LocalDateTime start, LocalDateTime now) {
        return start != null && now.plusMinutes(MIN_LEAD_MINUTES).isBefore(start);
    }

    /** Statuses a student may cancel from: once the advisor accepts, the booking is a commitment only they can drop. */
    static final String STUDENT_CANCELLABLE_STATUS = "PENDING";

    static void requireStudentMayCancel(String status, String startIso) {
        if (!STUDENT_CANCELLABLE_STATUS.equals(status)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Confirmed appointments can no longer be cancelled by the student");
        }
        requireStudentMayChange(startIso, "cancelled");
    }

    /** @param action past-tense verb for the message, e.g. "cancelled" or "rescheduled" */
    static void requireStudentMayChange(String startIso, String action) {
        LocalDateTime start;
        try {
            start = LocalDateTime.parse(startIso);
        } catch (DateTimeParseException | NullPointerException ex) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Appointment time is unknown", ex);
        }
        if (!studentMayChange(start, LocalDateTime.now())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Appointments can no longer be " + action
                    + " within " + MIN_LEAD_MINUTES + " minutes of the start or once the session has begun");
        }
    }
}
