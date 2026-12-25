package com.memento3d.identity.infrastructure.security.oauth2;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OAuth2RedirectUriValidatorTest {

    private final OAuth2RedirectUriValidator validator = new OAuth2RedirectUriValidator(
            "http://localhost:5173/oauth2/redirect",
            "https://app.memento3d.vn/oauth2/redirect, https://staging.memento3d.vn/oauth2/redirect");

    @Test
    @DisplayName("Cho phép đúng các redirect_uri đã cấu hình")
    void allowsConfiguredUris() {
        assertTrue(validator.isAuthorized("http://localhost:5173/oauth2/redirect"));
        assertTrue(validator.isAuthorized("https://app.memento3d.vn/oauth2/redirect"));
        assertTrue(validator.isAuthorized("https://APP.memento3d.vn:443/oauth2/redirect/"));
        assertTrue(validator.isAuthorized("https://staging.memento3d.vn/oauth2/redirect?next=/cart"));
    }

    @Test
    @DisplayName("Chặn redirect_uri lạ để token không bị gửi ra ngoài")
    void rejectsOtherUris() {
        assertFalse(validator.isAuthorized(null));
        assertFalse(validator.isAuthorized(""));
        assertFalse(validator.isAuthorized("https://evil.example.com/oauth2/redirect"));
        assertFalse(validator.isAuthorized("https://app.memento3d.vn.evil.com/oauth2/redirect"));
        assertFalse(validator.isAuthorized("https://app.memento3d.vn@evil.com/oauth2/redirect"));
        assertFalse(validator.isAuthorized("http://app.memento3d.vn/oauth2/redirect"));
        assertFalse(validator.isAuthorized("http://localhost:5174/oauth2/redirect"));
        assertFalse(validator.isAuthorized("http://localhost:5173/other"));
        assertFalse(validator.isAuthorized("//evil.example.com/oauth2/redirect"));
        assertFalse(validator.isAuthorized("javascript:alert(1)"));
        assertFalse(validator.isAuthorized("not a uri"));
    }
}
