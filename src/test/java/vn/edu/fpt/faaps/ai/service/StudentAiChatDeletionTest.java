package vn.edu.fpt.faaps.ai.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;
import vn.edu.fpt.faaps.ai.dto.StudentAiDtos.SendAiMessageDto;

class StudentAiChatDeletionTest {

    @Test
    void deletingAChatRemovesItAndItsMessages() {
        var fixture = StudentAiTestSupport.createFixture();
        var service = fixture.service();
        UUID student = fixture.studentId();
        var conversation = service.createConversation(student, null);
        UUID id = UUID.fromString(conversation.id());
        service.sendMessage(id, student, new SendAiMessageDto("Hello"));

        service.deleteConversation(id, student);

        assertTrue(service.listConversations(student).isEmpty());
        assertEquals(0, fixture.jdbc().queryForObject(
                "SELECT COUNT(*) FROM ai_messages WHERE conversation_id = ?", Integer.class, id.toString()));
        assertThrows(ResponseStatusException.class, () -> service.getMessages(id, student));
    }

    @Test
    void aReportedChatIsOnlyHiddenSoAdminsKeepTheEvidence() {
        var fixture = StudentAiTestSupport.createFixture();
        var service = fixture.service();
        UUID student = fixture.studentId();
        var conversation = service.createConversation(student, null);
        UUID id = UUID.fromString(conversation.id());
        service.sendMessage(id, student, new SendAiMessageDto("Hello"));
        fixture.jdbc().execute("CREATE TABLE IF NOT EXISTS ai_response_reports (id VARCHAR(36), conversation_id VARCHAR(36))");
        fixture.jdbc().update("INSERT INTO ai_response_reports VALUES ('r1', ?)", id.toString());

        service.deleteConversation(id, student);

        assertTrue(service.listConversations(student).isEmpty());
        assertEquals(2, fixture.jdbc().queryForObject(
                "SELECT COUNT(*) FROM ai_messages WHERE conversation_id = ?", Integer.class, id.toString()));
    }

    @Test
    void aStudentCannotDeleteSomeoneElsesChat() {
        var fixture = StudentAiTestSupport.createFixture();
        var conversation = fixture.service().createConversation(fixture.studentId(), null);
        fixture.service().sendMessage(UUID.fromString(conversation.id()), fixture.studentId(),
                new SendAiMessageDto("Hello"));
        assertThrows(ResponseStatusException.class,
                () -> fixture.service().deleteConversation(UUID.fromString(conversation.id()), UUID.randomUUID()));
        assertEquals(1, fixture.service().listConversations(fixture.studentId()).size());
    }

    @Test
    void aNewChatWithoutMessagesIsNotHistory() {
        var fixture = StudentAiTestSupport.createFixture();
        fixture.service().createConversation(fixture.studentId(), null);
        assertTrue(fixture.service().listConversations(fixture.studentId()).isEmpty());
    }
}
