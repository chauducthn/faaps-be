package vn.edu.fpt.faaps.notification.controller;

import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import vn.edu.fpt.faaps.auth.model.AuthSession;
import vn.edu.fpt.faaps.common.dto.ApiError;
import vn.edu.fpt.faaps.notification.service.MobileDeviceService;

@RestController
@RequestMapping("/api/student/devices")
public class StudentDeviceController {
    private final MobileDeviceService devices;

    public StudentDeviceController(MobileDeviceService devices) {
        this.devices = devices;
    }

    @PostMapping
    public Map<String, Boolean> register(@AuthenticationPrincipal AuthSession session,
            @RequestBody DeviceRequest body) {
        devices.register(session.id(), body.token(), body.platform());
        return Map.of("registered", true);
    }

    /** POST rather than DELETE so the token travels in the body, not in a logged URL. */
    @PostMapping("/unregister")
    public Map<String, Boolean> unregister(@AuthenticationPrincipal AuthSession session,
            @RequestBody DeviceRequest body) {
        devices.unregister(session.id(), body.token());
        return Map.of("registered", false);
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<ApiError> invalid(IllegalArgumentException exception) {
        return ResponseEntity.badRequest().body(ApiError.of("INVALID_REQUEST", exception.getMessage()));
    }

    public record DeviceRequest(String token, String platform) {
    }
}
