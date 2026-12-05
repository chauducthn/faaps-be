package vn.edu.fpt.faaps.academic.service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.Locale;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import vn.edu.fpt.faaps.academic.service.AdminAttendanceService.AttendanceChangeNotification;
import vn.edu.fpt.faaps.academic.service.AdminAttendanceService.AttendanceImportRow;
import vn.edu.fpt.faaps.infrastructure.mail.EmailService;

final class AttendanceDeltaUpdater {
    private static final Logger log = LoggerFactory.getLogger(AttendanceDeltaUpdater.class);

    private final JdbcTemplate jdbc;

    private final EmailService emailService;

    AttendanceDeltaUpdater(JdbcTemplate jdbc, EmailService emailService) {
        this.emailService = emailService;
        this.jdbc = jdbc;
    }

    private static final int BATCH_SIZE = 1000;

    /**
     * Writes confirmed attendance rows and returns the changes to notify about.
     *
     * OnChanged delta check: % absent is calculated against the row's total sessions, and a notification is only
     * raised when it strictly increased. All rows are applied together: ids are resolved from one lookup, the
     * existing records of the file's semesters are read (and locked) in one query, and the writes go in batches.
     * Row by row this took several queries per row, which a semester's file (tens of thousands of rows) cannot
     * afford.
     */
    List<AttendanceChangeNotification> applyAttendanceRows(List<AttendanceImportRow> rows,
            java.util.function.Function<String, AdminAttendanceService.AttendanceRule> ruleOf) {
        AttendanceRefs refs = AttendanceRefs.load(jdbc);
        List<ResolvedRow> resolved = new ArrayList<>(rows.size());
        Set<String> semesterIds = new LinkedHashSet<>();
        for (AttendanceImportRow row : rows) {
            String studentId = refs.studentId(row.studentCode());
            String courseId = refs.courseId(row.courseCode());
            String semesterId = refs.semesterId(row.semesterCode());
            if (studentId == null || courseId == null || semesterId == null) {
                throw new IllegalArgumentException(
                        "Invalid attendance row: student, course, or semester does not exist.");
            }
            resolved.add(new ResolvedRow(row, studentId, courseId, semesterId));
            semesterIds.add(semesterId);
        }

        Map<String, ExistingAttendance> existing = loadExisting(semesterIds);
        List<Object[]> inserts = new ArrayList<>();
        List<Object[]> updates = new ArrayList<>();
        List<ResolvedRow> increased = new ArrayList<>();
        Map<ResolvedRow, BigDecimal[]> rates = new HashMap<>();

        for (ResolvedRow item : resolved) {
            AttendanceImportRow row = item.row();
            BigDecimal newAbsentRate = BigDecimal.valueOf(row.absentSessions() * 100.0 / row.totalSessions())
                    .setScale(2, RoundingMode.HALF_UP);
            String key = item.key();
            ExistingAttendance prev = existing.get(key);
            BigDecimal oldAbsentRate;
            if (prev == null) {
                oldAbsentRate = BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
                String id = UUID.randomUUID().toString();
                inserts.add(new Object[] { id, item.studentId(), item.courseId(), item.semesterId(),
                        row.totalSessions(), row.absentSessions(), newAbsentRate, row.result() });
                // A second row for the same record (the preview rejects these) then updates the one just added.
                existing.put(key, new ExistingAttendance(id, row.absentSessions(), newAbsentRate));
            } else {
                oldAbsentRate = prev.absentRate() == null ? BigDecimal.ZERO : prev.absentRate();
                if (newAbsentRate.compareTo(oldAbsentRate) != 0 || prev.absentSessions() != row.absentSessions()) {
                    updates.add(new Object[] { row.totalSessions(), row.absentSessions(), newAbsentRate,
                            row.result(), prev.id() });
                    existing.put(key, new ExistingAttendance(prev.id(), row.absentSessions(), newAbsentRate));
                }
            }
            // Only a student who has reached the warning point (or failed) and missed more is warned.
            boolean warnable = "WARNING".equals(row.result()) || "FAIL".equals(row.result());
            if (warnable && newAbsentRate.compareTo(oldAbsentRate) > 0) {
                increased.add(item);
                rates.put(item, new BigDecimal[] { oldAbsentRate, newAbsentRate });
            }
        }

        batch("""
                INSERT INTO student_course_attendance
                (id, student_id, course_id, semester_id, total_sessions, absent_sessions,
                 absent_rate, result, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, CURRENT_TIMESTAMP)
                """, inserts);
        batch("""
                UPDATE student_course_attendance
                SET total_sessions = ?, absent_sessions = ?, absent_rate = ?, result = ?,
                    updated_at = CURRENT_TIMESTAMP
                WHERE id = ?
                """, updates);

        increased = withoutAlreadySent(increased);
        if (increased.isEmpty()) {
            return List.of();
        }
        insertWarningNotifications(increased, rates);
        Map<String, String> emails = emailsOf(increased);
        List<AttendanceChangeNotification> changes = new ArrayList<>(increased.size());
        for (ResolvedRow item : increased) {
            AttendanceImportRow row = item.row();
            BigDecimal[] rate = rates.get(item);
            changes.add(new AttendanceChangeNotification(
                    item.studentId(), emails.get(item.studentId()), row.studentCode(), row.courseCode(),
                    row.semesterCode(), row.absentSessions(), row.totalSessions(), rate[0], rate[1], row.result(),
                    ruleOf.apply(row.courseCode()).warnAbsentSessions(),
                    AdminAttendanceService.maxAbsentSessions(ruleOf.apply(row.courseCode()))));
        }
        return changes;
    }

    /**
     * One mail per absence level: a student is warned once for each number of absences in a course and semester,
     * however often the file is imported again. The levels already warned about are kept in attendance_warning_sent.
     */
    private List<ResolvedRow> withoutAlreadySent(List<ResolvedRow> rows) {
        List<ResolvedRow> fresh = new ArrayList<>();
        List<Object[]> marks = new ArrayList<>();
        for (ResolvedRow item : rows) {
            AttendanceImportRow row = item.row();
            Integer seen = jdbc.queryForObject("""
                    SELECT COUNT(*) FROM attendance_warning_sent
                    WHERE student_id = ? AND course_id = ? AND semester_id = ? AND absent_sessions = ?
                    """, Integer.class, item.studentId(), item.courseId(), item.semesterId(), row.absentSessions());
            if (seen != null && seen > 0) {
                continue;
            }
            fresh.add(item);
            marks.add(new Object[] { item.studentId(), item.courseId(), item.semesterId(), row.absentSessions(),
                    row.result() });
        }
        batch("""
                INSERT IGNORE INTO attendance_warning_sent
                (student_id, course_id, semester_id, absent_sessions, level, sent_at)
                VALUES (?, ?, ?, ?, ?, CURRENT_TIMESTAMP)
                """, marks);
        return fresh;
    }

    private Map<String, ExistingAttendance> loadExisting(Set<String> semesterIds) {
        Map<String, ExistingAttendance> existing = new HashMap<>();
        if (semesterIds.isEmpty()) {
            return existing;
        }
        String placeholders = String.join(", ", Collections.nCopies(semesterIds.size(), "?"));
        jdbc.query("""
                SELECT id, student_id, course_id, semester_id, absent_sessions, absent_rate
                FROM student_course_attendance
                WHERE semester_id IN (%s)
                FOR UPDATE
                """.formatted(placeholders), rs -> {
            String key = recordKey(rs.getString("student_id"), rs.getString("course_id"), rs.getString("semester_id"));
            existing.putIfAbsent(key, new ExistingAttendance(
                    rs.getString("id"), rs.getInt("absent_sessions"), rs.getBigDecimal("absent_rate")));
        }, semesterIds.toArray());
        return existing;
    }

    private Map<String, String> emailsOf(List<ResolvedRow> rows) {
        Set<String> studentIds = new LinkedHashSet<>();
        rows.forEach(row -> studentIds.add(row.studentId()));
        Map<String, String> emails = new HashMap<>();
        List<String> ids = new ArrayList<>(studentIds);
        for (int from = 0; from < ids.size(); from += BATCH_SIZE) {
            List<String> chunk = ids.subList(from, Math.min(from + BATCH_SIZE, ids.size()));
            String placeholders = String.join(", ", Collections.nCopies(chunk.size(), "?"));
            jdbc.query("SELECT id, email FROM users WHERE id IN (" + placeholders + ")",
                    rs -> {
                        emails.put(rs.getString("id"), rs.getString("email"));
                    }, chunk.toArray());
        }
        return emails;
    }

    private void batch(String sql, List<Object[]> args) {
        for (int from = 0; from < args.size(); from += BATCH_SIZE) {
            jdbc.batchUpdate(sql, args.subList(from, Math.min(from + BATCH_SIZE, args.size())));
        }
    }

    private static String recordKey(String studentId, String courseId, String semesterId) {
        return studentId + "|" + courseId + "|" + semesterId;
    }

    void scheduleAfterCommitNotifications(List<AttendanceChangeNotification> notifications) {
        Runnable task = () -> {
            for (AttendanceChangeNotification item : notifications) {
                dispatchAttendanceChangedEmail(item);
            }
        };
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    task.run();
                }
            });
        } else {
            task.run();
        }
    }

    private void insertWarningNotifications(List<ResolvedRow> rows, Map<ResolvedRow, BigDecimal[]> rates) {
        List<Object[]> args = new ArrayList<>(rows.size());
        for (ResolvedRow item : rows) {
            AttendanceImportRow row = item.row();
            String title = "Attendance Alert: " + row.courseCode().toUpperCase(Locale.ROOT);
            String message = String.format(Locale.ROOT,
                    "Your absence in %s (%s) changed to %d/%d total sessions (%s%% absent, status: %s).",
                    row.courseCode().toUpperCase(Locale.ROOT),
                    row.semesterCode().toUpperCase(Locale.ROOT),
                    row.absentSessions(),
                    row.totalSessions(),
                    rates.get(item)[1].toPlainString(),
                    row.result());
            args.add(new Object[] { UUID.randomUUID().toString(), item.studentId(), title, message, item.studentId() });
        }
        try {
            batch("""
                    INSERT INTO notifications
                    (id, recipient_user_id, notification_type, title, message, related_student_id, is_read, created_at)
                    VALUES (?, ?, 'WARNING', ?, ?, ?, FALSE, CURRENT_TIMESTAMP)
                    """, args);
        } catch (Exception ex) {
            // Alerts must not block the attendance import itself.
            log.warn("Skipping {} attendance notification(s): {}", args.size(), ex.getMessage());
        }
    }

    private void dispatchAttendanceChangedEmail(AttendanceChangeNotification notification) {
        if (emailService == null || notification.email() == null || notification.email().isBlank()) {
            log.debug("Attendance alert not emailed for {} ({})", notification.studentCode(),
                    notification.courseCode());
            return;
        }
        emailService.sendAttendanceWarning(notification.email(), notification.studentCode(),
                notification.courseCode(), notification.semesterCode(), notification.absentSessions(),
                notification.totalSessions(), notification.warnAt(), notification.maxAbsent());
    }

    private record ExistingAttendance(String id, int absentSessions, BigDecimal absentRate) {
    }

    private record ResolvedRow(AttendanceImportRow row, String studentId, String courseId, String semesterId) {
        String key() {
            return recordKey(studentId, courseId, semesterId);
        }
    }
}
