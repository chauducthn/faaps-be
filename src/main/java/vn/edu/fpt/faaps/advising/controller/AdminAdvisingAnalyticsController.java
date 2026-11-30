package vn.edu.fpt.faaps.advising.controller;

import java.util.List;
import java.util.Map;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import vn.edu.fpt.faaps.advising.service.AdminAdvisingAnalyticsService;

@RestController
@RequestMapping("/api/admin/advising-reports")
public class AdminAdvisingAnalyticsController {
    private final AdminAdvisingAnalyticsService reports;
    public AdminAdvisingAnalyticsController(AdminAdvisingAnalyticsService reports) { this.reports = reports; }

    @GetMapping("/advisor-effectiveness")
    public List<Map<String, Object>> effectiveness(@RequestParam(required = false) String semesterId) {
        return reports.effectiveness(semesterId);
    }

    @GetMapping("/advisor-effectiveness/{advisorId}")
    public Map<String, Object> advisorDetail(@PathVariable String advisorId,
            @RequestParam(required = false) String semesterId) {
        return reports.advisorDetail(advisorId, semesterId);
    }

    @GetMapping("/sessions")
    public Map<String, Object> sessions(@RequestParam(required = false) String semesterId,
            @RequestParam(required = false) String advisorId, @RequestParam(required = false) String mode,
            @RequestParam(required = false) String status, @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "25") int size) {
        return reports.sessions(semesterId, advisorId, mode, status, page, size);
    }

    @GetMapping("/export.xlsx")
    public ResponseEntity<byte[]> export(@RequestParam(required = false) String semesterId) {
        return ResponseEntity.ok().header(HttpHeaders.CONTENT_DISPOSITION,
                "attachment; filename=faaps-advising-effectiveness.xlsx")
                .contentType(MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"))
                .body(reports.export(semesterId));
    }
}
