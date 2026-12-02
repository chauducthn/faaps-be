package vn.edu.fpt.faaps.ai.service;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class AppointmentChatAiServicePlaceholderTest {

    @Test
    void treatsBareProviderMarkersAndEmptyTextAsPlaceholders() {
        assertTrue(AppointmentChatAiService.isPlaceholderReply("[multimodal]"));
        assertTrue(AppointmentChatAiService.isPlaceholderReply("  [MultiModal]\n"));
        assertTrue(AppointmentChatAiService.isPlaceholderReply("[image]"));
        assertTrue(AppointmentChatAiService.isPlaceholderReply("[tool_call]"));
        assertTrue(AppointmentChatAiService.isPlaceholderReply(""));
        assertTrue(AppointmentChatAiService.isPlaceholderReply("   "));
        assertTrue(AppointmentChatAiService.isPlaceholderReply(null));
    }

    @Test
    void keepsRealAnswersEvenWhenTheyContainBrackets() {
        assertFalse(AppointmentChatAiService.isPlaceholderReply("Take [SWP391] next term."));
        assertFalse(AppointmentChatAiService.isPlaceholderReply("[1] PRF192 then [2] PRO192"));
        assertFalse(AppointmentChatAiService.isPlaceholderReply("Dạ, em chào thầy ạ."));
        assertFalse(AppointmentChatAiService.isPlaceholderReply("[a very long bracketed sentence that is a real reply]"));
        assertFalse(AppointmentChatAiService.isPlaceholderReply("[SE1801]"));
    }
}
