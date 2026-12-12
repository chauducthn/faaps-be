package vn.edu.fpt.faaps.auth.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.security.web.context.SecurityContextRepository;
import vn.edu.fpt.faaps.auth.model.AuthSession;
import vn.edu.fpt.faaps.auth.service.AuthRefreshTokenService;
import vn.edu.fpt.faaps.auth.service.AuthService;
import vn.edu.fpt.faaps.auth.service.MobileLoginCodeStore;

class MobileGoogleSignInTest {
    private static final String CHALLENGE = "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM";
    private final AuthService authService = mock(AuthService.class);
    private final AuthRefreshTokenService refreshTokens = mock(AuthRefreshTokenService.class);
    private final GoogleLoginSuccessHandler handler = new GoogleLoginSuccessHandler(authService,
            mock(SecurityContextRepository.class), refreshTokens, new MobileLoginCodeStore(),
            "http://web.test", "faaps://auth/callback");

    private MockHttpServletRequest authorization(String client, String challenge, MockHttpSession session) {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/oauth2/authorization/google");
        if (client != null) {
            request.setParameter("client", client);
        }
        if (challenge != null) {
            request.setParameter("challenge", challenge);
        }
        if (session != null) {
            request.setSession(session);
        }
        return request;
    }

    private Authentication verifiedGoogleUser() {
        OidcUser user = mock(OidcUser.class);
        when(user.getEmailVerified()).thenReturn(true);
        when(user.getSubject()).thenReturn("sub");
        when(user.getEmail()).thenReturn("student@example.com");
        Authentication authentication = mock(Authentication.class);
        when(authentication.getPrincipal()).thenReturn(user);
        return authentication;
    }

    @Test
    void mobileSignInReturnsACodeAndLeavesNoBrowserSession() throws Exception {
        MockHttpServletRequest start = authorization("mobile", CHALLENGE, null);
        new MobileGoogleLoginFilter().doFilter(start, new MockHttpServletResponse(), new MockFilterChain());
        MockHttpSession session = (MockHttpSession) start.getSession(false);
        assertNotNull(session);
        when(authService.loginGoogle(any())).thenReturn(
                new AuthSession(UUID.randomUUID(), "Student", "student@example.com", "STUDENT", "ACTIVE"));
        MockHttpServletRequest callback = new MockHttpServletRequest();
        callback.setSession(session);
        MockHttpServletResponse response = new MockHttpServletResponse();

        handler.onAuthenticationSuccess(callback, response, verifiedGoogleUser());

        assertTrue(response.getRedirectedUrl().startsWith("faaps://auth/callback?code="));
        assertTrue(session.isInvalid());
        verifyNoInteractions(refreshTokens);
    }

    @Test
    void webSignInAfterAnAbandonedMobileOneStaysOnTheWeb() throws Exception {
        MockHttpSession session = new MockHttpSession();
        MobileGoogleLoginFilter filter = new MobileGoogleLoginFilter();
        filter.doFilter(authorization("mobile", CHALLENGE, session), new MockHttpServletResponse(),
                new MockFilterChain());
        filter.doFilter(authorization(null, null, session), new MockHttpServletResponse(), new MockFilterChain());
        MockHttpServletRequest callback = new MockHttpServletRequest();
        callback.setSession(session);
        MockHttpServletResponse response = new MockHttpServletResponse();

        handler.onSignInFailure(callback, response);

        assertEquals("http://web.test/login?error=google-sign-in-failed", response.getRedirectedUrl());
    }

    @Test
    void mobileSignInWithoutAValidChallengeIsRefused() throws Exception {
        MockHttpServletRequest request = authorization("mobile", null, null);
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        new MobileGoogleLoginFilter().doFilter(request, response, chain);

        assertEquals(400, response.getStatus());
        assertNull(chain.getRequest());
    }
}
