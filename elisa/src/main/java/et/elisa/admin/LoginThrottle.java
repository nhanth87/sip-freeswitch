package et.elisa.admin;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * In-memory per-username failure backoff for the console login (S8). No external
 * store: one process counts its own failures, so a restart forgets them (documented
 * trade-off). After {@link #MAX_FAILURES} consecutive failures a username is locked
 * for {@link #BASE_LOCK_MILLIS}, doubling per further failure up to
 * {@link #MAX_LOCK_MILLIS}; a successful login clears the entry.
 *
 * <p>The map is bounded: at {@link #MAX_ENTRIES} entries those whose lock has expired
 * are evicted first, and if none is expired a new username is simply not tracked. An
 * existing lock is never dropped, so flooding distinct usernames cannot clear a
 * victim's backoff.
 */
public final class LoginThrottle {

    static final int MAX_FAILURES = 5;
    static final long BASE_LOCK_MILLIS = 30_000;
    static final long MAX_LOCK_MILLIS = 15 * 60_000;
    private static final int MAX_ENTRIES = 10_000;

    private final Map<String, State> states = new ConcurrentHashMap<>();
    private final LongSupplier clock;

    public LoginThrottle() {
        this(System::currentTimeMillis);
    }

    LoginThrottle(LongSupplier clock) {
        this.clock = clock;
    }

    private record State(int failures, long lockedUntilMillis) {
    }

    /** Seconds the caller has to wait, 0 = may try now. */
    public long retryAfterSeconds(String username) {
        if (username == null || username.isBlank()) {
            return 0;
        }
        State s = states.get(username);
        if (s == null) {
            return 0;
        }
        long wait = s.lockedUntilMillis() - clock.getAsLong();
        return wait <= 0 ? 0 : (wait + 999) / 1000;
    }

    /** Count one failed attempt and (beyond the threshold) extend the lock. */
    public void failure(String username) {
        if (username == null || username.isBlank()) {
            return;
        }
        if (!states.containsKey(username)) {
            evictExpired();
            if (states.size() >= MAX_ENTRIES) {
                return;
            }
        }
        states.compute(username, (k, old) -> {
            int failures = (old == null ? 0 : old.failures()) + 1;
            long lock = 0;
            if (failures >= MAX_FAILURES) {
                int steps = failures - MAX_FAILURES;
                long millis = BASE_LOCK_MILLIS << Math.min(steps, 5);
                lock = clock.getAsLong() + Math.min(millis, MAX_LOCK_MILLIS);
            }
            return new State(failures, lock);
        });
    }

    public void success(String username) {
        if (username != null) {
            states.remove(username);
        }
    }

    /** Drops entries whose lock has expired; keeps every entry that is still locked. */
    private void evictExpired() {
        if (states.size() < MAX_ENTRIES) {
            return;
        }
        long now = clock.getAsLong();
        states.entrySet().removeIf(e -> e.getValue().lockedUntilMillis() <= now);
    }
}
