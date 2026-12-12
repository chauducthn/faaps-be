package vn.edu.fpt.faaps.auth.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.io.IOException;
import org.springframework.web.filter.OncePerRequestFilter;
import vn.edu.fpt.faaps.auth.service.MobileLoginCodeStore;

/**
 * Remembers that a Google sign-in was started by the mobile app
 * ({@code /oauth2/authorization/google?client=mobile&challenge=...}).
 */
public class MobileGoogleLoginFilter extends OncePerRequestFilter {
    private static final String AUTHORIZATION_PATH = "/oauth2/authorization/";
    static final String CHALLENGE_ATTRIBUTE = "faaps.mobile.challenge";

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
            FilterChain filterChain) throws ServletException, IOException {
        if (request.getRequestURI().startsWith(request.getContextPath() + AUTHORIZATION_PATH)) {
            HttpSession existing = request.getSession(false);
            if (existing != null) {
                // A web sign-in after an abandoned mobile one must stay a web sign-in.
                existing.removeAttribute(CHALLENGE_ATTRIBUTE);
            }
            if ("mobile".equals(request.getParameter("client"))) {
                String challenge = request.getParameter("challenge");
                if (!MobileLoginCodeStore.isValidChallenge(challenge)) {
                    // Not sendError: the /error dispatch is not public and would turn this into a 401.
                    response.setStatus(HttpServletResponse.SC_BAD_REQUEST);
                    response.setContentType("application/json");
                    response.getWriter().write(
                            "{\"success\":false,\"code\":\"INVALID_REQUEST\",\"message\":\"Invalid code challenge\"}");
                    return;
                }
                request.getSession(true).setAttribute(CHALLENGE_ATTRIBUTE, challenge);
            }
        }
        filterChain.doFilter(request, response);
    }

    /** The challenge of the mobile sign-in in progress, or {@code null} for a web sign-in. */
    static String challenge(HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        return session == null ? null : (String) session.getAttribute(CHALLENGE_ATTRIBUTE);
    }
}
