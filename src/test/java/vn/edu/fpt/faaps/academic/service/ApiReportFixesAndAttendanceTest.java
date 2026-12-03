package vn.edu.fpt.faaps.academic.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import vn.edu.fpt.faaps.academic.service.AdminAttendanceService.AttendanceImportHistoryItem;
import vn.edu.fpt.faaps.academic.service.AdminAttendanceService.AttendanceImportPreview;
import vn.edu.fpt.faaps.academic.service.AdminAttendanceService.AttendanceRule;
import vn.edu.fpt.faaps.academic.service.AdminAttendanceService.CourseAttendanceOverride;

class ApiReportFixesAndAttendanceTest {
    private JdbcTemplate jdbc;

    @BeforeEach
    void setUp() {
        jdbc = ApiReportFixesTestSchema.createJdbc();
    }

    @Test
    void testAttendanceConfigImportAndOnChangedDeltaNotification() throws Exception {
        AdminAttendanceService attendance = new AdminAttendanceService(jdbc);

        UUID studentId = UUID.randomUUID();
        UUID courseId = UUID.randomUUID();
        UUID semId = UUID.randomUUID();
        UUID catId = UUID.randomUUID();
        jdbc.update("INSERT INTO course_categories (id, code, name) VALUES (?, 'CORE', 'Core')", catId.toString());
        jdbc.update("INSERT INTO users (id, email, full_name, status) VALUES (?, 'se173012@fpt.edu.vn', 'Student A', 'ACTIVE')",
                studentId.toString());
        jdbc.update("INSERT INTO students (user_id, student_code) VALUES (?, 'SE173012')", studentId.toString());
        jdbc.update("INSERT INTO courses (id, code, name, credits, category_id) VALUES (?, 'PRF192', 'Programming Fundamentals', 3, ?)",
                courseId.toString(), catId.toString());
        jdbc.update("INSERT INTO semesters (id, code, name, start_date, end_date, is_current) "
                + "VALUES (?, 'FA25', 'Fall 2025', '2025-09-01', '2025-12-31', TRUE)", semId.toString());

        AttendanceRule defaultRule = attendance.saveDefaultRule(new AttendanceRule(20, 80, 3));
        assertEquals(20, defaultRule.totalSessions());

        CourseAttendanceOverride override = attendance.saveOverride(courseId, new AttendanceRule(20, 80, 3));
        assertEquals("PRF192", override.courseCode());
        assertEquals(1, attendance.listOverrides().size());

        String csv1 = "Student ID,Semester,Course code,Total sessions,Absent sessions\nSE173012,FA25,PRF192,20,3\n";
        MockMultipartFile file1 = new MockMultipartFile(
                "file", "att1.csv", "text/csv", csv1.getBytes(StandardCharsets.UTF_8));
        AttendanceImportPreview preview1 = attendance.previewImport(file1);
        assertEquals(1, preview1.validRows());
        assertEquals(0, preview1.errorRows());
        assertEquals("WARNING", preview1.rows().get(0).result());

        AttendanceImportHistoryItem confirmed1 = attendance.confirmImport(UUID.fromString(preview1.importId()));
        assertEquals(1, confirmed1.rowCount());
        assertEquals(1, confirmed1.warningCount());

        Integer notifCountAfterFirst = jdbc.queryForObject(
                "SELECT COUNT(*) FROM notifications WHERE recipient_user_id = ?", Integer.class, studentId.toString());
        assertEquals(1, notifCountAfterFirst);

        MockMultipartFile file2 = new MockMultipartFile(
                "file", "att2.csv", "text/csv", csv1.getBytes(StandardCharsets.UTF_8));
        AttendanceImportPreview preview2 = attendance.previewImport(file2);
        attendance.confirmImport(UUID.fromString(preview2.importId()));

        Integer notifCountAfterUnchanged = jdbc.queryForObject(
                "SELECT COUNT(*) FROM notifications WHERE recipient_user_id = ?", Integer.class, studentId.toString());
        assertEquals(1, notifCountAfterUnchanged, "Unchanged attendance import must NOT trigger a new notification");

        String csv3 = "Student ID,Semester,Course code,Total sessions,Absent sessions\nSE173012,FA25,PRF192,20,5\n";
        MockMultipartFile file3 = new MockMultipartFile(
                "file", "att3.csv", "text/csv", csv3.getBytes(StandardCharsets.UTF_8));
        AttendanceImportPreview preview3 = attendance.previewImport(file3);
        AttendanceImportHistoryItem confirmed3 = attendance.confirmImport(UUID.fromString(preview3.importId()));
        assertEquals(1, confirmed3.failCount());

        Integer notifCountAfterIncrease = jdbc.queryForObject(
                "SELECT COUNT(*) FROM notifications WHERE recipient_user_id = ?", Integer.class, studentId.toString());
        assertEquals(2, notifCountAfterIncrease, "Increased % absent over total sessions must trigger OnChanged notification");
        assertEquals(3, attendance.listImports().size());

        // Bulk delete removes the chosen imports and their stored rows, but keeps the attendance record.
        java.util.List<UUID> twoImports = attendance.listImports().stream()
                .limit(2).map(item -> UUID.fromString(item.id())).toList();
        assertEquals(2, attendance.deleteImports(twoImports));
        assertEquals(1, attendance.listImports().size());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM attendance_import_rows WHERE import_id IN (?, ?)",
                Integer.class, twoImports.get(0).toString(), twoImports.get(1).toString()));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM student_course_attendance", Integer.class));
        assertThrows(IllegalArgumentException.class, () -> attendance.deleteImports(java.util.List.of()));

        String csvInvalid = """
                Student ID,Semester,Course code,Total sessions,Absent sessions
                ZZNOBODY1,FA25,PRF192,20,2
                SE173012,BADSEM,PRF192,20,2
                SE173012,FA25,NOPE999,20,2
                """;
        MockMultipartFile fileInvalid = new MockMultipartFile(
                "file", "att_invalid.csv", "text/csv", csvInvalid.getBytes(StandardCharsets.UTF_8));
        AttendanceImportPreview previewInvalid = attendance.previewImport(fileInvalid);
        assertEquals(0, previewInvalid.validRows());
        assertEquals(3, previewInvalid.errorRows());
        assertTrue(previewInvalid.rows().get(0).error().contains("Student not found"));
        assertTrue(previewInvalid.rows().get(1).error().contains("Semester not found"));
        assertTrue(previewInvalid.rows().get(2).error().contains("Course not found"));
        assertThrows(IllegalArgumentException.class,
                () -> attendance.confirmImport(UUID.fromString(previewInvalid.importId())));
    }

    @Test
    void previewReturnsSummaryAndPagesRowsByFilterFromStreamedXlsx() throws Exception {
        AdminAttendanceService attendance = new AdminAttendanceService(jdbc);
        UUID semId = UUID.randomUUID();
        UUID catId = UUID.randomUUID();
        jdbc.update("INSERT INTO course_categories (id, code, name) VALUES (?, 'CORE', 'Core')", catId.toString());
        jdbc.update("INSERT INTO courses (id, code, name, credits, category_id) VALUES (?, 'PRF192', 'PF', 3, ?)",
                UUID.randomUUID().toString(), catId.toString());
        jdbc.update("INSERT INTO semesters (id, code, name, start_date, end_date, is_current) "
                + "VALUES (?, 'FA25', 'Fall 2025', '2025-09-01', '2025-12-31', TRUE)", semId.toString());
        for (int i = 0; i < 120; i++) {
            UUID id = UUID.randomUUID();
            jdbc.update("INSERT INTO users (id, email, full_name, status) VALUES (?, ?, 'S', 'ACTIVE')",
                    id.toString(), "s" + i + "@fpt.edu.vn");
            jdbc.update("INSERT INTO students (user_id, student_code) VALUES (?, ?)", id.toString(), "SE17" + (3000 + i));
        }

        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        try (org.apache.poi.xssf.usermodel.XSSFWorkbook wb = new org.apache.poi.xssf.usermodel.XSSFWorkbook()) {
            org.apache.poi.ss.usermodel.Sheet sheet = wb.createSheet("Attendance");
            String[] header = { "Student ID", "Semester", "Course code", "Total sessions", "Absent sessions" };
            org.apache.poi.ss.usermodel.Row h = sheet.createRow(0);
            for (int c = 0; c < header.length; c++) {
                h.createCell(c).setCellValue(header[c]);
            }
            // Rows 2..121 valid (absent 0..5 cycles OK/WARNING/FAIL), row 122 left blank, row 123 unknown student.
            for (int i = 0; i < 120; i++) {
                org.apache.poi.ss.usermodel.Row r = sheet.createRow(i + 1);
                r.createCell(0).setCellValue("SE17" + (3000 + i));
                r.createCell(1).setCellValue("FA25");
                r.createCell(2).setCellValue("PRF192");
                r.createCell(3).setCellValue(20);
                r.createCell(4).setCellValue(i % 6);
            }
            org.apache.poi.ss.usermodel.Row bad = sheet.createRow(122);
            bad.createCell(0).setCellValue("ZZ999999");
            bad.createCell(1).setCellValue("FA25");
            bad.createCell(2).setCellValue("PRF192");
            bad.createCell(3).setCellValue(20);
            bad.createCell(4).setCellValue(1);
            wb.write(out);
        }
        MockMultipartFile file = new MockMultipartFile("file", "att.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", out.toByteArray());

        AttendanceImportPreview preview = attendance.previewImport(file);
        assertEquals(121, preview.totalRows());
        assertEquals(120, preview.validRows());
        assertEquals(1, preview.errorRows());
        // absent 0..5 with 20 sessions, 80% and warn at 3: 0,1,2 OK; 3,4 WARNING; 5 FAIL.
        assertEquals(60, preview.okRows());
        assertEquals(40, preview.warningRows());
        assertEquals(20, preview.failRows());
        assertEquals("ERROR", preview.rowsFilter());
        assertEquals(1, preview.rows().size());
        assertEquals(123, preview.rows().get(0).lineNumber(), "line numbers follow the sheet, blank rows included");

        UUID importId = UUID.fromString(preview.importId());
        var firstPage = attendance.listImportRows(importId, "ALL", 0, 50);
        assertEquals(121, firstPage.totalItems());
        assertEquals(3, firstPage.totalPages());
        assertEquals(50, firstPage.items().size());
        assertEquals(2, firstPage.items().get(0).lineNumber());
        assertEquals(20, firstPage.items().get(0).totalSessions(), "numeric cells are read as whole numbers");
        var lastPage = attendance.listImportRows(importId, "ALL", 2, 50);
        assertEquals(21, lastPage.items().size());
        assertEquals(20, attendance.listImportRows(importId, "fail", 0, 50).totalItems());
        assertEquals(40, attendance.listImportRows(importId, "WARNING", 0, 50).totalItems());
        assertThrows(IllegalArgumentException.class, () -> attendance.listImportRows(importId, "DROP TABLE", 0, 50));

        String csv = attendance.importErrorsCsv(importId);
        assertTrue(csv.startsWith("Student ID,Semester,Course code,Total sessions,Absent sessions,Error\n"));
        assertTrue(csv.contains("ZZ999999,FA25,PRF192,20,1,Student not found: ZZ999999"));
        assertEquals(2, csv.strip().split("\n").length);
    }
}
