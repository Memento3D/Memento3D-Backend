package com.memento3d.identity.infrastructure.security.oauth2;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.AuthenticationServiceException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;

class OAuth2AuthenticationFailureHandlerTest {

    private static final String WEB = "http://localhost:3000/oauth2/redirect";
    private OAuth2AuthenticationFailureHandler handler;

    @BeforeEach
    void setUp() {
        handler = new OAuth2AuthenticationFailureHandler(
                mock(HttpCookieOAuth2AuthorizationRequestRepository.class), new OAuth2RedirectUriValidator(WEB, ""));
        ReflectionTestUtils.setField(handler, "defaultRedirectUri", WEB);
    }

    private String redirectFor(AuthenticationException exception) throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        handler.onAuthenticationFailure(new MockHttpServletRequest(), response, exception);
        return response.getRedirectedUrl();
    }

    @Test
    @DisplayName("Email that already has a password account: send the code the web page knows, not Vietnamese text")
    void sendsErrorCode() throws Exception {
        assertEquals(WEB + "?error=account_exists_link_required", redirectFor(new OAuth2AuthenticationException(
                new OAuth2Error("account_exists_link_required", "Tài khoản với email này đã tồn tại", null))));
    }

    @Test
    @DisplayName("Any other failure: a plain code, no internal details")
    void hidesOtherMessages() throws Exception {
        assertEquals(WEB + "?error=oauth2_login_failed", redirectFor(new AuthenticationServiceException("lỗi nội bộ")));
    }
}
