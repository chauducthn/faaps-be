package vn.edu.fpt.faaps.advising.service;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import vn.edu.fpt.faaps.appointment.service.AppointmentFeedbackService;

@Service
public class AdminAdvisingAnalyticsService {
    private final JdbcTemplate jdbc;
    private final AdvisingAnalyticsQuery analytics;
    private final AppointmentFeedbackService feedback;

    public AdminAdvisingAnalyticsService(JdbcTemplate jdbc, AdvisingAnalyticsQuery analytics,
            AppointmentFeedbackService feedback) {
        this.jdbc = jdbc; this.analytics = analytics; this.feedback = feedback;
    }

    public List<Map<String, Object>> effectiveness(String semesterId) {
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> advisor : jdbc.queryForList("""
                SELECT a.user_id AS advisorId,u.full_name AS advisorName,u.email
                FROM advisors a JOIN users u ON u.id=a.user_id ORDER BY u.full_name
                """)) {
            String id = String.valueOf(advisor.get("advisorId"));
            Map<String, Object> activity = analytics.activity(id, semesterId);
            List<Map<String, Object>> outcomes = analytics.outcomes(id, semesterId);
            long classified = outcomes.stream().filter(o -> !"INSUFFICIENT_DATA".equals(o.get("outcomeLabel"))).count();
            long improved = outcomes.stream().filter(o -> "IMPROVED".equals(o.get("outcomeLabel"))).count();
            long declined = outcomes.stream().filter(o -> "DECLINED".equals(o.get("outcomeLabel"))).count();
            Map<String, Object> row = new LinkedHashMap<>(advisor);
            for (String key : List.of("totalSessions", "completedSessions", "noShowRate", "averageConfirmHours", "onTimeReportRate"))
                row.put(key, activity.get(key));
            row.put("averageStudentRating", activity.get("averageStudentRating"));
            row.put("improvedRate", classified == 0 ? 0 : improved * 100.0 / classified);
            row.put("declinedRate", classified == 0 ? 0 : declined * 100.0 / classified);
            result.add(row);
        }
        result.sort((a, b) -> Integer.compare(((Number) b.get("completedSessions")).intValue(),
                ((Number) a.get("completedSessions")).intValue()));
        return result;
    }

    public Map<String, Object> advisorDetail(String advisorId, String semesterId) {
        Integer exists = jdbc.queryForObject("SELECT COUNT(*) FROM advisors WHERE user_id=?", Integer.class, advisorId);
        if (exists == null || exists == 0) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Advisor not found");
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("activity", analytics.activity(advisorId, semesterId));
        result.put("outcomes", analytics.outcomes(advisorId, semesterId));
        result.put("sessions", sessions(semesterId, advisorId, null, null, 0, 100).get("content"));
        return result;
    }

    public Map<String, Object> sessions(String semesterId, String advisorId, String mode, String status, int page, int size) {
        if (page < 0 || size < 1 || size > 200) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid pagination");
        StringBuilder where = new StringBuilder(" WHERE 1=1");
        List<Object> args = new ArrayList<>();
        if (semesterId != null && !semesterId.isBlank()) {
            where.append(" AND EXISTS (SELECT 1 FROM semesters sem WHERE sem.id=? AND DATE(s.scheduled_at) BETWEEN sem.start_date AND sem.end_date)");
            args.add(semesterId);
        }
        if (advisorId != null && !advisorId.isBlank()) { where.append(" AND s.advisor_id=?"); args.add(advisorId); }
        if (mode != null && !mode.isBlank()) { where.append(" AND s.consultation_mode=?"); args.add(mode.toUpperCase()); }
        if (status != null && !status.isBlank()) { where.append(" AND s.status=?"); args.add(status.toUpperCase()); }
        String from = " FROM advising_sessions s JOIN users su ON su.id=s.student_id JOIN users au ON au.id=s.advisor_id";
        Long total = jdbc.queryForObject("SELECT COUNT(*)" + from + where, Long.class, args.toArray());
        List<Object> pageArgs = new ArrayList<>(args);
        pageArgs.add(size); pageArgs.add(page * size);
        List<Map<String, Object>> content = jdbc.queryForList("""
                SELECT s.id,s.scheduled_at AS scheduledAt,s.status,s.consultation_mode AS consultationMode,
                       s.student_id AS studentId,su.full_name AS studentName,
                       s.advisor_id AS advisorId,au.full_name AS advisorName,
                       (SELECT overall FROM appointment_ratings WHERE session_id=s.id AND rater_role='STUDENT') AS studentRating,
                       (SELECT overall FROM appointment_ratings WHERE session_id=s.id AND rater_role='ADVISOR') AS advisorRating
                """ + from + where + " ORDER BY s.scheduled_at DESC LIMIT ? OFFSET ?", pageArgs.toArray());
        long count = total == null ? 0 : total;
        return Map.of("content", content, "totalElements", count, "page", page, "size", size,
                "totalPages", (count + size - 1) / size);
    }

    public Map<String, Object> detail(String id) {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT s.id,s.student_id AS studentId,s.advisor_id AS advisorId,
                       su.full_name AS studentName,au.full_name AS advisorName,
                       s.scheduled_at AS scheduledAt,s.ended_at AS endedAt,s.status,
                       s.consultation_mode AS consultationMode,s.agenda,s.meeting_link AS meetingLink,s.location
                FROM advising_sessions s JOIN users su ON su.id=s.student_id JOIN users au ON au.id=s.advisor_id
                WHERE s.id=?
                """, id);
        if (rows.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Appointment not found");
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("session", rows.get(0));
        result.put("report", feedback.reportForAdmin(java.util.UUID.fromString(id)));
        result.put("ratings", feedback.ratingRows(java.util.UUID.fromString(id)));
        result.put("messages", jdbc.queryForList("""
                SELECT m.id,m.sender_role AS senderRole,m.content,m.created_at AS createdAt,u.full_name AS senderName
                FROM appointment_messages m LEFT JOIN users u ON u.id=m.sender_user_id
                WHERE m.session_id=? ORDER BY m.created_at
                """, id));
        return result;
    }

    public byte[] export(String semesterId) {
        try (XSSFWorkbook workbook = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            var advisors = workbook.createSheet("Advisors");
            writeSheet(advisors, effectiveness(semesterId), List.of("advisorName", "email", "totalSessions",
                    "completedSessions", "averageStudentRating", "improvedRate", "declinedRate", "onTimeReportRate"));
            var sessions = workbook.createSheet("Sessions");
            List<Map<String, Object>> allSessions = new ArrayList<>();
            for (int page = 0; ; page++) {
                Map<String, Object> batch = this.sessions(semesterId, null, null, null, page, 200);
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> content = (List<Map<String, Object>>) batch.get("content");
                allSessions.addAll(content);
                if (page + 1 >= ((Number) batch.get("totalPages")).longValue()) break;
            }
            writeSheet(sessions, allSessions,
                    List.of("scheduledAt", "studentName", "advisorName", "consultationMode", "status", "studentRating", "advisorRating"));
            var outcomes = workbook.createSheet("Student outcomes");
            List<Map<String, Object>> allOutcomes = new ArrayList<>();
            for (Map<String, Object> advisor : effectiveness(semesterId))
                allOutcomes.addAll(analytics.outcomes(String.valueOf(advisor.get("advisorId")), semesterId));
            writeSheet(outcomes, allOutcomes, List.of("studentName", "studentCode", "semesterGpa", "nextSemesterGpa",
                    "gpaDelta", "academicStanding", "nextAcademicStanding", "outcomeLabel"));
            workbook.write(out);
            return out.toByteArray();
        } catch (IOException ex) { throw new IllegalStateException("Could not export advising analytics", ex); }
    }

    private void writeSheet(org.apache.poi.ss.usermodel.Sheet sheet, List<Map<String, Object>> rows, List<String> keys) {
        Row header = sheet.createRow(0);
        for (int column = 0; column < keys.size(); column++) header.createCell(column).setCellValue(keys.get(column));
        for (int index = 0; index < rows.size(); index++) {
            Row row = sheet.createRow(index + 1);
            for (int column = 0; column < keys.size(); column++) {
                Object value = rows.get(index).get(keys.get(column));
                row.createCell(column).setCellValue(value == null ? "" : String.valueOf(value));
            }
        }
    }
}
