package vn.edu.fpt.faaps.appointment.service;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.server.ResponseStatusException;
import vn.edu.fpt.faaps.appointment.dto.AppointmentDtos.BulkDeleteHistoryResultDto;

/**
 * Handles student bulk-hiding of past/closed appointments from their History list
 * without destroying advisor/admin audit records.
 */
final class AppointmentHistoryHelper {
    private static final int MAX_BULK_IDS = 100;
    private static final Set<String> OPEN_STATUSES = Set.of("PENDING", "ACCEPTED");

    private final JdbcTemplate jdbc;
    private volatile boolean columnEnsured;
    private volatile boolean advisorColumnEnsured;

    AppointmentHistoryHelper(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    BulkDeleteHistoryResultDto hideAdvisorAppointments(UUID advisorId, List<UUID> rawIds) {
        List<String> uniqueIds = normalizeBulkIds(rawIds);
        ensureAdvisorColumn();
        String placeholders = String.join(",", Collections.nCopies(uniqueIds.size(), "?"));
        List<Object> params = new ArrayList<>(uniqueIds.size() + 2);
        params.add(Timestamp.valueOf(LocalDateTime.now()));
        params.add(advisorId.toString());
        params.addAll(uniqueIds);

        int updated = jdbc.update(
                "UPDATE advising_sessions SET advisor_hidden_at = ? "
                        + "WHERE advisor_id = ? AND advisor_hidden_at IS NULL "
                        + "AND UPPER(TRIM(status)) IN ('COMPLETED', 'REJECTED', 'NO_SHOW', 'CANCELLED', 'EXPIRED') "
                        + "AND id IN (" + placeholders + ")",
                params.toArray());
        return new BulkDeleteHistoryResultDto(updated);
    }

    BulkDeleteHistoryResultDto hideStudentHistory(UUID studentId, List<UUID> rawIds) {
        List<String> uniqueIds = normalizeBulkIds(rawIds);

        ensureColumn();
        List<String> eligibleIds = findEligibleHistoryIds(studentId, uniqueIds);
        if (eligibleIds.isEmpty()) {
            return new BulkDeleteHistoryResultDto(0);
        }

        String placeholders = String.join(",", Collections.nCopies(eligibleIds.size(), "?"));
        List<Object> params = new ArrayList<>(eligibleIds.size() + 2);
        params.add(Timestamp.valueOf(LocalDateTime.now()));
        params.add(studentId.toString());
        params.addAll(eligibleIds);

        int updated = jdbc.update(
                "UPDATE advising_sessions SET student_hidden_at = ? "
                        + "WHERE student_id = ? AND student_hidden_at IS NULL AND id IN (" + placeholders + ")",
                params.toArray());
        return new BulkDeleteHistoryResultDto(updated);
    }

    private static List<String> normalizeBulkIds(List<UUID> rawIds) {
        if (rawIds == null || rawIds.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "At least one appointment ID is required");
        }
        List<String> uniqueIds = new ArrayList<>();
        Set<UUID> seen = new LinkedHashSet<>();
        for (UUID id : rawIds) {
            if (id != null && seen.add(id)) {
                uniqueIds.add(id.toString());
            }
        }
        if (uniqueIds.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "At least one valid appointment ID is required");
        }
        if (uniqueIds.size() > MAX_BULK_IDS) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST, "Cannot delete more than " + MAX_BULK_IDS + " appointments at once");
        }
        return uniqueIds;
    }

    private List<String> findEligibleHistoryIds(UUID studentId, List<String> ids) {
        String placeholders = String.join(",", Collections.nCopies(ids.size(), "?"));
        List<Object> params = new ArrayList<>(ids.size() + 1);
        params.add(studentId.toString());
        params.addAll(ids);
        LocalDateTime now = LocalDateTime.now();

        List<String> eligible = new ArrayList<>();
        jdbc.query(
                "SELECT id, status, scheduled_at, ended_at, duration_minutes FROM advising_sessions "
                        + "WHERE student_id = ? AND student_hidden_at IS NULL AND id IN (" + placeholders + ")",
                rs -> {
                    String status = rs.getString("status");
                    String normalized = status == null ? "" : status.strip().toUpperCase(Locale.ROOT);
                    if (!OPEN_STATUSES.contains(normalized)) {
                        eligible.add(rs.getString("id"));
                        return;
                    }
                    LocalDateTime endTime = resolveEndTime(
                            rs.getTimestamp("scheduled_at"),
                            rs.getTimestamp("ended_at"),
                            rs.getObject("duration_minutes", Integer.class));
                    if (endTime != null && endTime.isBefore(now)) {
                        eligible.add(rs.getString("id"));
                    }
                },
                params.toArray());
        return eligible;
    }

    private static LocalDateTime resolveEndTime(Timestamp startTs, Timestamp endTs, Number durationMinutes) {
        if (endTs != null) {
            return endTs.toLocalDateTime();
        }
        if (startTs == null) {
            return null;
        }
        int minutes = durationMinutes != null && durationMinutes.intValue() > 0 ? durationMinutes.intValue() : 30;
        return startTs.toLocalDateTime().plusMinutes(minutes);
    }

    private void ensureColumn() {
        if (columnEnsured) {
            return;
        }
        try {
            jdbc.execute("ALTER TABLE advising_sessions ADD COLUMN student_hidden_at TIMESTAMP NULL");
        } catch (DataAccessException ignored) {
            // Column already exists.
        }
        columnEnsured = true;
    }

    private void ensureAdvisorColumn() {
        if (advisorColumnEnsured) {
            return;
        }
        try {
            jdbc.execute("ALTER TABLE advising_sessions ADD COLUMN advisor_hidden_at TIMESTAMP NULL");
        } catch (DataAccessException ignored) {
            // Column already exists.
        }
        advisorColumnEnsured = true;
    }
}
