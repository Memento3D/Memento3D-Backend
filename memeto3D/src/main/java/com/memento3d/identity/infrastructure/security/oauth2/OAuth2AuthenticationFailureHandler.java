package com.memento3d.identity.infrastructure.security.oauth2;

import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.web.authentication.SimpleUrlAuthenticationFailureHandler;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.util.UriComponentsBuilder;

import java.io.IOException;

import static com.memento3d.identity.infrastructure.security.oauth2.HttpCookieOAuth2AuthorizationRequestRepository.REDIRECT_URI_PARAM_COOKIE_NAME;

@Component
@RequiredArgsConstructor
@Slf4j
public class OAuth2AuthenticationFailureHandler extends SimpleUrlAuthenticationFailureHandler {

    private final HttpCookieOAuth2AuthorizationRequestRepository authorizationRequestRepository;
    private final OAuth2RedirectUriValidator redirectUriValidator;

    @Value("${app.oauth2.authorized-redirect-uri:http://localhost:5173/oauth2/redirect}")
    private String defaultRedirectUri;

    @Override
    public void onAuthenticationFailure(HttpServletRequest request, HttpServletResponse response,
                                        AuthenticationException exception) throws IOException {
        String targetUrl = CookieUtils.getCookie(request, REDIRECT_URI_PARAM_COOKIE_NAME)
                .map(Cookie::getValue)
                .filter(redirectUriValidator::isAuthorized)
                .orElse(defaultRedirectUri);

        targetUrl = UriComponentsBuilder.fromUriString(targetUrl)
                .queryParam("error", errorCode(exception))
                .encode().build().toUriString();

        log.warn("OAuth2 authentication failed: {}. Redirecting to {}", exception.getMessage(), targetUrl);

        authorizationRequestRepository.removeAuthorizationRequestCookies(request, response);

        getRedirectStrategy().sendRedirect(request, response, targetUrl);
    }

    /**
     * The web page maps these codes to its own messages. The exception text must not go into the URL: Tomcat drops a
     * Location header with Vietnamese letters, which leaves the customer on a blank page.
     */
    private String errorCode(AuthenticationException exception) {
        if (exception instanceof OAuth2AuthenticationException oauth2
                && StringUtils.hasText(oauth2.getError().getErrorCode())) {
            return oauth2.getError().getErrorCode();
        }
        return "oauth2_login_failed";
    }
}
