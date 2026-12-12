package vn.edu.fpt.faaps.auth.controller;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.CookieValue;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import vn.edu.fpt.faaps.auth.dto.AdminLoginRequest;
import vn.edu.fpt.faaps.auth.exception.AuthUnavailableException;
import vn.edu.fpt.faaps.auth.model.AuthSession;
import vn.edu.fpt.faaps.auth.service.AuthPasswordService;
import vn.edu.fpt.faaps.auth.service.AuthRefreshTokenService;
import vn.edu.fpt.faaps.auth.service.AuthService;
import vn.edu.fpt.faaps.auth.service.MobileLoginCodeStore;
import vn.edu.fpt.faaps.notification.service.MobileDeviceService;

@RestController
@RequestMapping("/api/auth")
public class AuthController {
    private final AuthService authService;
    private final SecurityContextRepository securityContextRepository;
    private final AuthRefreshTokenService refreshTokens;
    private final AuthPasswordService passwordService;
    private final MobileLoginCodeStore mobileCodes;
    private MobileDeviceService mobileDevices;
    private static final Logger log = LoggerFactory.getLogger(AuthController.class);

    public AuthController(AuthService authService, SecurityContextRepository securityContextRepository,
            AuthRefreshTokenService refreshTokens) {
        this(authService, securityContextRepository, refreshTokens, null);
    }

    public AuthController(AuthService authService, SecurityContextRepository securityContextRepository,
            AuthRefreshTokenService refreshTokens, AuthPasswordService passwordService) {
        this(authService, securityContextRepository, refreshTokens, passwordService, new MobileLoginCodeStore());
    }

    @Autowired
    public AuthController(AuthService authService, SecurityContextRepository securityContextRepository,
            AuthRefreshTokenService refreshTokens, AuthPasswordService passwordService,
            MobileLoginCodeStore mobileCodes) {
        this.mobileCodes = mobileCodes;
        this.authService = authService;
        this.securityContextRepository = securityContextRepository;
        this.refreshTokens = refreshTokens;
        this.passwordService = passwordService;
    }

    @Autowired(required = false)
    void setMobileDevices(MobileDeviceService mobileDevices) {
        this.mobileDevices = mobileDevices;
    }

    /** Phones signed out by a password change must stop receiving notifications. */
    private void forgetDevices(String userId) {
        if (mobileDevices == null || userId == null) {
            return;
        }
        try {
            mobileDevices.removeAllForUser(userId);
        } catch (DataAccessException exception) {
            // The password is already changed; a missing push table must not turn that into an error.
            log.warn("Could not remove the mobile devices of a user ({})", exception.getClass().getSimpleName());
        }
    }

    @GetMapping("/csrf")
    public Map<String, String> csrf(HttpServletRequest request) {
        CsrfToken token = (CsrfToken) request.getAttribute(CsrfToken.class.getName());
        return Map.of("headerName", token.getHeaderName(), "token", token.getToken());
    }

    @PostMapping("/admin/login")
    public AuthSession adminLogin(@Valid @RequestBody AdminLoginRequest credentials,
            HttpServletRequest request, HttpServletResponse response) {
        return startSession(authService.loginAdmin(credentials.email(), credentials.password()), request, response);
    }

    /**
     * Email + password sign-in for Admin and for students who registered with a
     * password.
     */
    @PostMapping("/login")
    public AuthSession login(@Valid @RequestBody AdminLoginRequest credentials,
            HttpServletRequest request, HttpServletResponse response) {
        return startSession(authService.login(credentials.email(), credentials.password()), request, response);
    }

    /** Second step of the mobile Google sign-in: trades the one-time code for a session. */
    @PostMapping("/mobile/exchange")
    public AuthSession mobileExchange(@RequestBody MobileExchangeRequest body,
            HttpServletRequest request, HttpServletResponse response) {
        UUID userId = mobileCodes.redeem(body.code(), body.verifier());
        return startSession(authService.sessionFor(userId), request, response);
    }

    @PostMapping("/refresh")
    public ResponseEntity<AuthSession> refresh(
            @CookieValue(name = AuthRefreshTokenService.COOKIE_NAME, required = false) String refreshToken,
            HttpServletRequest request, HttpServletResponse response) {
        try {
            UUID userId = refreshTokens.userIdFor(refreshToken);
            AuthSession session = authService.sessionFor(userId);
            String rotatedToken = refreshTokens.rotate(refreshToken, userId, request);
            establishSecurityContext(session, request, response);
            refreshTokens.writeCookie(response, rotatedToken);
            response.setHeader("Cache-Control", "no-store");
            return ResponseEntity.ok(session);
        } catch (AuthRefreshTokenService.InvalidRefreshTokenException | AuthenticationException exception) {
            refreshTokens.revoke(refreshToken);
            refreshTokens.clearCookie(response);
            throw new AuthRefreshTokenService.InvalidRefreshTokenException();
        }
    }

    @GetMapping("/me")
    public AuthSession me(@AuthenticationPrincipal AuthSession session) {
        return session;
    }

    @PostMapping("/forgot-password")
    public Map<String, Object> forgotPassword(@Valid @RequestBody ForgotPasswordRequest body,
            HttpServletRequest request) {
        AuthPasswordService passwords = requirePasswordService();
        AuthPasswordService.ForgotPasswordResult result = "mobile".equals(body.client())
                ? passwords.forgotPassword(body.email(), request.getRemoteAddr(), true)
                : passwords.forgotPassword(body.email(), request.getRemoteAddr());
        return Map.of("success", result.success(), "message", result.message());
    }

    @GetMapping("/reset-password/validate")
    public Map<String, Object> validateResetToken(@RequestParam(name = "token", defaultValue = "") String token) {
        boolean valid = requirePasswordService().isResetTokenValid(token);
        return Map.of("valid", valid);
    }

    @PostMapping("/reset-password")
    public Map<String, Object> resetPassword(@Valid @RequestBody ResetPasswordRequest body) {
        String userId = requirePasswordService().resetPassword(body.token(), body.newPassword());
        forgetDevices(userId);
        return Map.of("success", true, "message", "Password has been reset successfully");
    }

    @PostMapping("/change-password")
    public Map<String, Object> changePassword(@AuthenticationPrincipal AuthSession session,
            @Valid @RequestBody ChangePasswordRequest body,
            @CookieValue(name = AuthRefreshTokenService.COOKIE_NAME, required = false) String refreshToken,
            HttpServletRequest request, HttpServletResponse response) {
        if (session == null) {
            throw new BadCredentialsException("Authentication required");
        }
        requirePasswordService().changePassword(
                session.id(), body.currentPassword(), body.newPassword(), session.mustChangePassword());
        // Sign the other devices out; this one keeps its own refresh token.
        refreshTokens.revokeAllForUser(session.id(), refreshToken);
        forgetDevices(session.id().toString());
        establishSecurityContext(authService.sessionFor(session.id()), request, response);
        return Map.of("success", true, "message", "Password changed successfully");
    }

    private AuthSession startSession(AuthSession session, HttpServletRequest request, HttpServletResponse response) {
        establishSecurityContext(session, request, response);
        refreshTokens.issueCookie(session.id(), request, response);
        response.setHeader("Cache-Control", "no-store");
        return session;
    }

    private void establishSecurityContext(AuthSession session, HttpServletRequest request,
            HttpServletResponse response) {
        if (request.getSession(false) == null) {
            request.getSession(true);
        } else {
            request.changeSessionId();
        }
        SecurityContext context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(authService.authentication(session));
        SecurityContextHolder.setContext(context);
        securityContextRepository.saveContext(context, request, response);
    }

    private AuthPasswordService requirePasswordService() {
        if (passwordService == null) {
            throw new AuthUnavailableException();
        }
        return passwordService;
    }

    public record MobileExchangeRequest(String code, String verifier) {
    }

    public record ForgotPasswordRequest(@NotBlank @Email String email, String client) {
    }

    public record ResetPasswordRequest(@NotBlank String token, @NotBlank String newPassword) {
    }

    public record ChangePasswordRequest(String currentPassword, @NotBlank String newPassword) {
    }
}
