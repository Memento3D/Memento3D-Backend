package com.memento3d.identity.infrastructure.security.oauth2;

import com.memento3d.identity.application.service.RefreshTokenService;
import com.memento3d.identity.domain.model.User;
import com.memento3d.identity.infrastructure.persistence.repository.UserConsentRepository;
import com.memento3d.identity.infrastructure.persistence.repository.UserRepository;
import com.memento3d.identity.infrastructure.security.CustomUserDetails;
import com.memento3d.identity.infrastructure.security.JwtService;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.core.user.OAuth2User;
import org.springframework.security.web.authentication.SimpleUrlAuthenticationSuccessHandler;
import org.springframework.stereotype.Component;
import org.springframework.web.util.UriComponentsBuilder;

import java.io.IOException;
import java.util.Optional;

import static com.memento3d.identity.infrastructure.security.oauth2.HttpCookieOAuth2AuthorizationRequestRepository.REDIRECT_URI_PARAM_COOKIE_NAME;

@Component
@RequiredArgsConstructor
@Slf4j
public class OAuth2AuthenticationSuccessHandler extends SimpleUrlAuthenticationSuccessHandler {

    private final JwtService jwtService;
    private final RefreshTokenService refreshTokenService;
    private final UserRepository userRepository;
    private final UserConsentRepository userConsentRepository;
    private final HttpCookieOAuth2AuthorizationRequestRepository authorizationRequestRepository;
    private final CustomOAuth2UserService customOAuth2UserService;
    private final OAuth2RedirectUriValidator redirectUriValidator;

    @Value("${app.oauth2.authorized-redirect-uri:http://localhost:5173/oauth2/redirect}")
    private String defaultRedirectUri;

    @Override
    public void onAuthenticationSuccess(HttpServletRequest request, HttpServletResponse response,
                                         Authentication authentication) throws IOException {
        String targetUrl = determineTargetUrl(request, response, authentication);

        if (response.isCommitted()) {
            log.debug("Response has already been committed. Unable to redirect to {}", targetUrl);
            return;
        }

        clearAuthenticationAttributes(request, response);
        getRedirectStrategy().sendRedirect(request, response, targetUrl);
    }

    protected String determineTargetUrl(HttpServletRequest request, HttpServletResponse response,
                                        Authentication authentication) {
        // Never send tokens to a redirect target that is not explicitly allowed.
        Optional<String> redirectUri = CookieUtils.getCookie(request, REDIRECT_URI_PARAM_COOKIE_NAME)
                .map(Cookie::getValue)
                .filter(redirectUriValidator::isAuthorized);

        String targetUrl = redirectUri.orElse(defaultRedirectUri);

        User user = null;
        Object principal = authentication.getPrincipal();

        if (principal instanceof CustomUserDetails userDetails) {
            user = userDetails.getUser();
            if (user == null && userDetails.getId() != null) {
                user = userRepository.findById(userDetails.getId()).orElse(null);
            }
        } else if (principal instanceof OAuth2User oauth2User) {
            try {
                user = customOAuth2UserService.processUserFromOAuth2(oauth2User, "google");
            } catch (Exception ex) {
                log.error("Failed to process user from OAuth2 principal", ex);
            }
        }

        if (user == null) {
            log.error("Unable to find or register user for principal: {}", principal);
            return UriComponentsBuilder.fromUriString(targetUrl)
                    .queryParam("error", "user_not_found")
                    .build().toUriString();
        }

        // Check if user has accepted current Terms of Service version
        boolean hasAcceptedTerms = userConsentRepository
                .existsByUserIdAndConsentTypeAndDocumentVersionAndAcceptedTrue(user.getId(), "TERMS", "1.0");

        user.setLastLoginAt(java.time.Instant.now());
        userRepository.save(user);

        String accessToken = jwtService.generateToken(user);
        String refreshToken = refreshTokenService.createRefreshToken(user);

        log.info("OAuth2 login successful for email: {}. Has accepted terms: {}. Redirecting to {}",
                user.getEmail(), hasAcceptedTerms, targetUrl);

        UriComponentsBuilder uriBuilder = UriComponentsBuilder.fromUriString(targetUrl)
                .queryParam("token", accessToken)
                .queryParam("refreshToken", refreshToken);

        if (!hasAcceptedTerms) {
            // New user must complete terms agreement before full platform onboarding
            uriBuilder.queryParam("onboarding", "true");
        }

        return uriBuilder.build().toUriString();
    }

    protected void clearAuthenticationAttributes(HttpServletRequest request, HttpServletResponse response) {
        super.clearAuthenticationAttributes(request);
        authorizationRequestRepository.removeAuthorizationRequestCookies(request, response);
    }
}
