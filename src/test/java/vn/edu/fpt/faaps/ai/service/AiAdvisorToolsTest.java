package vn.edu.fpt.faaps.ai.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.server.ResponseStatusException;
import vn.edu.fpt.faaps.ai.dto.StudentAiDtos.GenerateRoadmapDto;
import vn.edu.fpt.faaps.ai.dto.StudentAiDtos.SendAiMessageDto;
import vn.edu.fpt.faaps.ai.dto.StudentAiDtos.StudyRoadmapDto;

/** The advisor proposes a roadmap change through a tool; nothing changes until the student applies it. */
class AiAdvisorToolsTest {
    private JdbcTemplate jdbc;
    private UUID studentId;
    private String toolArgs;
    private StudentAiService service;
    private Object lastToolResult;

    @BeforeEach
    void setUp() {
        StudentAiTestSupport.Fixture fixture = StudentAiTestSupport.createFixture();
        jdbc = fixture.jdbc();
        studentId = fixture.studentId();
        GeminiGateway stub = new GeminiGateway("", new ObjectMapper()) {
            @Override
            Reply generate(Request request) {
                return new Reply("plain", false, 1, 1);
            }

            @Override
            Reply generateWithTools(Request request, List<ToolSpec> tools, ToolHandler handler,
                    java.util.function.Consumer<String> onDelta) {
                if (toolArgs != null) {
                    try {
                        lastToolResult = handler.call("propose_roadmap_change", new ObjectMapper().readTree(toolArgs));
                    } catch (Exception ex) {
                        throw new IllegalStateException(ex);
                    }
                }
                return new Reply("Here is the change, press Apply to use it.", false, 5, 5);
            }
        };
        service = new StudentAiService(jdbc, stub);
    }

    @Test
    void aProposedChangeIsShownThenAppliedOnlyWhenTheStudentConfirms() {
        StudyRoadmapDto system = service.generateRoadmap(studentId, new GenerateRoadmapDto(null, 20));
        String start = system.semesters().get(0).semesterCode();
        String later = StudentRoadmapArranger.termAt(start, system.semesters().size() + 1);
        String course = system.semesters().get(system.semesters().size() - 1).courses().get(0).courseCode();
        toolArgs = "{\"summary\":\"Move " + course + " later\",\"moves\":[{\"course_code\":\"" + course
                + "\",\"term\":\"" + later + "\"},{\"course_code\":\"XYZ999\",\"term\":\"" + later + "\"}]}";

        var conversation = service.createConversation(studentId, null);
        var result = service.sendMessage(UUID.fromString(conversation.id()), studentId,
                new SendAiMessageDto("Kỳ sau mình chỉ muốn học nhẹ thôi"));

        var proposal = result.assistantMessage().proposal();
        assertNotNull(proposal, String.valueOf(lastToolResult));
        assertEquals("PENDING", proposal.status());
        assertTrue(proposal.changes().get(0).contains(course + " ") && proposal.changes().get(0).endsWith(later));
        assertEquals("SYSTEM", service.roadmapVersions(studentId).activeKind(), "Nothing changes before Apply");
        assertTrue(lastToolResult.toString().contains("XYZ999"), "Unknown courses are reported back to the model");

        var reloaded = service.getMessages(UUID.fromString(conversation.id()), studentId);
        assertEquals(proposal.id(), reloaded.get(reloaded.size() - 1).proposal().id());

        var applied = service.applyProposal(studentId, proposal.id());
        assertEquals("APPLIED", applied.status());
        var versions = service.roadmapVersions(studentId);
        assertEquals("CUSTOM", versions.activeKind());
        assertTrue(versions.custom().semesters().stream().anyMatch(s -> s.semesterCode().equals(later)
                && s.courses().stream().anyMatch(c -> c.courseCode().equals(course))));
        assertThrows(ResponseStatusException.class, () -> service.applyProposal(studentId, proposal.id()));
    }

    @Test
    void aStudentCannotApplySomeoneElsesProposal() {
        service.generateRoadmap(studentId, new GenerateRoadmapDto(null, 20));
        toolArgs = null;
        assertThrows(ResponseStatusException.class, () -> service.applyProposal(UUID.randomUUID(), "missing"));
        assertFalse(service.roadmapVersions(studentId).activeKind().equals("CUSTOM"));
    }
}
