package vn.edu.fpt.faaps.appointment.service;

import java.sql.Time;
import java.sql.Timestamp;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.web.server.ResponseStatusException;
import vn.edu.fpt.faaps.appointment.dto.AppointmentDtos.AvailabilitySlotDto;
import vn.edu.fpt.faaps.appointment.dto.AppointmentDtos.AvailableSlotDto;
import vn.edu.fpt.faaps.appointment.dto.AppointmentDtos.ConfigureAvailabilityDto;
import vn.edu.fpt.faaps.appointment.repository.AppointmentReadRepository;

class AppointmentAvailabilityHelper {
    private static final DateTimeFormatter ISO_DT = DateTimeFormatter.ISO_LOCAL_DATE_TIME;
    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("HH:mm");
    private static final int SLOT_MINUTES = 30;
    /** The hours an advisor may open, the same as the web editor. */
    static final LocalTime EARLIEST_START = LocalTime.of(7, 0);
    static final LocalTime LATEST_END = LocalTime.of(20, 0);

    private final JdbcTemplate jdbc;
    private final AppointmentReadRepository reads;

    AppointmentAvailabilityHelper(JdbcTemplate jdbc, AppointmentReadRepository reads) {
        this.jdbc = jdbc;
        this.reads = reads;
    }

    void configureAdvisorAvailability(UUID advisorId, ConfigureAvailabilityDto body) {
        if (body.slots() == null) {
            throw new IllegalArgumentException("slots cannot be null");
        }
        List<Window> windows = body.slots().stream().map(AppointmentAvailabilityHelper::toWindow).toList();

        jdbc.update("DELETE FROM advisor_availability WHERE advisor_id = ?", advisorId.toString());
        for (Window w : windows) {
            java.sql.Date only = w.date() == null ? null : java.sql.Date.valueOf(w.date());
            jdbc.update("""
                    INSERT INTO advisor_availability
                        (id, advisor_id, day_of_week, start_time, end_time, is_active, effective_from, effective_to)
                    VALUES (?, ?, ?, ?, ?, TRUE, ?, ?)
                    """, UUID.randomUUID().toString(), advisorId.toString(), w.day().name(),
                    Time.valueOf(w.start()), Time.valueOf(w.end()), only, only);
        }
    }

    /** Checks one row of the editor: real times, inside office hours, long enough for one slot, not in the past. */
    private static Window toWindow(AvailabilitySlotDto slot) {
        LocalTime start;
        LocalTime end;
        LocalDate date;
        try {
            start = LocalTime.parse(slot.startTime(), TIME_FMT);
            end = LocalTime.parse(slot.endTime(), TIME_FMT);
            date = slot.date() == null || slot.date().isBlank() ? null : LocalDate.parse(slot.date());
        } catch (java.time.format.DateTimeParseException ex) {
            throw new IllegalArgumentException("Times must look like 09:00 and dates like 2027-01-31");
        }
        if (date == null && (slot.dayOfWeek() < 1 || slot.dayOfWeek() > 7)) {
            throw new IllegalArgumentException("dayOfWeek must be between 1 and 7");
        }
        if (!start.isBefore(end)) {
            throw new IllegalArgumentException("startTime must be before endTime");
        }
        if (start.isBefore(EARLIEST_START) || end.isAfter(LATEST_END)) {
            throw new IllegalArgumentException("Available hours must be between " + EARLIEST_START + " and " + LATEST_END);
        }
        if (start.plusMinutes(SLOT_MINUTES).isAfter(end)) {
            throw new IllegalArgumentException("Available hours must be at least " + SLOT_MINUTES + " minutes long");
        }
        if (date != null && date.isBefore(LocalDate.now())) {
            throw new IllegalArgumentException("The date " + date + " is already over");
        }
        return new Window(date == null ? DayOfWeek.of(slot.dayOfWeek()) : date.getDayOfWeek(), start, end, date);
    }

    private record Window(DayOfWeek day, LocalTime start, LocalTime end, LocalDate date) {}

    /** Bookable hours of one day, by advisor: weekly hours and hours for that date, overlaps joined. */
    static Map<String, List<Hours>> hoursOn(JdbcTemplate jdbc, LocalDate date, String onlyAdvisor) {
        int isoDay = date.getDayOfWeek().getValue();
        java.sql.Date day = java.sql.Date.valueOf(date);
        List<Object> args = new ArrayList<>(List.of(DayOfWeek.of(isoDay).name(), String.valueOf(isoDay), day, day));
        if (onlyAdvisor != null) args.add(onlyAdvisor);
        Map<String, List<Hours>> out = new java.util.LinkedHashMap<>();
        jdbc.query("""
                SELECT advisor_id, start_time, end_time FROM advisor_availability
                WHERE is_active = TRUE AND (day_of_week = ? OR day_of_week = ?)
                  AND (effective_from IS NULL OR effective_from <= ?) AND (effective_to IS NULL OR effective_to >= ?)
                """ + (onlyAdvisor == null ? "" : " AND advisor_id = ?") + " ORDER BY advisor_id, start_time",
                (RowCallbackHandler) rs -> {
            List<Hours> hours = out.computeIfAbsent(rs.getString("advisor_id"), k -> new ArrayList<>());
            LocalTime start = rs.getTime("start_time").toLocalTime();
            LocalTime end = rs.getTime("end_time").toLocalTime();
            Hours last = hours.isEmpty() ? null : hours.get(hours.size() - 1);
            if (last == null || start.isAfter(last.end())) {
                hours.add(new Hours(start, end));
            } else if (end.isAfter(last.end())) {
                hours.set(hours.size() - 1, new Hours(last.start(), end));
            }
        }, args.toArray());
        return out;
    }

    record Hours(LocalTime start, LocalTime end) {}

    List<AvailableSlotDto> getAvailableSlots(LocalDate date, UUID requestedAdvisorId, UUID studentId) {
        UUID advisorId = requestedAdvisorId != null ? requestedAdvisorId : reads.assignedAdvisor(studentId);
        if (advisorId == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "No advisor assigned. Please specify an advisor.");
        }

        return freeSlotsByAdvisor(date, advisorId).getOrDefault(advisorId.toString(), List.of());
    }

    /** The free slots of one day for every advisor who has any, or for one advisor when an id is given. */
    Map<String, List<AvailableSlotDto>> freeSlotsByAdvisor(LocalDate date, UUID onlyAdvisor) {
        String oneAdvisor = onlyAdvisor == null ? "" : " AND advisor_id = ?";
        List<Object> sessionArgs = new ArrayList<>(List.of(Timestamp.valueOf(date.atStartOfDay()),
                Timestamp.valueOf(date.plusDays(1).atStartOfDay())));
        if (onlyAdvisor != null) {
            sessionArgs.add(onlyAdvisor.toString());
        }

        Map<String, List<Hours>> windows = hoursOn(jdbc, date, onlyAdvisor == null ? null : onlyAdvisor.toString());
        if (windows.isEmpty()) {
            return Map.of();
        }

        Map<String, List<BookedInterval>> booked = new HashMap<>();
        jdbc.query("""
                SELECT advisor_id, scheduled_at, duration_minutes, ended_at
                FROM advising_sessions
                WHERE status IN ('PENDING', 'ACCEPTED', 'SCHEDULED', 'IN_PROGRESS')
                  AND scheduled_at >= ? AND scheduled_at < ?
                """ + oneAdvisor, (RowCallbackHandler) rs -> {
            LocalDateTime start = rs.getTimestamp("scheduled_at").toLocalDateTime();
            int duration = rs.getInt("duration_minutes");
            Timestamp endedTs = rs.getTimestamp("ended_at");
            LocalDateTime end = endedTs != null ? endedTs.toLocalDateTime()
                    : start.plusMinutes(duration <= 0 ? SLOT_MINUTES : duration);
            booked.computeIfAbsent(rs.getString("advisor_id"), k -> new ArrayList<>())
                    .add(new BookedInterval(start, end));
        }, sessionArgs.toArray());

        Map<String, List<AvailableSlotDto>> free = new HashMap<>();
        LocalDateTime minBookableStart = AppointmentChangeWindow.earliestBookableStart();
        windows.forEach((advisorId, hours) -> hours.forEach(window -> {
            LocalDateTime windowEnd = date.atTime(window.end());
            // Date-times, not times of day: 23:30 plus 30 minutes must not wrap to 00:00 of the same day.
            LocalDateTime slotStart = date.atTime(window.start());
            LocalDateTime slotEnd = slotStart.plusMinutes(SLOT_MINUTES);
            while (!slotEnd.isAfter(windowEnd)) {
                LocalDateTime from = slotStart;
                LocalDateTime to = slotEnd;
                if (!from.isBefore(minBookableStart) && booked.getOrDefault(advisorId, List.of()).stream()
                        .noneMatch(b -> from.isBefore(b.end()) && to.isAfter(b.start()))) {
                    free.computeIfAbsent(advisorId, k -> new ArrayList<>())
                            .add(new AvailableSlotDto(from.format(ISO_DT), to.format(ISO_DT)));
                }
                slotStart = slotEnd;
                slotEnd = slotStart.plusMinutes(SLOT_MINUTES);
            }
        }));
        return free;
    }

    private record BookedInterval(LocalDateTime start, LocalDateTime end) {}
}
