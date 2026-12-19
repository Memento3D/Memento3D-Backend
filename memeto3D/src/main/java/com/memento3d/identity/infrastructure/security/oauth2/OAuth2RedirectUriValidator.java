package com.memento3d.identity.infrastructure.security.oauth2;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Only allows OAuth2 post-login redirects to configured front-end URLs, so access and refresh
 * tokens are never appended to an attacker-chosen redirect_uri.
 *
 * A candidate matches when its scheme, host, port and path equal one allowed entry; any query
 * string or fragment on the candidate is ignored for the comparison.
 */
@Component
public class OAuth2RedirectUriValidator {

    private final List<URI> allowed;

    public OAuth2RedirectUriValidator(
            @Value("${app.oauth2.authorized-redirect-uri:http://localhost:5173/oauth2/redirect}") String defaultUri,
            @Value("${app.oauth2.authorized-redirect-uris:}") String extraUris) {
        List<URI> uris = new ArrayList<>();
        addIfValid(uris, defaultUri);
        Arrays.stream(extraUris.split(",")).map(String::trim).forEach(u -> addIfValid(uris, u));
        this.allowed = List.copyOf(uris);
    }

    public boolean isAuthorized(String candidate) {
        if (candidate == null || candidate.isBlank()) {
            return false;
        }
        URI uri;
        try {
            uri = URI.create(candidate.trim());
        } catch (IllegalArgumentException ex) {
            return false;
        }
        if (uri.getScheme() == null || uri.getHost() == null || uri.getRawUserInfo() != null) {
            return false;
        }
        return allowed.stream().anyMatch(a -> sameTarget(a, uri));
    }

    private static boolean sameTarget(URI a, URI b) {
        return a.getScheme().equalsIgnoreCase(b.getScheme())
                && a.getHost().equalsIgnoreCase(b.getHost())
                && port(a) == port(b)
                && Objects.equals(normalizePath(a.getPath()), normalizePath(b.getPath()));
    }

    private static int port(URI u) {
        if (u.getPort() != -1) {
            return u.getPort();
        }
        return "https".equals(u.getScheme().toLowerCase(Locale.ROOT)) ? 443 : 80;
    }

    private static String normalizePath(String path) {
        if (path == null || path.isEmpty()) {
            return "/";
        }
        return path.length() > 1 && path.endsWith("/") ? path.substring(0, path.length() - 1) : path;
    }

    private static void addIfValid(List<URI> uris, String value) {
        if (value == null || value.isBlank()) {
            return;
        }
        try {
            URI uri = URI.create(value.trim());
            if (uri.getScheme() != null && uri.getHost() != null) {
                uris.add(uri);
            }
        } catch (IllegalArgumentException ignored) {
            // skip malformed configuration entries
        }
    }
}
