package vn.edu.fpt.faaps.ai.controller;

import vn.edu.fpt.faaps.ai.service.StudentAiService;

import jakarta.validation.Valid;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import vn.edu.fpt.faaps.auth.model.AuthSession;
import vn.edu.fpt.faaps.ai.dto.StudentAiDtos.AiChatMessageDto;
import vn.edu.fpt.faaps.ai.dto.StudentAiDtos.AiConversationDto;
import vn.edu.fpt.faaps.ai.dto.StudentAiDtos.AiMessageFeedbackDto;
import vn.edu.fpt.faaps.ai.dto.StudentAiDtos.CreateAiConversationDto;
import vn.edu.fpt.faaps.ai.dto.StudentAiDtos.GenerateRoadmapDto;
import vn.edu.fpt.faaps.ai.dto.StudentAiDtos.GraduationOutlookDto;
import vn.edu.fpt.faaps.ai.dto.StudentAiDtos.RoadmapVersionsDto;
import vn.edu.fpt.faaps.ai.dto.StudentAiDtos.SaveCustomRoadmapDto;
import vn.edu.fpt.faaps.ai.dto.StudentAiDtos.SelectRoadmapVersionDto;
import vn.edu.fpt.faaps.ai.dto.StudentAiDtos.SendAiMessageDto;
import vn.edu.fpt.faaps.ai.dto.StudentAiDtos.SendAiMessageResultDto;
import vn.edu.fpt.faaps.ai.dto.StudentAiDtos.StudyRoadmapDto;

@RestController
@RequestMapping({"/api/student/ai", "/student/ai"})
public class StudentAiController {

    /**
     * Writes the streamed events. The application's own mapper is Jackson 3 and not injectable as this type; the
     * message DTOs hold their dates as ISO strings, so the JSON is the same as the REST responses.
     */
    private static final com.fasterxml.jackson.databind.ObjectMapper JSON = new com.fasterxml.jackson.databind.ObjectMapper()
            .findAndRegisterModules()
            .disable(com.fasterxml.jackson.databind.SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    private final StudentAiService studentAiService;

    public StudentAiController(StudentAiService studentAiService) {
        this.studentAiService = studentAiService;
    }

    /**
     * Sends a message and streams the answer as server-sent events while the model writes it:
     * {@code delta} ({"text": "..."}) for each piece, {@code reset} when the text so far must be discarded,
     * then {@code done} with the saved question and answer (as {@code POST /messages} returns them), or
     * {@code error} ({"message": "..."}). Written on the request thread and flushed per event, so proxies pass
     * each piece on at once (nginx is told not to buffer).
     */
    @PostMapping(value = "/conversations/{id}/messages/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public void streamMessage(
            @PathVariable UUID id,
            @AuthenticationPrincipal AuthSession student,
            @Valid @RequestBody SendAiMessageDto body,
            jakarta.servlet.http.HttpServletResponse response) throws java.io.IOException {
        response.setContentType(MediaType.TEXT_EVENT_STREAM_VALUE);
        response.setCharacterEncoding("UTF-8");
        response.setHeader("Cache-Control", "no-cache");
        response.setHeader("X-Accel-Buffering", "no");
        java.io.PrintWriter out = response.getWriter();
        java.util.function.BiConsumer<String, Object> send = (event, data) -> {
            try {
                out.write("event: " + event + "\ndata: " + JSON.writeValueAsString(data) + "\n\n");
                out.flush();
                response.flushBuffer();
            } catch (Exception ignored) {
                // The student closed the chat: the answer is still saved.
            }
        };
        try {
            var result = studentAiService.sendMessageStreaming(id, student.id(), body,
                    piece -> send.accept(piece == null ? "reset" : "delta", piece == null ? Map.of() : Map.of("text", piece)));
            send.accept("done", result);
        } catch (Exception ex) {
            String message = ex instanceof org.springframework.web.server.ResponseStatusException rse && rse.getReason() != null
                    ? rse.getReason() : ex.getMessage() == null ? "Unable to send the message." : ex.getMessage();
            send.accept("error", Map.of("message", message));
        }
    }

    @GetMapping("/conversations")
    public List<AiConversationDto> listConversations(@AuthenticationPrincipal AuthSession student) {
        return studentAiService.listConversations(student.id());
    }

    @DeleteMapping("/conversations/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deleteConversation(@PathVariable UUID id, @AuthenticationPrincipal AuthSession student) {
        studentAiService.deleteConversation(id, student.id());
    }

    @PostMapping("/conversations")
    @ResponseStatus(HttpStatus.CREATED)
    public AiConversationDto createConversation(
            @AuthenticationPrincipal AuthSession student,
            @RequestBody(required = false) CreateAiConversationDto dto) {
        return studentAiService.createConversation(student.id(), dto != null ? dto : new CreateAiConversationDto(null));
    }

    @GetMapping("/conversations/{id}/messages")
    public List<AiChatMessageDto> getMessages(
            @PathVariable UUID id,
            @AuthenticationPrincipal AuthSession student) {
        return studentAiService.getMessages(id, student.id());
    }

    @PostMapping("/conversations/{id}/messages")
    public SendAiMessageResultDto sendMessage(
            @PathVariable UUID id,
            @AuthenticationPrincipal AuthSession student,
            @Valid @RequestBody SendAiMessageDto body) {
        return studentAiService.sendMessage(id, student.id(), body);
    }

    /** Applies a roadmap change the AI advisor proposed: it becomes the student's custom roadmap. */
    @PostMapping("/proposals/{id}/apply")
    public vn.edu.fpt.faaps.ai.dto.StudentAiDtos.AiPlanProposalDto applyProposal(
            @PathVariable String id, @AuthenticationPrincipal AuthSession student) {
        return studentAiService.applyProposal(student.id(), id);
    }

    @PostMapping("/proposals/{id}/dismiss")
    public vn.edu.fpt.faaps.ai.dto.StudentAiDtos.AiPlanProposalDto dismissProposal(
            @PathVariable String id, @AuthenticationPrincipal AuthSession student) {
        return studentAiService.dismissProposal(student.id(), id);
    }

    @PostMapping(value = "/conversations/{id}/messages/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public SendAiMessageResultDto sendMessageWithAttachment(
            @PathVariable UUID id,
            @AuthenticationPrincipal AuthSession student,
            @RequestParam(value = "content", required = false, defaultValue = "") String content,
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "currentPage", required = false) String currentPage) {
        return studentAiService.sendMessageWithAttachment(id, student.id(), content, file, currentPage);
    }

    @PatchMapping("/messages/{id}/feedback")
    public Map<String, Boolean> sendFeedback(
            @PathVariable UUID id,
            @AuthenticationPrincipal AuthSession student,
            @Valid @RequestBody AiMessageFeedbackDto feedbackDto) {
        studentAiService.sendFeedback(id, student.id(), feedbackDto);
        return Map.of("updated", true);
    }

    @GetMapping("/roadmap")
    public StudyRoadmapDto getRoadmap(@AuthenticationPrincipal AuthSession student) {
        return studentAiService.getRoadmap(student.id());
    }

    @PostMapping("/roadmap")
    public StudyRoadmapDto generateRoadmap(
            @AuthenticationPrincipal AuthSession student,
            @RequestBody(required = false) GenerateRoadmapDto dto) {
        return studentAiService.generateRoadmap(student.id(), dto != null ? dto : new GenerateRoadmapDto(null, null));
    }

    /** The graduation terms the student can reach, for the goal form. */
    @GetMapping("/roadmap/graduation-outlook")
    public GraduationOutlookDto getGraduationOutlook(@AuthenticationPrincipal AuthSession student) {
        return studentAiService.graduationOutlook(student.id());
    }

    /** The SYSTEM, AI and CUSTOM roadmap versions, and the one the student follows. */
    @GetMapping("/roadmap/versions")
    public RoadmapVersionsDto getRoadmapVersions(@AuthenticationPrincipal AuthSession student) {
        return studentAiService.roadmapVersions(student.id());
    }

    /** Rebuilds the system plan for the given goals, then asks the AI to improve it. */
    @PostMapping("/roadmap/ai")
    public StudyRoadmapDto generateAiRoadmap(
            @AuthenticationPrincipal AuthSession student,
            @RequestBody(required = false) GenerateRoadmapDto dto) {
        return studentAiService.generateAiRoadmap(student.id(), dto != null ? dto : new GenerateRoadmapDto(null, null));
    }

    @PutMapping("/roadmap/custom")
    public StudyRoadmapDto saveCustomRoadmap(
            @AuthenticationPrincipal AuthSession student,
            @RequestBody SaveCustomRoadmapDto dto) {
        return studentAiService.saveCustomRoadmap(student.id(), dto);
    }

    @PutMapping("/roadmap/active")
    public RoadmapVersionsDto selectRoadmapVersion(
            @AuthenticationPrincipal AuthSession student,
            @RequestBody SelectRoadmapVersionDto dto) {
        return studentAiService.selectRoadmapVersion(student.id(), dto == null ? null : dto.kind());
    }
}


