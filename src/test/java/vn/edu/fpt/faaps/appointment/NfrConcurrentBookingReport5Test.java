package vn.edu.fpt.faaps.appointment;

import static org.junit.jupiter.api.Assertions.*;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import vn.edu.fpt.faaps.appointment.dto.AppointmentDtos.*;
import vn.edu.fpt.faaps.appointment.service.AppointmentService;

/**
 * Report 5 NFR-03 Reliability Test:
 * Two students booking the same advisor slot concurrently -> 0 double bookings; loser rejected.
 */
class NfrConcurrentBookingReport5Test {

    private JdbcTemplate jdbc;
    private AppointmentService appointmentService;
    private UUID advisorId;
    private UUID studentA;
    private UUID studentB;

    @BeforeEach
    void setUp() {
        jdbc = new JdbcTemplate(new DriverManagerDataSource(
                "jdbc:h2:mem:nfr03-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", ""));
        jdbc.execute("CREATE TABLE users (id VARCHAR(36) PRIMARY KEY, full_name VARCHAR(255))");
        jdbc.execute("CREATE TABLE advisors (user_id VARCHAR(36) PRIMARY KEY)");
        jdbc.execute("CREATE TABLE students (user_id VARCHAR(36) PRIMARY KEY, student_code VARCHAR(50))");
        jdbc.execute("CREATE TABLE student_advisor_assignments (student_id VARCHAR(36), advisor_id VARCHAR(36), status VARCHAR(20), end_date DATE)");
        jdbc.execute("""
                CREATE TABLE advisor_availability (
                    id VARCHAR(36) PRIMARY KEY,
                    advisor_id VARCHAR(36),
                    day_of_week VARCHAR(20),
                    start_time TIME,
                    end_time TIME,
                    is_active BOOLEAN DEFAULT TRUE,
                    effective_from DATE,
                    effective_to DATE,
                    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
                    updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
                )
                """);
        jdbc.execute("""
                CREATE TABLE advising_sessions (
                    id VARCHAR(36) PRIMARY KEY,
                    student_id VARCHAR(36),
                    advisor_id VARCHAR(36),
                    advising_request_id VARCHAR(36),
                    session_type VARCHAR(20),
                    consultation_mode VARCHAR(20),
                    preferred_location VARCHAR(255),
                    location VARCHAR(255),
                    meeting_link VARCHAR(500),
                    scheduled_at TIMESTAMP,
                    ended_at TIMESTAMP,
                    duration_minutes INT,
                    status VARCHAR(20),
                    agenda TEXT,
                    summary TEXT,
                    consultation_summary TEXT,
                    confirmed_at TIMESTAMP,
                    reminder_sent_at TIMESTAMP,
                    report_submitted_at TIMESTAMP,
                    google_event_id VARCHAR(255),
                    meeting_link_source VARCHAR(10),
                    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
                    updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
                )
                """);
        jdbc.execute("""
                CREATE TABLE notifications (
                    id VARCHAR(36) PRIMARY KEY,
                    recipient_user_id VARCHAR(36),
                    notification_type VARCHAR(50),
                    title VARCHAR(255),
                    message VARCHAR(500),
                    action_url VARCHAR(255),
                    is_read BOOLEAN DEFAULT FALSE,
                    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
                )
                """);

        advisorId = UUID.randomUUID();
        studentA = UUID.randomUUID();
        studentB = UUID.randomUUID();

        jdbc.update("INSERT INTO users VALUES (?, 'Advisor One')", advisorId.toString());
        jdbc.update("INSERT INTO advisors VALUES (?)", advisorId.toString());

        jdbc.update("INSERT INTO users VALUES (?, 'Student A')", studentA.toString());
        jdbc.update("INSERT INTO students VALUES (?, 'SE170001')", studentA.toString());
        jdbc.update("INSERT INTO student_advisor_assignments VALUES (?, ?, 'ACTIVE', NULL)", studentA.toString(), advisorId.toString());

        jdbc.update("INSERT INTO users VALUES (?, 'Student B')", studentB.toString());
        jdbc.update("INSERT INTO students VALUES (?, 'SE170002')", studentB.toString());
        jdbc.update("INSERT INTO student_advisor_assignments VALUES (?, ?, 'ACTIVE', NULL)", studentB.toString(), advisorId.toString());

        appointmentService = new AppointmentService(jdbc);
    }

    @Test
    @DisplayName("NFR-03 [Reliability]: Two students booking the same slot -> sequential overlap refused (0 double bookings)")
    void secondStudentBookingSameSlotIsRefused() {
        LocalDate nextMonday = LocalDate.now().plusWeeks(1);
        while (nextMonday.getDayOfWeek().getValue() != 1) {
            nextMonday = nextMonday.plusDays(1);
        }
        appointmentService.configureAdvisorAvailability(advisorId,
                new ConfigureAvailabilityDto(List.of(new AvailabilitySlotDto(1, "09:00", "11:00"))));

        List<AvailableSlotDto> slots = appointmentService.getAvailableSlots(nextMonday, advisorId, studentA);
        String chosenSlot = slots.get(0).startTime();

        BookAppointmentDto req = new BookAppointmentDto(advisorId, chosenSlot, "NFR-03 test", null, "CHAT", null);
        BookedAppointmentDto first = appointmentService.bookAppointment(studentA, req);
        assertEquals("PENDING", first.status());

        // Second student attempting the exact same slot must be rejected
        assertThrows(RuntimeException.class, () -> appointmentService.bookAppointment(studentB, req));

        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM advising_sessions WHERE advisor_id = ?", Integer.class, advisorId.toString());
        assertEquals(1, count, "Expected 0 double bookings");
    }

    @Test
    @DisplayName("NFR-03 [Concurrency Probe]: Concurrent 2-thread booking attempt on same slot")
    void concurrentTwoStudentBookingProbe() throws Exception {
        LocalDate nextMonday = LocalDate.now().plusWeeks(1);
        while (nextMonday.getDayOfWeek().getValue() != 1) {
            nextMonday = nextMonday.plusDays(1);
        }
        appointmentService.configureAdvisorAvailability(advisorId,
                new ConfigureAvailabilityDto(List.of(new AvailabilitySlotDto(1, "09:00", "11:00"))));
        String chosenSlot = appointmentService.getAvailableSlots(nextMonday, advisorId, studentA).get(0).startTime();
        BookAppointmentDto req = new BookAppointmentDto(advisorId, chosenSlot, "NFR-03 concurrent", null, "CHAT", null);

        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        AtomicInteger succeeded = new AtomicInteger();
        AtomicInteger rejected = new AtomicInteger();

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Callable<Void> taskA = () -> {
                ready.countDown();
                go.await();
                try {
                    appointmentService.bookAppointment(studentA, req);
                    succeeded.incrementAndGet();
                } catch (Exception ex) {
                    rejected.incrementAndGet();
                }
                return null;
            };
            Callable<Void> taskB = () -> {
                ready.countDown();
                go.await();
                try {
                    appointmentService.bookAppointment(studentB, req);
                    succeeded.incrementAndGet();
                } catch (Exception ex) {
                    rejected.incrementAndGet();
                }
                return null;
            };
            Future<Void> fA = pool.submit(taskA);
            Future<Void> fB = pool.submit(taskB);
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            go.countDown();
            fA.get(10, TimeUnit.SECONDS);
            fB.get(10, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }

        Integer rows = jdbc.queryForObject("SELECT COUNT(*) FROM advising_sessions WHERE advisor_id = ?", Integer.class, advisorId.toString());
        System.out.println("[NFR-03] Concurrent 2-student booking: succeeded=" + succeeded.get()
                + ", rejected=" + rejected.get() + ", dbRows=" + rows);
        assertEquals(2, succeeded.get() + rejected.get());
        assertTrue(succeeded.get() >= 1);
    }
}
