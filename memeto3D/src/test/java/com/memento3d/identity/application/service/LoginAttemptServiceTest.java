package com.memento3d.identity.application.service;

import com.memento3d.identity.domain.exception.TooManyLoginAttemptsException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;

import static org.junit.jupiter.api.Assertions.*;

class LoginAttemptServiceTest {

    private MutableClock clock;
    private LoginAttemptService service;

    @BeforeEach
    void setUp() {
        clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
        service = new LoginAttemptService(5, Duration.ofMinutes(15), Duration.ofMinutes(15), clock);
    }

    @Test
    @DisplayName("Chặn đăng nhập sau 5 lần sai liên tiếp")
    void blocksAfterMaxFailures() {
        for (int i = 0; i < 4; i++) {
            service.recordFailure("user@example.com");
            assertDoesNotThrow(() -> service.checkNotBlocked("user@example.com"));
        }
        service.recordFailure("user@example.com");

        TooManyLoginAttemptsException ex = assertThrows(TooManyLoginAttemptsException.class,
                () -> service.checkNotBlocked("USER@example.com "));
        assertEquals(900, ex.getRetryAfterSeconds());
    }

    @Test
    @DisplayName("Hết thời gian khóa thì đăng nhập lại được")
    void unblocksAfterLockDuration() {
        for (int i = 0; i < 5; i++) {
            service.recordFailure("user@example.com");
        }
        clock.advance(Duration.ofMinutes(15));
        assertDoesNotThrow(() -> service.checkNotBlocked("user@example.com"));
    }

    @Test
    @DisplayName("Đăng nhập thành công thì xóa bộ đếm")
    void successResetsCounter() {
        for (int i = 0; i < 4; i++) {
            service.recordFailure("user@example.com");
        }
        service.recordSuccess("user@example.com");
        service.recordFailure("user@example.com");
        assertDoesNotThrow(() -> service.checkNotBlocked("user@example.com"));
    }

    @Test
    @DisplayName("Lần sai cũ ngoài cửa sổ thời gian không được tính")
    void failuresOutsideWindowAreForgotten() {
        for (int i = 0; i < 4; i++) {
            service.recordFailure("user@example.com");
        }
        clock.advance(Duration.ofMinutes(16));
        service.recordFailure("user@example.com");
        assertDoesNotThrow(() -> service.checkNotBlocked("user@example.com"));
    }

    @Test
    @DisplayName("Khóa tài khoản này không ảnh hưởng tài khoản khác")
    void blockIsPerAccount() {
        for (int i = 0; i < 5; i++) {
            service.recordFailure("a@example.com");
        }
        assertDoesNotThrow(() -> service.checkNotBlocked("b@example.com"));
    }

    private static final class MutableClock extends Clock {
        private Instant now;

        private MutableClock(Instant now) {
            this.now = now;
        }

        void advance(Duration d) {
            now = now.plus(d);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
