package et.epc.up.linux;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.TimeUnit;

/**
 * URR counter model + delta poller, one counter per {@link UrrKey} (SEID + URR-ID). Polling
 * advances each counter's baseline per direction so the next report carries only the bytes since
 * the last report, then persists the baseline (throttled by {@code persistIntervalMs}).
 *
 * <p>The baseline store keeps one row per direction ({@code <key>:ul}, {@code <key>:dl}) so the
 * existing single-value {@link UrrDatastore} contract stays unchanged. A restored baseline makes
 * the first sample after a JVM restart report only bytes beyond the last reported one; a daemon
 * restart resets its counters to zero, which the poller treats as a re-base (never a negative or
 * double-counted report).
 */
public final class LinuxUrrRegistry {

    private static final String UPLINK_SUFFIX = ":ul";
    private static final String DOWNLINK_SUFFIX = ":dl";

    private final UrrDatastore datastore;
    private final long persistIntervalMs;
    private final ConcurrentMap<UrrKey, LinuxUrrCounter> counters = new ConcurrentHashMap<>();
    private final ConcurrentMap<UrrKey, LinuxUrrSpec> specs = new ConcurrentHashMap<>();
    private final java.util.Set<UrrKey> removedKeys = ConcurrentHashMap.newKeySet();
    private volatile long lastPersistNanos = System.nanoTime();

    public LinuxUrrRegistry(UrrDatastore datastore) {
        this(datastore, 0L);
    }

    /**
     * @param persistIntervalMs throttle for baseline persistence: {@code 0} persists on every
     *        {@link #poll()}, a positive value persists at most once per interval (in-memory
     *        baselines still advance on every poll).
     */
    public LinuxUrrRegistry(UrrDatastore datastore, long persistIntervalMs) {
        this.datastore = Objects.requireNonNull(datastore, "datastore");
        if (persistIntervalMs < 0) {
            throw new IllegalArgumentException("persistIntervalMs must be non-negative");
        }
        this.persistIntervalMs = persistIntervalMs;
    }

    /**
     * Register a URR counter with its PFCP session context, or update the context of one already
     * seen. The counter (and its restored baseline) is kept across re-registration.
     */
    public void create(UrrKey key, LinuxUrrSpec spec) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(spec, "spec");
        ensure(key);
        specs.put(key, spec);
    }

    /** Register a URR counter with a spec-less context (no reporting triggers), if absent. */
    public void ensure(UrrKey key) {
        Objects.requireNonNull(key, "key");
        counters.computeIfAbsent(key, k -> new LinuxUrrCounter(k,
                datastore.loadBaseline(uplinkStoreKey(k)).orElse(0L),
                datastore.loadBaseline(downlinkStoreKey(k)).orElse(0L)));
        specs.computeIfAbsent(key, k -> new LinuxUrrSpec(k, 0, 0L, 0));
    }

    /** PFCP session context of a URR, when registered. */
    public Optional<LinuxUrrSpec> spec(UrrKey key) {
        return Optional.ofNullable(specs.get(key));
    }

    /** True when a counter exists for the URR. */
    public boolean contains(UrrKey key) {
        return counters.containsKey(key);
    }

    /** Accumulate counted bytes into the URR counter (delta feed from the STATS sampler). */
    public void addBytes(UrrKey key, long uplinkBytes, long downlinkBytes) {
        counter(key).add(uplinkBytes, downlinkBytes);
    }

    /** On-demand read for PFCP Query URR; does not advance the report baseline. */
    public Optional<LinuxUrrUsage> readCounter(UrrKey key) {
        LinuxUrrCounter c = counters.get(key);
        return c == null ? Optional.empty() : Optional.of(c.snapshot());
    }

    /**
     * Advance one counter's baseline to the current cumulative, marking its pending delta as
     * reported. Used by {@link UrrPoller} so a delta that does not reach a provisioned threshold
     * stays accumulated until a later tick (TS 29.244 §5.2.2.2.1).
     */
    public void commit(UrrKey key) {
        LinuxUrrCounter c = counters.get(Objects.requireNonNull(key, "key"));
        if (c != null) {
            c.commit();
        }
    }

    /** Persist baselines with the same throttle cadence as {@link #poll()}. */
    public void persistThrottled() {
        persistBaselines(false);
    }

    /** Every registered URR identity (tests / status). */
    public Set<UrrKey> keys() {
        return Set.copyOf(counters.keySet());
    }

    /**
     * One polling pass: emit delta-not-cumulative reports per direction, advance each baseline and
     * persist it (throttled). Deterministic order (by key) so tests and reports are reproducible.
     */
    public List<LinuxUrrReport> poll() {
        List<UrrKey> ordered = new ArrayList<>(counters.keySet());
        ordered.sort(Comparator.comparing(UrrKey::id));
        List<LinuxUrrReport> reports = new ArrayList<>(ordered.size());
        for (UrrKey key : ordered) {
            LinuxUrrCounter c = counters.get(key);
            if (c != null) {
                reports.add(c.poll());
            }
        }
        persistBaselines(false);
        return List.copyOf(reports);
    }

    /** Flush all current baselines to the datastore without emitting reports. */
    public void persist() {
        persistBaselines(true);
    }

    public void remove(UrrKey key) {
        Objects.requireNonNull(key, "key");
        counters.remove(key);
        specs.remove(key);
        removedKeys.add(key);
        datastore.delete(uplinkStoreKey(key));
        datastore.delete(downlinkStoreKey(key));
    }

    /**
     * Keys removed since the last call. A sampler caches the last daemon sample per key and must
     * drop it when the key is removed (the session can be re-created with the same SEID + URR-ID,
     * and its counter then restarts from zero).
     */
    public Set<UrrKey> drainRemoved() {
        Set<UrrKey> out = Set.copyOf(removedKeys);
        removedKeys.removeAll(out);
        return out;
    }

    /** Drop every URR of a session; returns how many were removed. */
    public int removeSession(long seid) {
        List<UrrKey> gone = counters.keySet().stream()
                .filter(k -> k.seid() == seid)
                .toList();
        gone.forEach(this::remove);
        return gone.size();
    }

    public int size() {
        return counters.size();
    }

    static String uplinkStoreKey(UrrKey key) {
        return key.id() + UPLINK_SUFFIX;
    }

    static String downlinkStoreKey(UrrKey key) {
        return key.id() + DOWNLINK_SUFFIX;
    }

    private void persistBaselines(boolean force) {
        long now = System.nanoTime();
        if (!force && persistIntervalMs > 0
                && TimeUnit.NANOSECONDS.toMillis(now - lastPersistNanos) < persistIntervalMs) {
            return;
        }
        lastPersistNanos = now;
        for (LinuxUrrCounter c : counters.values()) {
            datastore.saveBaseline(uplinkStoreKey(c.key()), c.uplinkBaseline());
            datastore.saveBaseline(downlinkStoreKey(c.key()), c.downlinkBaseline());
        }
    }

    private LinuxUrrCounter counter(UrrKey key) {
        LinuxUrrCounter c = counters.get(Objects.requireNonNull(key, "key"));
        if (c == null) {
            throw new IllegalArgumentException("unknown urr key: " + key);
        }
        return c;
    }
}
