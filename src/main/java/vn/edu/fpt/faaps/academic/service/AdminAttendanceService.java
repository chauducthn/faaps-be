package vn.edu.fpt.faaps.academic.service;

import java.io.IOException;
import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;
import vn.edu.fpt.faaps.infrastructure.mail.EmailService;

@Service
public class AdminAttendanceService {
    public static final List<String> TEMPLATE_HEADERS = List.of(
            "Student ID", "Semester", "Course code", "Total sessions", "Absent sessions"
    );

    private final AttendanceConfigStore configStore;
    private final AttendanceImportProcessor importProcessor;
    private final AttendanceRecordQuery recordQuery;

    public AdminAttendanceService(JdbcTemplate jdbc) {
        this(jdbc, null);
    }

    @Autowired
    public AdminAttendanceService(JdbcTemplate jdbc, EmailService emailService) {
        AttendanceSchemaInitializer schema = new AttendanceSchemaInitializer(jdbc);
        this.configStore = new AttendanceConfigStore(jdbc, schema);
        AttendanceDeltaUpdater deltaUpdater = new AttendanceDeltaUpdater(jdbc, emailService);
        this.importProcessor = new AttendanceImportProcessor(jdbc, schema, configStore, deltaUpdater);
        this.recordQuery = new AttendanceRecordQuery(jdbc, schema);
    }

    public AttendanceRule getDefaultRule() {
        return configStore.getDefaultRule();
    }

    @Transactional
    public AttendanceRule saveDefaultRule(AttendanceRule rule) {
        return configStore.saveDefaultRule(rule);
    }

    public List<CourseAttendanceOverride> listOverrides() {
        return configStore.listOverrides();
    }

    @Transactional
    public CourseAttendanceOverride saveOverride(UUID courseId, AttendanceRule rule) {
        return configStore.saveOverride(courseId, rule);
    }

    @Transactional
    public void removeOverride(UUID courseId) {
        configStore.removeOverride(courseId);
    }

    @Transactional
    public AttendanceImportPreview previewImport(MultipartFile file) throws IOException {
        return importProcessor.previewImport(file);
    }

    /** One page of a preview's rows; filter is ALL, ERROR, OK, WARNING or FAIL. */
    public AttendanceImportRowPage listImportRows(UUID importId, String filter, int page, int size) {
        return importProcessor.listRows(importId, filter, page, size);
    }

    /** The preview's invalid rows as CSV, with the reason in the last column. */
    public String importErrorsCsv(UUID importId) {
        return importProcessor.errorsCsv(importId);
    }

    @Transactional
    public AttendanceImportHistoryItem confirmImport(UUID importId) {
        return importProcessor.confirmImport(importId);
    }

    /** Deletes the given imports and their stored rows; student attendance records are kept. */
    @Transactional
    public int deleteImports(List<UUID> ids) {
        return importProcessor.deleteImports(ids);
    }

    public List<AttendanceImportHistoryItem> listImports() {
        return importProcessor.listImports();
    }

    /** Deletes the given student attendance records. Their imports and history are kept. */
    @Transactional
    public int deleteRecords(List<UUID> ids) {
        return recordQuery.deleteRecords(ids);
    }

    public AttendanceRecordPage listRecords(String search, String semester, String result, int page, int size) {
        return recordQuery.listRecords(search, semester, result, page, size);
    }

    public List<AttendanceRecordItem> listStudentRecords(UUID studentId) {
        return recordQuery.listByStudent(studentId);
    }

    public static void validateRule(AttendanceRule rule) {
        if (rule == null) {
            throw new IllegalArgumentException("Attendance rule is required.");
        }
        if (rule.totalSessions() < 1 || rule.totalSessions() > 200) {
            throw new IllegalArgumentException("Total sessions must be a whole number from 1 to 200.");
        }
        if (rule.minAttendancePercent() < 1 || rule.minAttendancePercent() > 100) {
            throw new IllegalArgumentException("Minimum attendance must be from 1% to 100%.");
        }
        if (rule.warnAbsentSessions() < 1) {
            throw new IllegalArgumentException("Warn at must be a whole number of at least 1.");
        }
        if (rule.warnAbsentSessions() > rule.totalSessions()) {
            throw new IllegalArgumentException("Warn at cannot be more than the total sessions.");
        }
    }

    /**
     * The warning point that goes with a rule: half of the absences the rule allows, rounded up, at least 1.
     * 20 sessions at 80% allow 4 absences, so the warning starts at 2; 10 sessions allow 2, so it starts at 1.
     */
    public static int defaultWarnAbsentSessions(int totalSessions, int minAttendancePercent) {
        int max = (int) Math.floor((totalSessions * (100.0 - minAttendancePercent)) / 100.0);
        return Math.max(1, (int) Math.ceil(max / 2.0));
    }

    public static int maxAbsentSessions(AttendanceRule rule) {
        return (int) Math.floor((rule.totalSessions() * (100.0 - rule.minAttendancePercent())) / 100.0);
    }

    public static String evaluateResult(AttendanceRule rule, int absentSessions) {
        if (absentSessions > maxAbsentSessions(rule)) {
            return "FAIL";
        }
        if (absentSessions >= rule.warnAbsentSessions()) {
            return "WARNING";
        }
        return "OK";
    }

    public record AttendanceRule(int totalSessions, int minAttendancePercent, int warnAbsentSessions) {
    }

    public record CourseAttendanceOverride(String courseId, String courseCode, String courseName,
            int totalSessions, int minAttendancePercent, int warnAbsentSessions, String updatedAt) {
    }

    public record AttendanceImportRow(int lineNumber, String studentCode, String semesterCode, String courseCode,
            Integer totalSessions, Integer absentSessions, String error, String result) {
    }

    /**
     * What a preview holds, without all its rows: a file can have tens of thousands, so they are read a page at a
     * time with {@link #listImportRows}. {@code rows} is the first page of {@code rowsFilter}: the rows with an
     * error when there are any (they are what the admin must look at), otherwise every row.
     */
    public record AttendanceImportPreview(String importId, String fileName, int totalRows, int validRows,
            int errorRows, int okRows, int warningRows, int failRows, String rowsFilter,
            List<AttendanceImportRow> rows) {
    }

    public record AttendanceImportRowPage(List<AttendanceImportRow> items, int page, int pageSize,
            long totalItems, int totalPages) {
    }

    public record AttendanceImportHistoryItem(String id, String fileName, int rowCount,
            int warningCount, int failCount, String confirmedAt) {
    }

    public record AttendanceChangeNotification(String studentId, String email, String studentCode,
            String courseCode, String semesterCode, int absentSessions, int totalSessions,
            BigDecimal oldAbsentRate, BigDecimal newAbsentRate, String result, int warnAt, int maxAbsent) {
    }

    public record AttendanceRecordItem(String id, String studentId, String studentCode, String studentName,
            String studentEmail, String majorCode, String cohortVersion, String semesterCode,
            String courseCode, String courseName, int totalSessions, int absentSessions,
            BigDecimal absentRate, String result, String updatedAt) {
    }

    public record AttendanceRecordPage(List<AttendanceRecordItem> items, int page, int pageSize,
            long totalItems, int totalPages, List<String> semesters) {
    }
}
