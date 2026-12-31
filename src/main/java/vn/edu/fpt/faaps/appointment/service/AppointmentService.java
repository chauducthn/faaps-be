package vn.edu.fpt.faaps.appointment.service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import vn.edu.fpt.faaps.appointment.dto.AppointmentDtos.AdvisorAppointmentDto;
import vn.edu.fpt.faaps.appointment.dto.AppointmentDtos.AdvisorOptionDto;
import vn.edu.fpt.faaps.appointment.dto.AppointmentDtos.AvailabilitySlotDto;
import vn.edu.fpt.faaps.appointment.dto.AppointmentDtos.AvailableSlotDto;
import vn.edu.fpt.faaps.appointment.dto.AppointmentDtos.BookAppointmentDto;
import vn.edu.fpt.faaps.appointment.dto.AppointmentDtos.BookedAppointmentDto;
import vn.edu.fpt.faaps.appointment.dto.AppointmentDtos.BulkDeleteHistoryResultDto;
import vn.edu.fpt.faaps.appointment.dto.AppointmentDtos.CancelAppointmentDto;
import vn.edu.fpt.faaps.appointment.dto.AppointmentDtos.ConfigureAvailabilityDto;
import vn.edu.fpt.faaps.appointment.dto.AppointmentDtos.RescheduleAppointmentDto;
import vn.edu.fpt.faaps.appointment.dto.AppointmentDtos.UpdateAppointmentStatusDto;
import vn.edu.fpt.faaps.appointment.repository.AppointmentReadRepository;
import vn.edu.fpt.faaps.appointment.google.GoogleMeetProvisioner;
import vn.edu.fpt.faaps.infrastructure.mail.EmailService;
import vn.edu.fpt.faaps.notification.service.AdminNotificationPublisher;

@Service
public class AppointmentService {
    private final JdbcTemplate jdbc;
    private final AppointmentReadRepository reads;
    private final AppointmentAvailabilityHelper availability;
    private final AppointmentBookingHelper booking;
    private final AppointmentStatusHelper statusHelper;
    private final AppointmentHistoryHelper historyHelper;
    private final GoogleMeetProvisioner meetProvisioner;

    public AppointmentService(JdbcTemplate jdbc) {
        this(jdbc, null, null, null, "http://localhost:5173");
    }

    @Autowired
    public AppointmentService(JdbcTemplate jdbc, AdminNotificationPublisher publisher, EmailService mailer,
            GoogleMeetProvisioner meetProvisioner,
            @Value("${faaps.frontend-url:http://localhost:5173}") String frontendUrl) {
        this.jdbc = jdbc;
        this.meetProvisioner = meetProvisioner;
        this.reads = new AppointmentReadRepository(jdbc);
        this.availability = new AppointmentAvailabilityHelper(jdbc, this.reads);
        this.booking = new AppointmentBookingHelper(jdbc, this.reads);
        this.booking.setDelivery(publisher, mailer, frontendUrl);
        this.statusHelper = new AppointmentStatusHelper(jdbc, this.reads, this.booking);
        this.statusHelper.setMeetProvisioner(meetProvisioner);
        this.historyHelper = new AppointmentHistoryHelper(jdbc);
    }

    public List<AdvisorOptionDto> listAdvisorsForStudent(UUID studentId) {
        UUID assigned = reads.assignedAdvisor(studentId);
        String assignedId = assigned == null ? "" : assigned.toString();
        Map<String, java.util.Set<String>> majorsByAdvisor = new java.util.HashMap<>();
        Map<String, java.util.Set<String>> cohortsByAdvisor = new java.util.HashMap<>();
        try {
            jdbc.query("""
                    SELECT ca.advisor_id, m.code AS major_code, cv.version AS cohort_code
                    FROM cohort_advisors ca
                    JOIN curriculum_versions cv ON cv.id = ca.cohort_id
                    LEFT JOIN majors m ON m.id = cv.major_id
                    UNION
                    SELECT saa.advisor_id, m.code AS major_code, cv.version AS cohort_code
                    FROM student_advisor_assignments saa
                    JOIN students st ON st.user_id = saa.student_id
                    LEFT JOIN majors m ON m.id = st.major_id
                    LEFT JOIN curriculum_versions cv ON cv.id = st.curriculum_version_id
                    """, rs -> {
                String advisorId = rs.getString("advisor_id");
                String major = rs.getString("major_code");
                String cohort = rs.getString("cohort_code");
                if (advisorId != null && major != null && !major.isBlank()) {
                    majorsByAdvisor.computeIfAbsent(advisorId, k -> new java.util.TreeSet<>()).add(major.strip());
                }
                if (advisorId != null && cohort != null && !cohort.isBlank()) {
                    cohortsByAdvisor.computeIfAbsent(advisorId, k -> new java.util.TreeSet<>()).add(cohort.strip());
                }
            });
        } catch (org.springframework.dao.DataAccessException ignored) {
            // Minimal test schemas may not include cohort_advisors / curriculum_versions.
        }
        return jdbc.query("""
                SELECT u.id, u.full_name, u.email
                FROM advisors a
                JOIN users u ON u.id = a.user_id
                WHERE u.status = 'ACTIVE' AND a.status = 'ACTIVE'
                ORDER BY CASE WHEN u.id = ? THEN 0 ELSE 1 END, u.full_name ASC
                """, (rs, rowNum) -> {
            String id = rs.getString("id");
            List<String> majors = List.copyOf(majorsByAdvisor.getOrDefault(id, java.util.Set.of()));
            List<String> cohorts = List.copyOf(cohortsByAdvisor.getOrDefault(id, java.util.Set.of()));
            return new AdvisorOptionDto(id, rs.getString("full_name"), rs.getString("email"),
                    id.equals(assignedId), majors, cohorts);
        }, assignedId);
    }

    public List<AvailabilitySlotDto> getAdvisorAvailability(UUID advisorId) {
        return reads.availability(advisorId);
    }

    @Transactional
    public void configureAdvisorAvailability(UUID advisorId, ConfigureAvailabilityDto body) {
        availability.configureAdvisorAvailability(advisorId, body);
    }

    public List<AvailableSlotDto> getAvailableSlots(LocalDate date, UUID requestedAdvisorId, UUID studentId) {
        return availability.getAvailableSlots(date, requestedAdvisorId, studentId);
    }

    /** Free slots of a day by advisor id; advisors without any are left out. */
    public Map<String, List<AvailableSlotDto>> getAvailableSlotsByAdvisor(LocalDate date) {
        return availability.freeSlotsByAdvisor(date, null);
    }

    @Transactional
    public BookedAppointmentDto bookAppointment(UUID studentId, BookAppointmentDto input) {
        return booking.bookAppointment(studentId, input);
    }

    @Transactional
    public BookedAppointmentDto updateAppointmentStatus(UUID appointmentId, UUID advisorId,
            UpdateAppointmentStatusDto body) {
        return statusHelper.updateAppointmentStatus(appointmentId, advisorId, body);
    }

    public List<AdvisorAppointmentDto> getAdvisorAppointments(UUID advisorId, String fromStr, String toStr) {
        return getAdvisorAppointments(advisorId, fromStr, toStr, null);
    }

    public List<AdvisorAppointmentDto> getAdvisorAppointments(UUID advisorId, String fromStr, String toStr,
            String status) {
        LocalDateTime from = fromStr != null && !fromStr.isBlank()
                ? booking.parseRangeBoundary(fromStr, false) : LocalDateTime.now().minusDays(30);
        LocalDateTime to = toStr != null && !toStr.isBlank()
                ? booking.parseRangeBoundary(toStr, true) : LocalDateTime.now().plusDays(60);
        if (to.isBefore(from)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "The 'to' date must not be before 'from'");
        }
        List<AdvisorAppointmentDto> items = reads.advisorAppointments(advisorId, from, to);
        if (status == null || status.isBlank() || "ALL".equalsIgnoreCase(status.strip())) {
            return items;
        }
        String target = status.strip().toUpperCase(Locale.ROOT);
        return items.stream().filter(a -> a.status() != null && a.status().equalsIgnoreCase(target)).toList();
    }

    public List<BookedAppointmentDto> getStudentAppointments(UUID studentId) {
        return reads.studentAppointments(studentId);
    }

    public BookedAppointmentDto getStudentAppointment(UUID appointmentId, UUID studentId) {
        BookedAppointmentDto appointment = getBookedAppointment(appointmentId);
        if (!appointment.studentId().equals(studentId.toString())) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Appointment not found");
        }
        return appointment;
    }

    public BookedAppointmentDto getAdvisorAppointment(UUID appointmentId, UUID advisorId) {
        BookedAppointmentDto appointment = getBookedAppointment(appointmentId);
        if (!appointment.advisorId().equals(advisorId.toString())) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Appointment not found");
        }
        return appointment;
    }

    @Transactional
    public BookedAppointmentDto cancelAppointment(UUID appointmentId, UUID actorId, CancelAppointmentDto input) {
        return statusHelper.cancelAppointment(appointmentId, actorId, input);
    }

    @Transactional
    public BookedAppointmentDto rescheduleAppointment(UUID appointmentId, UUID actorId,
            RescheduleAppointmentDto input) {
        BookedAppointmentDto updated = booking.rescheduleAppointment(appointmentId, actorId, input);
        if (meetProvisioner != null) meetProvisioner.delete(appointmentId, UUID.fromString(updated.advisorId()));
        jdbc.update("""
                UPDATE advising_sessions SET meeting_link=NULL,meeting_link_source=NULL,google_event_id=NULL,
                    confirmed_at=NULL,reminder_sent_at=NULL WHERE id=?
                """, appointmentId.toString());
        return reads.appointment(appointmentId);
    }

    public BookedAppointmentDto getBookedAppointment(UUID appointmentId) {
        return reads.appointment(appointmentId);
    }

    @Transactional
    public BulkDeleteHistoryResultDto hideStudentHistoryAppointments(UUID studentId, List<UUID> ids) {
        return historyHelper.hideStudentHistory(studentId, ids);
    }

    @Transactional
    public BulkDeleteHistoryResultDto hideAdvisorAppointments(UUID advisorId, List<UUID> ids) {
        return historyHelper.hideAdvisorAppointments(advisorId, ids);
    }
}
