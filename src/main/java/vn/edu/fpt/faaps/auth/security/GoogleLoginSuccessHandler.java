package vn.edu.fpt.faaps.auth.security;

import vn.edu.fpt.faaps.auth.exception.AuthUnavailableException;
import vn.edu.fpt.faaps.auth.model.AuthSession;
import vn.edu.fpt.faaps.auth.model.GoogleIdentity;
import vn.edu.fpt.faaps.auth.service.AuthRefreshTokenService;
import vn.edu.fpt.faaps.auth.service.AuthService;
import vn.edu.fpt.faaps.auth.service.MobileLoginCodeStore;

import java.io.IOException;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.authentication.DisabledException;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.security.web.authentication.AuthenticationSuccessHandler;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.stereotype.Component;

/**
 * Finishes a Google sign-in. A browser gets a session and returns to the web app; the mobile app
 * gets a one-time code on its own URL scheme and no session is left behind in the browser.
 */
@Component
public class GoogleLoginSuccessHandler implements AuthenticationSuccessHandler {
    private final AuthService authService;
    private final SecurityContextRepository securityContextRepository;
    private final AuthRefreshTokenService refreshTokens;
    private final MobileLoginCodeStore mobileCodes;
    private final String frontendUrl;
    private final String mobileRedirectUri;

    public GoogleLoginSuccessHandler(AuthService authService,
            SecurityContextRepository securityContextRepository,
            AuthRefreshTokenService refreshTokens,
            MobileLoginCodeStore mobileCodes,
            @Value("${faaps.frontend-url:http://localhost:5173}") String frontendUrl,
            @Value("${faaps.mobile.redirect-uri:faaps://auth/callback}") String mobileRedirectUri) {
        this.authService = authService;
        this.securityContextRepository = securityContextRepository;
        this.refreshTokens = refreshTokens;
        this.mobileCodes = mobileCodes;
        this.frontendUrl = frontendUrl;
        this.mobileRedirectUri = mobileRedirectUri;
    }

    @Override
    public void onAuthenticationSuccess(HttpServletRequest request, HttpServletResponse response,
            Authentication authentication) throws IOException, ServletException {
        String mobileChallenge = MobileGoogleLoginFilter.challenge(request);
        if (!(authentication.getPrincipal() instanceof OidcUser googleUser)
                || !Boolean.TRUE.equals(googleUser.getEmailVerified())) {
            fail(request, response, mobileChallenge, "google-email-unverified");
            return;
        }
        try {
            GoogleIdentity identity = new GoogleIdentity(googleUser.getSubject(), googleUser.getEmail(),
                    googleUser.getFullName());
            AuthSession session = authService.loginGoogle(identity);
            if (mobileChallenge != null) {
                String code = mobileCodes.issue(session.id(), mobileChallenge);
                discardBrowserSession(request);
                response.sendRedirect(mobileRedirectUri + "?code=" + code);
                return;
            }
            request.changeSessionId();
            refreshTokens.issueCookie(session.id(), request, response);
            SecurityContext context = SecurityContextHolder.createEmptyContext();
            context.setAuthentication(authService.authentication(session));
            SecurityContextHolder.setContext(context);
            securityContextRepository.saveContext(context, request, response);
            response.sendRedirect(frontendUrl + "/auth/callback");
        } catch (DisabledException exception) {
            fail(request, response, mobileChallenge, "account-disabled");
        } catch (BadCredentialsException exception) {
            fail(request, response, mobileChallenge, "google-account-conflict");
        } catch (AuthUnavailableException exception) {
            fail(request, response, mobileChallenge, "account-store-unavailable");
        }
    }

    /** Google rejected or the user cancelled before an identity was obtained. */
    public void onSignInFailure(HttpServletRequest request, HttpServletResponse response) throws IOException {
        fail(request, response, MobileGoogleLoginFilter.challenge(request), "google-sign-in-failed");
    }

    private void fail(HttpServletRequest request, HttpServletResponse response, String mobileChallenge,
            String error) throws IOException {
        if (mobileChallenge == null) {
            SecurityContextHolder.clearContext();
            response.sendRedirect(frontendUrl + "/login?error=" + error);
            return;
        }
        discardBrowserSession(request);
        response.sendRedirect(mobileRedirectUri + "?error=" + error);
    }

    private static void discardBrowserSession(HttpServletRequest request) {
        SecurityContextHolder.clearContext();
        HttpSession session = request.getSession(false);
        if (session != null) {
            session.invalidate();
        }
    }
}
