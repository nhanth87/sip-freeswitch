package et.elisa.admin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/** S8: in-memory login backoff after repeated failures. */
class LoginThrottleTest {

    private final AtomicLong now = new AtomicLong(1_000_000L);
    private final LoginThrottle throttle = new LoginThrottle(now::get);

    @Test
    void belowTheThresholdIsNotLocked() {
        for (int i = 0; i < LoginThrottle.MAX_FAILURES - 1; i++) {
            throttle.failure("admin");
        }
        assertEquals(0, throttle.retryAfterSeconds("admin"));
    }

    @Test
    void theFifthFailureLocksForTheBaseWindow() {
        for (int i = 0; i < LoginThrottle.MAX_FAILURES; i++) {
            throttle.failure("admin");
        }
        assertEquals(30, throttle.retryAfterSeconds("admin"));
        now.addAndGet(30_000);
        assertEquals(0, throttle.retryAfterSeconds("admin"));
    }

    @Test
    void furtherFailuresDoubleTheLockUpToTheCap() {
        for (int i = 0; i < LoginThrottle.MAX_FAILURES; i++) {
            throttle.failure("admin");
        }
        throttle.failure("admin");
        assertEquals(60, throttle.retryAfterSeconds("admin"));
        throttle.failure("admin");
        assertEquals(120, throttle.retryAfterSeconds("admin"));
        for (int i = 0; i < 20; i++) {
            throttle.failure("admin");
        }
        assertEquals(LoginThrottle.MAX_LOCK_MILLIS / 1000, throttle.retryAfterSeconds("admin"));
    }

    @Test
    void successClearsTheEntryAndUsersAreIndependent() {
        for (int i = 0; i < LoginThrottle.MAX_FAILURES; i++) {
            throttle.failure("admin");
            throttle.failure("other");
        }
        assertTrue(throttle.retryAfterSeconds("admin") > 0);
        throttle.success("admin");
        assertEquals(0, throttle.retryAfterSeconds("admin"));
        assertTrue(throttle.retryAfterSeconds("other") > 0, "another user keeps its own lock");
        assertEquals(0, throttle.retryAfterSeconds("unknown"));
        assertEquals(0, throttle.retryAfterSeconds(null));
    }

    @Test
    void aFullMapNeverDropsAnExistingLock() {
        for (int i = 0; i < LoginThrottle.MAX_FAILURES; i++) {
            throttle.failure("victim");
        }
        for (int i = 0; i < 10_001; i++) {
            throttle.failure("flood-" + i);
        }
        assertTrue(throttle.retryAfterSeconds("victim") > 0, "a flood of new names must not clear the victim's lock");
    }

    @Test
    void expiredEntriesAreEvictedToMakeRoom() {
        for (int i = 0; i < 10_000; i++) {
            throttle.failure("flood-" + i);
        }
        now.addAndGet(1);
        for (int i = 0; i < LoginThrottle.MAX_FAILURES; i++) {
            throttle.failure("late");
        }
        assertTrue(throttle.retryAfterSeconds("late") > 0, "expired entries make room for a new name");
    }
}
