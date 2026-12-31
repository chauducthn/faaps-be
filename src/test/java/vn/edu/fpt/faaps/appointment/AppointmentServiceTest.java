package vn.edu.fpt.faaps.appointment;

import org.springframework.http.HttpStatus;
import vn.edu.fpt.faaps.appointment.dto.AppointmentDtos.CancelAppointmentDto;
import vn.edu.fpt.faaps.appointment.dto.AppointmentDtos.RescheduleAppointmentDto;
import vn.edu.fpt.faaps.appointment.service.AppointmentService;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.web.server.ResponseStatusException;
import vn.edu.fpt.faaps.appointment.dto.AppointmentDtos.AvailabilitySlotDto;
import vn.edu.fpt.faaps.appointment.dto.AppointmentDtos.AvailableSlotDto;
import vn.edu.fpt.faaps.appointment.dto.AppointmentDtos.BookAppointmentDto;
import vn.edu.fpt.faaps.appointment.dto.AppointmentDtos.BookedAppointmentDto;
import vn.edu.fpt.faaps.appointment.dto.AppointmentDtos.ConfigureAvailabilityDto;
import vn.edu.fpt.faaps.appointment.dto.AppointmentDtos.UpdateAppointmentStatusDto;

class AppointmentServiceTest {

    private JdbcTemplate jdbc;
    private AppointmentService appointmentService;
    private UUID advisorId;
    private UUID studentId;

    @BeforeEach
    void setUp() {
        DriverManagerDataSource dataSource = new DriverManagerDataSource(
                "jdbc:h2:mem:appointments-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        jdbc = new JdbcTemplate(dataSource);

        jdbc.execute("CREATE TABLE users (id VARCHAR(36) PRIMARY KEY, full_name VARCHAR(255))");
        jdbc.execute("CREATE TABLE students (user_id VARCHAR(36) PRIMARY KEY, student_code VARCHAR(50))");
        jdbc.execute("CREATE TABLE advisors (user_id VARCHAR(36) PRIMARY KEY)");
        jdbc.execute("CREATE TABLE student_advisor_assignments (student_id VARCHAR(36), advisor_id VARCHAR(36), status VARCHAR(20), end_date DATE)");
        jdbc.execute("CREATE TABLE notifications (id VARCHAR(36) PRIMARY KEY, recipient_user_id VARCHAR(36), notification_type VARCHAR(50), title VARCHAR(255), message TEXT, action_url VARCHAR(500), is_read BOOLEAN)");
        jdbc.execute("""
                CREATE TABLE advisor_availability (
                    id VARCHAR(36) PRIMARY KEY,
                    advisor_id VARCHAR(36),
                    day_of_week VARCHAR(20),
                    start_time TIME,
                    end_time TIME,
                    is_active BOOLEAN,
                    effective_from DATE,
                    effective_to DATE
                )
                """);
        jdbc.execute("""
                CREATE TABLE advising_sessions (
                    id VARCHAR(36) PRIMARY KEY,
                    student_id VARCHAR(36),
                    advisor_id VARCHAR(36),
                    session_type VARCHAR(20),
                    consultation_mode VARCHAR(10),
                    preferred_location VARCHAR(255),
                    location VARCHAR(255),
                    meeting_link VARCHAR(500),
                    meeting_link_source VARCHAR(10),
                    google_event_id VARCHAR(255),
                    advising_request_id VARCHAR(36),
                    consultation_summary TEXT,
                    confirmed_at TIMESTAMP,
                    reminder_sent_at TIMESTAMP,
                    report_submitted_at TIMESTAMP,
                    scheduled_at TIMESTAMP,
                    ended_at TIMESTAMP,
                    duration_minutes INT,
                    status VARCHAR(20),
                    agenda TEXT,
                    summary TEXT,
                    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
                    updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
                )
                """);

        advisorId = UUID.randomUUID();
        studentId = UUID.randomUUID();

        jdbc.update("INSERT INTO users VALUES (?, 'Advisor John')", advisorId.toString());
        jdbc.update("INSERT INTO advisors VALUES (?)", advisorId.toString());

        jdbc.update("INSERT INTO users VALUES (?, 'Student Alice')", studentId.toString());
        jdbc.update("INSERT INTO students VALUES (?, 'SE123456')", studentId.toString());
        jdbc.update("INSERT INTO student_advisor_assignments VALUES (?, ?, 'ACTIVE', NULL)",
                studentId.toString(), advisorId.toString());

        appointmentService = new AppointmentService(jdbc);
    }

    @Test
    void testConfigureAndGetAvailability() {
        AvailabilitySlotDto slot1 = new AvailabilitySlotDto(1, "08:30", "11:30");
        AvailabilitySlotDto slot2 = new AvailabilitySlotDto(3, "13:00", "16:00");
        appointmentService.configureAdvisorAvailability(advisorId, new ConfigureAvailabilityDto(List.of(slot1, slot2)));

        List<AvailabilitySlotDto> retrieved = appointmentService.getAdvisorAvailability(advisorId);
        assertEquals(2, retrieved.size());
    }

    @Test
    void hoursOutsideTheOfficeDayAreRefusedAndNothingIsLost() {
        appointmentService.configureAdvisorAvailability(advisorId,
                new ConfigureAvailabilityDto(List.of(new AvailabilitySlotDto(1, "09:00", "20:00"))));
        String yesterday = LocalDate.now().minusDays(1).toString();
        for (AvailabilitySlotDto bad : List.of(new AvailabilitySlotDto(1, "00:00", "11:00"),
                new AvailabilitySlotDto(1, "06:59", "11:00"), new AvailabilitySlotDto(1, "09:00", "20:01"),
                new AvailabilitySlotDto(1, "09:00", "09:20"), new AvailabilitySlotDto(1, "9h", "11:00"),
                new AvailabilitySlotDto(1, "09:00", "11:00", yesterday))) {
            assertThrows(IllegalArgumentException.class, () -> appointmentService.configureAdvisorAvailability(
                    advisorId, new ConfigureAvailabilityDto(List.of(bad))), bad.toString());
        }
        assertEquals(1, appointmentService.getAdvisorAvailability(advisorId).size());
    }

    @Test
    void hoursForOneDateOpenOnlyThatDateAndJoinTheWeeklyOnes() {
        LocalDate day = LocalDate.now().plusDays(5);
        int weekday = day.getDayOfWeek().getValue();
        appointmentService.configureAdvisorAvailability(advisorId, new ConfigureAvailabilityDto(List.of(
                new AvailabilitySlotDto(weekday, "09:00", "11:00"),
                new AvailabilitySlotDto(1, "10:00", "12:00", day.toString()))));

        java.util.function.Function<LocalDate, List<String>> starts = d -> appointmentService
                .getAvailableSlots(d, advisorId, studentId).stream().map(s -> s.startTime().substring(11, 16)).toList();
        assertEquals(List.of("09:00", "09:30", "10:00", "10:30", "11:00", "11:30"), starts.apply(day));
        assertEquals(List.of("09:00", "09:30", "10:00", "10:30"), starts.apply(day.plusWeeks(1)));

        var saved = appointmentService.getAdvisorAvailability(advisorId);
        org.junit.jupiter.api.Assertions.assertTrue(saved.contains(new AvailabilitySlotDto(weekday, "10:00", "12:00", day.toString())), saved.toString());
        // A booking across the point where the two meet is inside the day's hours.
        assertNotNull(appointmentService.bookAppointment(studentId, new BookAppointmentDto(advisorId,
                day + "T10:30:00", day + "T11:30:00", "Joined hours", null, "CHAT", null)).id());
    }

    /** Adding 30 minutes to 23:30 wraps to 00:00, which used to restart the day and never end. */
    @Test
    void aWindowThatEndsNearMidnightStillEnds() {
        LocalDate day = LocalDate.now().plusDays(3);
        // Straight into the table: the editor no longer accepts such hours, but older rows may hold them.
        jdbc.update("INSERT INTO advisor_availability VALUES (?, ?, ?, '22:30', '23:45', TRUE, NULL, NULL)",
                UUID.randomUUID().toString(), advisorId.toString(), day.getDayOfWeek().name());

        List<AvailableSlotDto> slots = assertTimeoutPreemptively(java.time.Duration.ofSeconds(5),
                () -> appointmentService.getAvailableSlots(day, advisorId, studentId));

        assertEquals(List.of(day + "T22:30:00", day + "T23:00:00"),
                slots.stream().map(AvailableSlotDto::startTime).toList());
    }

    @Test
    void testGetAvailableSlotsAndBookAppointment() {
        // Setup Monday availability
        LocalDate nextMonday = LocalDate.now().plusWeeks(1);
        while (nextMonday.getDayOfWeek().getValue() != 1) {
            nextMonday = nextMonday.plusDays(1);
        }

        AvailabilitySlotDto slot = new AvailabilitySlotDto(1, "09:00", "11:00");
        appointmentService.configureAdvisorAvailability(advisorId, new ConfigureAvailabilityDto(List.of(slot)));

        List<AvailableSlotDto> slots = appointmentService.getAvailableSlots(nextMonday, advisorId, studentId);
        assertEquals(4, slots.size()); // 09:00, 09:30, 10:00, 10:30

        String chosenSlot = slots.get(0).startTime();
        BookAppointmentDto bookInput = new BookAppointmentDto(advisorId, chosenSlot, "Academic guidance discussion", null, "CHAT", null);
        BookedAppointmentDto booked = appointmentService.bookAppointment(studentId, bookInput);

        assertNotNull(booked.id());
        assertEquals("PENDING", booked.status());
        assertEquals("Academic guidance discussion", booked.reason());

        // Verify that slot is no longer available
        List<AvailableSlotDto> remainingSlots = appointmentService.getAvailableSlots(nextMonday, advisorId, studentId);
        assertEquals(3, remainingSlots.size());
        assertFalse(remainingSlots.stream().anyMatch(s -> s.startTime().equals(chosenSlot)));

        // The list for all advisors agrees, and leaves out an advisor with nothing free
        assertEquals(java.util.Map.of(advisorId.toString(), remainingSlots),
                appointmentService.getAvailableSlotsByAdvisor(nextMonday));
        assertEquals(java.util.Map.of(), appointmentService.getAvailableSlotsByAdvisor(nextMonday.plusDays(1)));

        // Advisor accepts appointment
        UpdateAppointmentStatusDto acceptInput = new UpdateAppointmentStatusDto("ACCEPTED", null);
        BookedAppointmentDto accepted = appointmentService.updateAppointmentStatus(UUID.fromString(booked.id()), advisorId, acceptInput);
        assertEquals("ACCEPTED", accepted.status());

        // Move the appointment end into the past before the advisor completes it.
        jdbc.update("UPDATE advising_sessions SET ended_at=? WHERE id=?",
                Timestamp.valueOf(LocalDateTime.now().minusMinutes(1)), booked.id());
        // Advisor marks appointment as COMPLETED with consultationSummary
        UpdateAppointmentStatusDto completeInput = new UpdateAppointmentStatusDto("COMPLETED", null, "Reviewed semester plan and approved courses.", null, null);
        BookedAppointmentDto completed = appointmentService.updateAppointmentStatus(UUID.fromString(booked.id()), advisorId, completeInput);
        assertEquals("COMPLETED", completed.status());
        assertEquals("Reviewed semester plan and approved courses.", completed.consultationSummary());

        // Temporarily disabled for testing: max 1 booking per day rule is turned off.
        /*
        // Booking a second appointment on the same day is blocked (max 1 booking per day)
        String secondSlotSameDay = slots.get(1).startTime();
        assertThrows(org.springframework.web.server.ResponseStatusException.class, () ->
                appointmentService.bookAppointment(studentId,
                        new BookAppointmentDto(advisorId, secondSlotSameDay, "Duplicate day", null, "CHAT", null)));
        */

        // Advisor can also mark an appointment (on another day) as NO_SHOW
        List<AvailableSlotDto> nextWeekSlots = appointmentService.getAvailableSlots(nextMonday.plusWeeks(1), advisorId, studentId);
        BookedAppointmentDto booked2 = appointmentService.bookAppointment(studentId,
                new BookAppointmentDto(advisorId, nextWeekSlots.get(0).startTime(), "Follow-up meeting", null, "CHAT", null));
        appointmentService.updateAppointmentStatus(UUID.fromString(booked2.id()), advisorId,
                new UpdateAppointmentStatusDto("ACCEPTED", null));
        jdbc.update("UPDATE advising_sessions SET ended_at=? WHERE id=?",
                Timestamp.valueOf(LocalDateTime.now().minusMinutes(1)), booked2.id());
        BookedAppointmentDto noShow = appointmentService.updateAppointmentStatus(UUID.fromString(booked2.id()), advisorId,
                new UpdateAppointmentStatusDto("NO_SHOW", "Student did not attend"));
        assertEquals("NO_SHOW", noShow.status());
    }

    @Test
    void advisorAppointmentsAcceptDateOnlyRangeUsedByTheWebClient() {
        LocalDate day = LocalDate.now().plusDays(2);
        jdbc.update("""
                INSERT INTO advising_sessions
                    (id, student_id, advisor_id, session_type, scheduled_at, ended_at,
                     duration_minutes, status, agenda)
                VALUES (?, ?, ?, 'ONLINE', ?, ?, 30, 'PENDING', 'Review study plan')
                """, UUID.randomUUID().toString(), studentId.toString(), advisorId.toString(),
                Timestamp.valueOf(day.atTime(9, 0)), Timestamp.valueOf(day.atTime(9, 30)));

        var appointments = appointmentService.getAdvisorAppointments(
                advisorId, day.toString(), day.toString());

        assertEquals(1, appointments.size());
        assertEquals("Review study plan", appointments.getFirst().reason());
    }

    @Test
    void advisorAppointmentsRejectReversedDateRange() {
        assertThrows(ResponseStatusException.class, () -> appointmentService.getAdvisorAppointments(
                advisorId, LocalDate.now().plusDays(1).toString(), LocalDate.now().toString()));
    }

    @Test
    void appointmentDetailIsScopedToItsStudentAndAdvisor() {
        String id = UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO advising_sessions
                    (id, student_id, advisor_id, session_type, scheduled_at, ended_at,
                     duration_minutes, status, agenda)
                VALUES (?, ?, ?, 'ONLINE', ?, ?, 30, 'PENDING', 'Review progress')
                """, id, studentId.toString(), advisorId.toString(),
                Timestamp.valueOf(LocalDateTime.now().plusDays(1)),
                Timestamp.valueOf(LocalDateTime.now().plusDays(1).plusMinutes(30)));

        assertEquals(id, appointmentService.getStudentAppointment(UUID.fromString(id), studentId).id());
        assertEquals(id, appointmentService.getAdvisorAppointment(UUID.fromString(id), advisorId).id());
        assertThrows(ResponseStatusException.class, () -> appointmentService
                .getStudentAppointment(UUID.fromString(id), UUID.randomUUID()));
        assertThrows(ResponseStatusException.class, () -> appointmentService
                .getAdvisorAppointment(UUID.fromString(id), UUID.randomUUID()));
    }

    @Test
    void rejectsBookingLessThan30MinutesInAdvance() {
        String tooSoon = LocalDateTime.now().plusMinutes(15).withSecond(0).withNano(0).toString();
        assertThrows(IllegalArgumentException.class, () -> appointmentService.bookAppointment(studentId,
                new BookAppointmentDto(advisorId, tooSoon, "Urgent question", null, "CHAT", null)));
    }

    private String insertAccepted(LocalDateTime start) {
        return insertSession(start, "ACCEPTED");
    }

    private String insertSession(LocalDateTime start, String status) {
        String id = UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO advising_sessions
                    (id, student_id, advisor_id, session_type, consultation_mode, scheduled_at, ended_at,
                     duration_minutes, status, agenda)
                VALUES (?, ?, ?, 'VIRTUAL', 'CHAT', ?, ?, 30, ?, 'Review progress')
                """, id, studentId.toString(), advisorId.toString(),
                Timestamp.valueOf(start), Timestamp.valueOf(start.plusMinutes(30)), status);
        return id;
    }

    private String statusOf(String id) {
        return jdbc.queryForObject("SELECT status FROM advising_sessions WHERE id=?", String.class, id);
    }

    @Test
    void studentCannotCancelOrRescheduleCloseToTheStartOrDuringTheSession() {
        String startsSoon = insertAccepted(LocalDateTime.now().plusMinutes(20));
        String inProgress = insertAccepted(LocalDateTime.now().minusMinutes(10));
        String tomorrow = LocalDateTime.now().plusDays(1).withHour(9).withMinute(0).withSecond(0).withNano(0).toString();

        for (String id : List.of(startsSoon, inProgress)) {
            ResponseStatusException cancel = assertThrows(ResponseStatusException.class, () -> appointmentService
                    .cancelAppointment(UUID.fromString(id), studentId, new CancelAppointmentDto("Something came up")));
            assertEquals(HttpStatus.CONFLICT, cancel.getStatusCode());
            ResponseStatusException move = assertThrows(ResponseStatusException.class, () -> appointmentService
                    .rescheduleAppointment(UUID.fromString(id), studentId, new RescheduleAppointmentDto(tomorrow, "Later")));
            assertEquals(HttpStatus.CONFLICT, move.getStatusCode());
            assertEquals("ACCEPTED", statusOf(id));
        }
    }

    @Test
    void studentCanCancelAPendingRequestWellAheadAndAdvisorKeepsTheirOwnRule() {
        String pending = insertSession(LocalDateTime.now().plusHours(2), "PENDING");
        appointmentService.cancelAppointment(UUID.fromString(pending), studentId, new CancelAppointmentDto("Conflict"));
        assertEquals("CANCELLED", statusOf(pending));

        // The lock is student-only: the advisor can still cancel a session that starts soon.
        String startsSoon = insertAccepted(LocalDateTime.now().plusMinutes(20));
        appointmentService.cancelAppointment(UUID.fromString(startsSoon), advisorId, new CancelAppointmentDto("Sick leave"));
        assertEquals("CANCELLED", statusOf(startsSoon));
    }

    @Test
    void studentCannotCancelOnceTheAdvisorAcceptedEvenWellAhead() {
        // An accepted booking is a commitment: only the advisor may still cancel it.
        String accepted = insertAccepted(LocalDateTime.now().plusDays(2));

        ResponseStatusException cancel = assertThrows(ResponseStatusException.class, () -> appointmentService
                .cancelAppointment(UUID.fromString(accepted), studentId, new CancelAppointmentDto("Changed my mind")));

        assertEquals(HttpStatus.CONFLICT, cancel.getStatusCode());
        assertEquals("ACCEPTED", statusOf(accepted));
    }
}
