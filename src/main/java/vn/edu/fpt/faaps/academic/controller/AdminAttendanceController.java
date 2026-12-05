package vn.edu.fpt.faaps.academic.controller;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;
import vn.edu.fpt.faaps.academic.service.AdminAttendanceService;
import vn.edu.fpt.faaps.academic.service.AdminAttendanceService.AttendanceImportHistoryItem;
import vn.edu.fpt.faaps.academic.service.AdminAttendanceService.AttendanceImportPreview;
import vn.edu.fpt.faaps.academic.service.AdminAttendanceService.AttendanceImportRowPage;
import vn.edu.fpt.faaps.academic.service.AdminAttendanceService.AttendanceRecordItem;
import vn.edu.fpt.faaps.academic.service.AdminAttendanceService.AttendanceRecordPage;
import vn.edu.fpt.faaps.academic.service.AdminAttendanceService.AttendanceRule;
import vn.edu.fpt.faaps.academic.service.AdminAttendanceService.CourseAttendanceOverride;
import vn.edu.fpt.faaps.common.dto.ApiError;

@RestController
@RequestMapping({"/api/admin/attendance", "/admin/attendance"})
public class AdminAttendanceController {
    private final AdminAttendanceService attendance;

    public AdminAttendanceController(AdminAttendanceService attendance) {
        this.attendance = attendance;
    }

    @GetMapping("/config/default")
    public AttendanceRule getDefaultRule() {
        return attendance.getDefaultRule();
    }

    @PutMapping("/config/default")
    public AttendanceRule saveDefaultRule(@RequestBody AttendanceRule rule) {
        return attendance.saveDefaultRule(rule);
    }

    @GetMapping("/config")
    public List<CourseAttendanceOverride> listOverrides() {
        return attendance.listOverrides();
    }

    @PutMapping("/config/{courseId}")
    public CourseAttendanceOverride saveOverride(
            @PathVariable UUID courseId,
            @RequestBody AttendanceRule rule) {
        return attendance.saveOverride(courseId, rule);
    }

    @DeleteMapping("/config/{courseId}")
    public ResponseEntity<Map<String, Object>> removeOverride(@PathVariable UUID courseId) {
        attendance.removeOverride(courseId);
        return ResponseEntity.ok(Map.of("success", true, "message", "Course attendance override removed"));
    }

    @PostMapping(value = "/imports/preview", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public AttendanceImportPreview previewImport(@RequestPart("file") MultipartFile file) throws IOException {
        return attendance.previewImport(file);
    }

    @GetMapping("/imports/{id}/rows")
    public AttendanceImportRowPage listImportRows(
            @PathVariable UUID id,
            @RequestParam(defaultValue = "ALL") String filter,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "50") int size) {
        return attendance.listImportRows(id, filter, page, size);
    }

    @GetMapping(value = "/imports/{id}/errors.csv", produces = "text/csv")
    public ResponseEntity<byte[]> importErrorsCsv(@PathVariable UUID id) {
        // The BOM lets Excel open the Vietnamese text as UTF-8.
        byte[] body = ("\uFEFF" + attendance.importErrorsCsv(id)).getBytes(StandardCharsets.UTF_8);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"attendance-errors.csv\"")
                .contentType(new MediaType("text", "csv", StandardCharsets.UTF_8))
                .body(body);
    }

    @PostMapping("/imports/{id}/confirm")
    public AttendanceImportHistoryItem confirmImport(@PathVariable UUID id) {
        return attendance.confirmImport(id);
    }

    public record BulkDeleteImportsRequest(List<UUID> ids) {
    }

    @PostMapping("/imports/bulk-delete")
    public Map<String, Object> bulkDeleteImports(@RequestBody BulkDeleteImportsRequest request) {
        int deleted = attendance.deleteImports(request == null ? null : request.ids());
        return Map.of("success", true, "deletedCount", deleted);
    }

    @GetMapping("/imports")
    public List<AttendanceImportHistoryItem> listImports() {
        return attendance.listImports();
    }

    @PostMapping("/records/bulk-delete")
    public Map<String, Object> bulkDeleteRecords(@RequestBody BulkDeleteImportsRequest request) {
        int deleted = attendance.deleteRecords(request == null ? null : request.ids());
        return Map.of("success", true, "deletedCount", deleted);
    }

    @GetMapping("/records")
    public AttendanceRecordPage listRecords(
            @RequestParam(required = false) String search,
            @RequestParam(required = false) String semester,
            @RequestParam(required = false) String result,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "15") int size) {
        return attendance.listRecords(search, semester, result, page, size);
    }

    @GetMapping("/records/student/{studentId}")
    public List<AttendanceRecordItem> listStudentRecords(@PathVariable UUID studentId) {
        return attendance.listStudentRecords(studentId);
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<ApiError> invalid(IllegalArgumentException exception) {
        return ResponseEntity.badRequest().body(ApiError.of("INVALID_REQUEST", exception.getMessage()));
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<ApiError> statusException(ResponseStatusException exception) {
        String code = exception.getStatusCode().value() == 404 ? "NOT_FOUND" : "INVALID_REQUEST";
        return ResponseEntity.status(exception.getStatusCode())
                .body(ApiError.of(code, exception.getReason()));
    }
}
