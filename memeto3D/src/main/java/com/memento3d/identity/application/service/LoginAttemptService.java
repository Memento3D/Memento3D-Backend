package com.memento3d.identity.application.service;

import com.memento3d.identity.domain.exception.TooManyLoginAttemptsException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Limits brute-force password guessing per account.
 *
 * After {@code maxAttempts} failed logins inside {@code window}, the account is blocked for
 * {@code lockDuration}. A successful login clears the counter. State is kept in memory, so with
 * several backend instances each instance counts on its own.
 */
@Slf4j
@Service
public class LoginAttemptService {

    private final int maxAttempts;
    private final Duration window;
    private final Duration lockDuration;
    private final Clock clock;
    private static final int MAX_TRACKED_ACCOUNTS = 10_000;

    private final ConcurrentHashMap<String, Attempts> attempts = new ConcurrentHashMap<>();

    @Autowired
    public LoginAttemptService(
            @Value("${app.security.login.max-attempts:5}") int maxAttempts,
            @Value("${app.security.login.window-minutes:15}") long windowMinutes,
            @Value("${app.security.login.lock-minutes:15}") long lockMinutes) {
        this(maxAttempts, Duration.ofMinutes(windowMinutes), Duration.ofMinutes(lockMinutes), Clock.systemUTC());
    }

    public LoginAttemptService(int maxAttempts, Duration window, Duration lockDuration, Clock clock) {
        this.maxAttempts = maxAttempts;
        this.window = window;
        this.lockDuration = lockDuration;
        this.clock = clock;
    }

    /** Throws {@link TooManyLoginAttemptsException} if the account is currently blocked. */
    public void checkNotBlocked(String email) {
        Attempts entry = attempts.get(key(email));
        if (entry == null || entry.lockedUntil == null) {
            return;
        }
        Instant now = clock.instant();
        if (now.isBefore(entry.lockedUntil)) {
            long retryAfter = Math.max(1, Duration.between(now, entry.lockedUntil).toSeconds());
            throw new TooManyLoginAttemptsException(
                    "Bạn đã đăng nhập sai quá nhiều lần. Vui lòng thử lại sau " + ((retryAfter + 59) / 60) + " phút.",
                    retryAfter);
        }
        attempts.remove(key(email), entry);
    }

    public void recordFailure(String email) {
        Instant now = clock.instant();
        if (attempts.size() > MAX_TRACKED_ACCOUNTS) {
            purgeExpired(now);
        }
        attempts.compute(key(email), (k, current) -> {
            Attempts entry = current;
            if (entry == null || now.isAfter(entry.windowStart.plus(window))
                    || (entry.lockedUntil != null && !now.isBefore(entry.lockedUntil))) {
                entry = new Attempts(now);
            }
            entry.failures++;
            if (entry.failures >= maxAttempts && entry.lockedUntil == null) {
                entry.lockedUntil = now.plus(lockDuration);
                log.warn("Login temporarily blocked for {} after {} failed attempts", k, entry.failures);
            }
            return entry;
        });
    }

    public void recordSuccess(String email) {
        attempts.remove(key(email));
    }

    private void purgeExpired(Instant now) {
        attempts.entrySet().removeIf(e -> {
            Attempts a = e.getValue();
            boolean windowOver = now.isAfter(a.windowStart.plus(window));
            boolean lockOver = a.lockedUntil == null || !now.isBefore(a.lockedUntil);
            return windowOver && lockOver;
        });
    }

    private static String key(String email) {
        return email == null ? "" : email.trim().toLowerCase(Locale.ROOT);
    }

    private static final class Attempts {
        private final Instant windowStart;
        private int failures;
        private Instant lockedUntil;

        private Attempts(Instant windowStart) {
            this.windowStart = windowStart;
        }
    }
}
