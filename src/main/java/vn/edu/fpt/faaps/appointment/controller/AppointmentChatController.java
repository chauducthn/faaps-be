package vn.edu.fpt.faaps.appointment.controller;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import vn.edu.fpt.faaps.appointment.service.AppointmentChatService;
import vn.edu.fpt.faaps.appointment.service.AppointmentChatService.Message;
import vn.edu.fpt.faaps.auth.model.AuthSession;

@RestController
@RequestMapping("/api/{role}/appointments/{id}/messages")
public class AppointmentChatController {
    private final AppointmentChatService chat;

    public AppointmentChatController(AppointmentChatService chat) { this.chat = chat; }

    @GetMapping
    public List<Message> messages(@PathVariable UUID id, @PathVariable String role,
            @AuthenticationPrincipal AuthSession user) {
        if ("admin".equalsIgnoreCase(role)) {
            if (!"ADMIN".equalsIgnoreCase(user.role())) {
                throw new org.springframework.web.server.ResponseStatusException(
                        org.springframework.http.HttpStatus.FORBIDDEN, "Only administrators can read this transcript");
            }
            return chat.messagesForAdmin(id);
        }
        return chat.messages(id, user.id(), role);
    }

    @PostMapping
    public Message send(@PathVariable UUID id, @PathVariable String role, @RequestBody MessageInput body,
            @AuthenticationPrincipal AuthSession user) {
        return chat.send(id, user.id(), role, body.content());
    }

    @GetMapping("/status")
    public Map<String, Object> status(@PathVariable UUID id, @PathVariable String role,
            @AuthenticationPrincipal AuthSession user) {
        return chat.status(id, user.id(), role);
    }

    @PostMapping("/typing")
    public void typing(@PathVariable UUID id, @PathVariable String role, @RequestBody(required = false) TypingInput body,
            @AuthenticationPrincipal AuthSession user) {
        chat.notifyTyping(id, user.id(), role, body != null && body.typing());
    }

    public record MessageInput(String content) {}
    public record TypingInput(boolean typing) {}
}
