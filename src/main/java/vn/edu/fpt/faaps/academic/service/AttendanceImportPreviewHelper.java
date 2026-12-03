package vn.edu.fpt.faaps.academic.service;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.web.multipart.MultipartFile;
import vn.edu.fpt.faaps.academic.service.AdminAttendanceService.AttendanceImportPreview;
import vn.edu.fpt.faaps.academic.service.AdminAttendanceService.AttendanceImportRow;
import vn.edu.fpt.faaps.academic.service.AdminAttendanceService.AttendanceImportRowPage;
import vn.edu.fpt.faaps.academic.service.AdminAttendanceService.AttendanceRule;
import vn.edu.fpt.faaps.academic.service.AdminAttendanceService.CourseAttendanceOverride;

final class AttendanceImportPreviewHelper {
    private static final int BATCH_SIZE = 1000;
    static final int PAGE_SIZE = 50;

    private final JdbcTemplate jdbc;
    private final AttendanceSchemaInitializer schema;
    private final AttendanceConfigStore configStore;

    AttendanceImportPreviewHelper(JdbcTemplate jdbc, AttendanceSchemaInitializer schema,
            AttendanceConfigStore configStore) {
        this.jdbc = jdbc;
        this.schema = schema;
        this.configStore = configStore;
    }

    AttendanceImportPreview previewImport(MultipartFile file) throws IOException {
        if (file == null || file.isEmpty()) {
            throw new IllegalArgumentException("Uploaded file is empty");
        }
        schema.ensureSchema();
        String fileName = file.getOriginalFilename() == null ? "attendance.csv" : file.getOriginalFilename();
        List<String[]> rawLines = AttendanceFileParser.readLines(fileName, file.getInputStream());
        if (rawLines.isEmpty()) {
            throw new IllegalArgumentException("The file has no data rows.");
        }
        AttendanceFileParser.validateHeaders(rawLines.get(0), AdminAttendanceService.TEMPLATE_HEADERS);

        AttendanceRule defaultRule = configStore.getDefaultRule();
        List<CourseAttendanceOverride> overrides = configStore.listOverrides();
        AttendanceRefs refs = AttendanceRefs.load(jdbc);
        List<AttendanceImportRow> rows = parseAndValidateRows(rawLines, defaultRule, overrides, refs);
        if (rows.isEmpty()) {
            throw new IllegalArgumentException("The file has no data rows.");
        }

        int errorRows = 0;
        int okRows = 0;
        int warningRows = 0;
        int failRows = 0;
        for (AttendanceImportRow row : rows) {
            if (row.error() != null) {
                errorRows++;
            } else if ("FAIL".equals(row.result())) {
                failRows++;
            } else if ("WARNING".equals(row.result())) {
                warningRows++;
            } else {
                okRows++;
            }
        }
        int validRows = rows.size() - errorRows;
        String importId = persistPreview(fileName, rows, validRows, errorRows);
        String firstFilter = errorRows > 0 ? "ERROR" : "ALL";
        List<AttendanceImportRow> firstPage = rows.stream()
                .filter(row -> matches(row, firstFilter))
                .limit(PAGE_SIZE)
                .toList();
        return new AttendanceImportPreview(importId, fileName, rows.size(), validRows, errorRows,
                okRows, warningRows, failRows, firstFilter, firstPage);
    }

    AttendanceImportRowPage listRows(UUID importId, String rawFilter, int rawPage, int rawSize) {
        if (importId == null) {
            throw new IllegalArgumentException("importId is required");
        }
        schema.ensureSchema();
        String filter = normalizeFilter(rawFilter);
        int size = Math.clamp(rawSize, 1, 200);
        int page = Math.max(0, rawPage);
        String where = "import_id = ?" + filterSql(filter);
        Long total = jdbc.queryForObject(
                "SELECT COUNT(*) FROM attendance_import_rows WHERE " + where, Long.class, importId.toString());
        long totalItems = total == null ? 0 : total;
        List<AttendanceImportRow> items = jdbc.query("""
                SELECT line_number, student_code, semester_code, course_code,
                       total_sessions, absent_sessions, validation_error, result
                FROM attendance_import_rows WHERE %s
                ORDER BY line_number ASC
                LIMIT ? OFFSET ?
                """.formatted(where), ROW_MAPPER, importId.toString(), size, (long) page * size);
        int totalPages = (int) Math.max(1, (totalItems + size - 1) / size);
        return new AttendanceImportRowPage(items, page, size, totalItems, totalPages);
    }

    String errorsCsv(UUID importId) {
        if (importId == null) {
            throw new IllegalArgumentException("importId is required");
        }
        schema.ensureSchema();
        StringBuilder csv = new StringBuilder(String.join(",", AdminAttendanceService.TEMPLATE_HEADERS))
                .append(",Error\n");
        jdbc.query("""
                SELECT student_code, semester_code, course_code, total_sessions, absent_sessions, validation_error
                FROM attendance_import_rows
                WHERE import_id = ? AND validation_error IS NOT NULL
                ORDER BY line_number ASC
                """, rs -> {
            csv.append(csvCell(rs.getString(1))).append(',')
                    .append(csvCell(rs.getString(2))).append(',')
                    .append(csvCell(rs.getString(3))).append(',')
                    .append(csvCell(rs.getString(4))).append(',')
                    .append(csvCell(rs.getString(5))).append(',')
                    .append(csvCell(rs.getString(6))).append('\n');
        }, importId.toString());
        return csv.toString();
    }

    private static final RowMapper<AttendanceImportRow> ROW_MAPPER = (rs, rowNum) -> new AttendanceImportRow(
            rs.getInt("line_number"), rs.getString("student_code"), rs.getString("semester_code"),
            rs.getString("course_code"), (Integer) rs.getObject("total_sessions"),
            (Integer) rs.getObject("absent_sessions"), rs.getString("validation_error"), rs.getString("result"));

    private static String normalizeFilter(String raw) {
        String filter = raw == null || raw.isBlank() ? "ALL" : raw.strip().toUpperCase(Locale.ROOT);
        if (!List.of("ALL", "ERROR", "OK", "WARNING", "FAIL").contains(filter)) {
            throw new IllegalArgumentException("filter must be ALL, ERROR, OK, WARNING or FAIL.");
        }
        return filter;
    }

    /** SQL for a normalized filter; only fixed strings, never user input. */
    private static String filterSql(String filter) {
        return switch (filter) {
            case "ERROR" -> " AND validation_error IS NOT NULL";
            case "OK", "WARNING", "FAIL" -> " AND validation_error IS NULL AND result = '" + filter + "'";
            default -> "";
        };
    }

    private static boolean matches(AttendanceImportRow row, String filter) {
        return switch (filter) {
            case "ERROR" -> row.error() != null;
            case "OK", "WARNING", "FAIL" -> row.error() == null && filter.equals(row.result());
            default -> true;
        };
    }

    private static String csvCell(String value) {
        if (value == null) {
            return "";
        }
        return value.matches("(?s).*[\",\n\r].*") ? '"' + value.replace("\"", "\"\"") + '"' : value;
    }

    private List<AttendanceImportRow> parseAndValidateRows(List<String[]> rawLines,
            AttendanceRule defaultRule, List<CourseAttendanceOverride> overrides, AttendanceRefs refs) {
        Set<String> seen = new HashSet<>();
        List<AttendanceImportRow> rows = new ArrayList<>();
        for (int i = 1; i < rawLines.size(); i++) {
            String[] cells = rawLines.get(i);
            if (AttendanceFileParser.isBlankRow(cells)) {
                continue;
            }
            String studentCode = AttendanceFileParser.cellAt(cells, 0);
            String semesterCode = AttendanceFileParser.cellAt(cells, 1);
            String courseCode = AttendanceFileParser.cellAt(cells, 2);
            Integer totalSessions = AttendanceFileParser.parseCount(AttendanceFileParser.cellAt(cells, 3));
            Integer absentSessions = AttendanceFileParser.parseCount(AttendanceFileParser.cellAt(cells, 4));
            String key = (studentCode + "|" + semesterCode + "|" + courseCode).toUpperCase(Locale.ROOT);
            String error = validateRow(studentCode, semesterCode, courseCode, totalSessions, absentSessions, key, seen,
                    refs);
            seen.add(key);

            String result = null;
            if (error == null) {
                AttendanceRule rule = AttendanceConfigStore.ruleForCourse(courseCode, defaultRule, overrides);
                AttendanceRule effective = new AttendanceRule(
                        totalSessions, rule.minAttendancePercent(), rule.warnAbsentSessions());
                result = AdminAttendanceService.evaluateResult(effective, absentSessions);
            }
            rows.add(new AttendanceImportRow(
                    i + 1, studentCode, semesterCode, courseCode, totalSessions, absentSessions, error, result));
        }
        return rows;
    }

    private String validateRow(String studentCode, String semesterCode, String courseCode,
            Integer totalSessions, Integer absentSessions, String key, Set<String> seen, AttendanceRefs refs) {
        if (studentCode.isEmpty() || semesterCode.isEmpty() || courseCode.isEmpty()) {
            return "Student ID, semester and course code are required.";
        }
        if (totalSessions == null || totalSessions < 1) {
            return "Total sessions must be a whole number of at least 1.";
        }
        if (absentSessions == null) {
            return "Absent sessions must be a whole number.";
        }
        if (absentSessions > totalSessions) {
            return "Absent sessions cannot be more than total sessions.";
        }
        if (seen.contains(key)) {
            return "Duplicate row for this student, semester and course.";
        }
        if (refs.studentId(studentCode) == null) {
            return "Student not found: " + studentCode;
        }
        if (refs.semesterId(semesterCode) == null) {
            return "Semester not found: " + semesterCode;
        }
        if (refs.courseId(courseCode) == null) {
            return "Course not found: " + courseCode;
        }
        return null;
    }

    private String persistPreview(String fileName, List<AttendanceImportRow> rows, int validRows, int errorRows) {
        String importId = UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO attendance_imports (id, file_name, status, row_count, valid_rows, error_rows, created_at)
                VALUES (?, ?, 'PREVIEW', ?, ?, ?, CURRENT_TIMESTAMP)
                """, importId, fileName, rows.size(), validRows, errorRows);
        List<Object[]> batch = new ArrayList<>(rows.size());
        for (AttendanceImportRow row : rows) {
            batch.add(new Object[] { UUID.randomUUID().toString(), importId, row.lineNumber(), row.studentCode(),
                    row.semesterCode(), row.courseCode(), row.totalSessions(), row.absentSessions(),
                    row.error(), row.result() });
        }
        // One round trip per chunk instead of one per row.
        for (int from = 0; from < batch.size(); from += BATCH_SIZE) {
            jdbc.batchUpdate("""
                    INSERT INTO attendance_import_rows
                    (id, import_id, line_number, student_code, semester_code, course_code,
                     total_sessions, absent_sessions, validation_error, result)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """, batch.subList(from, Math.min(from + BATCH_SIZE, batch.size())));
        }
        return importId;
    }
}
