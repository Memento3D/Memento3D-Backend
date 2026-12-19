package com.memento3d.identity.application.service;

import com.memento3d.identity.api.request.LoginRequest;
import com.memento3d.identity.api.request.RefreshTokenRequest;
import com.memento3d.identity.api.request.RegisterRequest;
import com.memento3d.identity.api.response.AuthResponse;
import com.memento3d.identity.api.response.LogoutResponse;
import com.memento3d.identity.api.response.RegisterResponse;
import com.memento3d.identity.api.response.UserResponse;
import com.memento3d.identity.domain.model.RefreshToken;

import com.memento3d.identity.domain.model.Role;
import com.memento3d.identity.domain.model.User;
import com.memento3d.identity.domain.exception.EmailAlreadyExistsException;
import com.memento3d.identity.domain.exception.InvalidTokenException;
import com.memento3d.shared.exception.ResourceNotFoundException;
import com.memento3d.identity.infrastructure.persistence.repository.UserRepository;
import com.memento3d.identity.infrastructure.persistence.repository.EmailVerificationTokenRepository;
import com.memento3d.identity.infrastructure.persistence.repository.LegalDocumentRepository;
import com.memento3d.identity.infrastructure.persistence.repository.UserConsentRepository;
import com.memento3d.identity.infrastructure.persistence.repository.UserIdentityRepository;
import com.memento3d.identity.infrastructure.security.CustomUserDetails;
import com.memento3d.identity.infrastructure.security.JwtService;
import com.memento3d.identity.application.service.impl.AuthServiceImpl;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.util.Date;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class AuthServiceTest {

    @Mock
    private UserRepository userRepository;

    @Mock
    private UserIdentityRepository userIdentityRepository;

    @Mock
    private EmailVerificationTokenRepository emailVerificationTokenRepository;

    @Mock
    private LegalDocumentRepository legalDocumentRepository;

    @Mock
    private UserConsentRepository userConsentRepository;

    @Mock
    private LoginAttemptService loginAttemptService;

    @Mock
    private com.memento3d.notification.service.EmailService emailService;

    @Mock
    private PasswordEncoder passwordEncoder;

    @Mock
    private JwtService jwtService;

    @Mock
    private AuthenticationManager authenticationManager;

    @Mock
    private TokenBlacklistService tokenBlacklistService;

    @Mock
    private RefreshTokenService refreshTokenService;

    @InjectMocks
    private AuthServiceImpl authService;

    private User sampleUser;

    @BeforeEach
    void setUp() {
        sampleUser = User.builder()
                .id(UUID.randomUUID())
                .email("user@example.com")
                .password("hashed_password")
                .fullName("Nguyen Van A")
                .role(Role.ROLE_USER)
                .emailVerified(true)
                .build();
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @Test
    @DisplayName("Register thành công - New user successfully created")
    void testRegisterSuccess() {
        RegisterRequest request = RegisterRequest.builder()
                .email("user@example.com")
                .password("123456")
                .fullName("Nguyen Van A")
                .agreeTerms(true)
                .build();

        when(userRepository.existsByEmail("user@example.com")).thenReturn(false);
        when(passwordEncoder.encode("123456")).thenReturn("hashed_password");
        when(userRepository.save(any(User.class))).thenReturn(sampleUser);

        RegisterResponse response = authService.register(request);

        assertNotNull(response);
        assertEquals("Register successfully. Please check your email to verify your account.", response.getMessage());
        assertEquals(sampleUser.getEmail(), response.getUser().getEmail());
        assertEquals("Nguyen Van A", response.getUser().getFullName());
        verify(userRepository, times(1)).save(any(User.class));
        verify(emailService).sendEmailVerificationEmail(
                eq(sampleUser.getEmail()), eq(sampleUser.getFullName()),
                org.mockito.ArgumentMatchers.contains("/verify-email/confirm?token="), eq(24));
    }

    @Test
    @DisplayName("Register email đã tồn tại - Throws EmailAlreadyExistsException")
    void testRegisterEmailAlreadyExists() {
        RegisterRequest request = RegisterRequest.builder()
                .email("user@example.com")
                .password("123456")
                .fullName("Nguyen Van A")
                .agreeTerms(true)
                .build();

        when(userRepository.existsByEmail("user@example.com")).thenReturn(true);

        assertThrows(EmailAlreadyExistsException.class, () -> authService.register(request));
        verify(userRepository, never()).save(any(User.class));
    }

    @Test
    @DisplayName("Login thành công - Returns valid AuthResponse with JWT and refresh token")
    void testLoginSuccess() {
        LoginRequest request = LoginRequest.builder()
                .email("user@example.com")
                .password("123456")
                .build();

        when(authenticationManager.authenticate(any(UsernamePasswordAuthenticationToken.class)))
                .thenReturn(mock(Authentication.class));
        when(userRepository.findByEmail("user@example.com")).thenReturn(Optional.of(sampleUser));
        when(jwtService.generateToken(sampleUser)).thenReturn("sample.jwt.token");
        when(jwtService.getExpirationInSeconds()).thenReturn(3600L);
        when(refreshTokenService.createRefreshToken(any(User.class))).thenReturn("sample.refresh.token");

        AuthResponse response = authService.login(request);

        assertNotNull(response);
        assertEquals("sample.jwt.token", response.getAccessToken());
        assertEquals("sample.refresh.token", response.getRefreshToken());
        assertEquals("Bearer", response.getTokenType());
        assertEquals(3600L, response.getExpiresIn());
        assertEquals(sampleUser.getEmail(), response.getUser().getEmail());
    }

    @Test
    @DisplayName("RefreshToken thành công - Returns new access token and rotated refresh token")
    void testRefreshTokenSuccess() {
        RefreshTokenRequest request = RefreshTokenRequest.builder()
                .refreshToken("valid.refresh.token")
                .build();

        when(refreshTokenService.validateRefreshToken("valid.refresh.token")).thenReturn(Optional.of(sampleUser.getId()));
        when(userRepository.findById(sampleUser.getId())).thenReturn(Optional.of(sampleUser));
        when(jwtService.generateToken(sampleUser)).thenReturn("new.jwt.token");
        when(refreshTokenService.createRefreshToken(any(User.class))).thenReturn("new.refresh.token");
        when(jwtService.getExpirationInSeconds()).thenReturn(3600L);

        AuthResponse response = authService.refreshToken(request);

        assertNotNull(response);
        assertEquals("new.jwt.token", response.getAccessToken());
        assertEquals("new.refresh.token", response.getRefreshToken());
    }

    @Test
    @DisplayName("RefreshToken thất bại khi token không hợp lệ - Throws InvalidTokenException")
    void testRefreshTokenInvalid() {
        RefreshTokenRequest request = RefreshTokenRequest.builder()
                .refreshToken("invalid.token")
                .build();

        when(refreshTokenService.validateRefreshToken("invalid.token")).thenReturn(Optional.empty());

        assertThrows(InvalidTokenException.class, () -> authService.refreshToken(request));
    }

    @Test
    @DisplayName("Login sai password - Throws BadCredentialsException")
    void testLoginWrongPassword() {
        LoginRequest request = LoginRequest.builder()
                .email("user@example.com")
                .password("wrongpassword")
                .build();

        when(authenticationManager.authenticate(any(UsernamePasswordAuthenticationToken.class)))
                .thenThrow(new BadCredentialsException("Bad credentials"));

        assertThrows(BadCredentialsException.class, () -> authService.login(request));
        verify(loginAttemptService).recordFailure("user@example.com");
        verify(loginAttemptService, never()).recordSuccess(any());
    }

    @Test
    @DisplayName("Login khi tài khoản đang bị khóa tạm - không kiểm tra mật khẩu")
    void testLoginBlockedAfterTooManyAttempts() {
        LoginRequest request = LoginRequest.builder()
                .email("user@example.com")
                .password("123456")
                .build();

        doThrow(new com.memento3d.identity.domain.exception.TooManyLoginAttemptsException("blocked", 900))
                .when(loginAttemptService).checkNotBlocked("user@example.com");

        assertThrows(com.memento3d.identity.domain.exception.TooManyLoginAttemptsException.class,
                () -> authService.login(request));
        verify(authenticationManager, never()).authenticate(any());
    }

    @Test
    @DisplayName("Get current user - Returns profile when authenticated")
    void testGetCurrentUserSuccess() {
        CustomUserDetails userDetails = new CustomUserDetails(sampleUser);
        Authentication authentication = new UsernamePasswordAuthenticationToken(userDetails, null, userDetails.getAuthorities());

        SecurityContext securityContext = mock(SecurityContext.class);
        when(securityContext.getAuthentication()).thenReturn(authentication);
        SecurityContextHolder.setContext(securityContext);

        when(userRepository.findByEmail(sampleUser.getEmail())).thenReturn(Optional.of(sampleUser));

        UserResponse response = authService.getCurrentUser();

        assertNotNull(response);
        assertEquals(sampleUser.getEmail(), response.getEmail());
        assertEquals(sampleUser.getFullName(), response.getFullName());
    }

    @Test
    @DisplayName("Logout - Blacklists token and clears SecurityContext")
    void testLogout() {
        String bearerToken = "Bearer sample.jwt.token";
        when(jwtService.extractExpiration("sample.jwt.token")).thenReturn(new Date(System.currentTimeMillis() + 3600000));

        LogoutResponse response = authService.logout(bearerToken);

        assertNotNull(response);
        assertEquals("Logout successfully", response.getMessage());
        verify(tokenBlacklistService, times(1)).blacklistToken(eq("sample.jwt.token"), any());
        assertNull(SecurityContextHolder.getContext().getAuthentication());
    }
}
