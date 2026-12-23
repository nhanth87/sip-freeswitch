package et.epc.up.linux;

import com.microjainslee.ra.pfcp.PfcpIe;
import com.microjainslee.ra.pfcp.PfcpUsageReport;
import java.time.Duration;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * URR charging-loop poller. Each tick: sample the daemon STATS counters, feed per-direction
 * deltas into the {@link LinuxUrrRegistry}, then turn each URR's accumulated (unreported) delta
 * into a PFCP usage report only when one of its provisioned reporting triggers fires — volume
 * threshold (VOLTH), time threshold (TIMTH) or periodic reporting (PERIO). A delta that has not
 * reached a threshold is left accumulated in the registry for the next tick (TS 29.244 §5.2.2.1,
 * §5.2.2.2.1), and the trigger label always matches the trigger that actually fired (§8.2.19).
 */
public final class UrrPoller {

    private static final Logger LOG = LogManager.getLogger(UrrPoller.class);

    private final LinuxUrrRegistry registry;
    private final UrrCounterSampler sampler;
    private final long pollIntervalMs;
    private final ReportSink sink;
    private final Clock clock;
    private final ConcurrentMap<UrrKey, UrrSample> lastSampled = new ConcurrentHashMap<>();
    private final ConcurrentMap<UrrKey, Instant> lastReportAt = new ConcurrentHashMap<>();
    private ScheduledExecutorService executor;

    public UrrPoller(LinuxUrrRegistry registry, UrrCounterSampler sampler,
                     long pollIntervalMs, ReportSink sink) {
        this(registry, sampler, pollIntervalMs, sink, Clock.systemUTC());
    }

    /** Clock-injected constructor for exact measurement-period scheduling tests. */
    public UrrPoller(LinuxUrrRegistry registry, UrrCounterSampler sampler,
                     long pollIntervalMs, ReportSink sink, Clock clock) {
        this.registry = Objects.requireNonNull(registry, "registry");
        this.sampler = Objects.requireNonNull(sampler, "sampler");
        this.sink = Objects.requireNonNull(sink, "sink");
        this.clock = Objects.requireNonNull(clock, "clock");
        if (pollIntervalMs <= 0) {
            throw new IllegalArgumentException("pollIntervalMs must be positive");
        }
        this.pollIntervalMs = pollIntervalMs;
    }

    public synchronized void start() {
        if (executor != null) {
            return;
        }
        executor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "epc-urr-poller");
            t.setDaemon(true);
            return t;
        });
        executor.scheduleWithFixedDelay(this::tickSafely,
                pollIntervalMs, pollIntervalMs, TimeUnit.MILLISECONDS);
    }

    public synchronized void stop() {
        if (executor != null) {
            executor.shutdownNow();
            executor = null;
        }
    }

    public synchronized boolean running() {
        return executor != null;
    }

    /** One polling pass; exposed for deterministic tests outside the scheduler. */
    public void tick() {
        pruneRemoved();
        Map<UrrKey, UrrSample> cumulative;
        try {
            cumulative = sampler.sample();
        } catch (RuntimeException e) {
            LOG.warn("urr sampler failed: {}", e.toString());
            return;
        }
        feedDeltas(cumulative);
        Map<Long, List<PfcpUsageReport>> bySeid = new LinkedHashMap<>();
        Instant now = clock.instant();
        List<UrrKey> keys = new ArrayList<>(registry.keys());
        keys.sort(Comparator.comparing(UrrKey::id));
        for (UrrKey key : keys) {
            LinuxUrrSpec spec = registry.spec(key).orElse(null);
            if (spec == null) {
                continue;
            }
            LinuxUrrUsage pending = registry.readCounter(key).orElse(null);
            if (pending == null) {
                continue;
            }
            long pendingBytes = pending.deltaUplinkBytes() + pending.deltaDownlinkBytes();
            // Time metering starts at the first observation (TS 29.244 §5.2.2.2.1: "when the first
            // packet is received"); the TIMTH duration is measured from the last report.
            Instant last = lastReportAt.get(key);
            long elapsedSeconds = last == null ? 0 : Math.max(0, Duration.between(last, now).toSeconds());
            // TS 29.244 §5.2.2.1 / §5.2.2.2.1: report only on a provisioned trigger; a delta that
            // has not reached a threshold stays accumulated in the registry for the next tick.
            int trigger = triggerOf(spec, pendingBytes, elapsedSeconds);
            if (trigger == 0) {
                lastReportAt.putIfAbsent(key, now);
                continue;
            }
            int duration = (int) Math.min(Integer.MAX_VALUE, elapsedSeconds);
            PfcpUsageReport pfcpReport = new PfcpUsageReport(spec.urrId(), trigger,
                    pending.deltaUplinkBytes(), pending.deltaDownlinkBytes(), duration);
            registry.commit(key);
            bySeid.computeIfAbsent(spec.seid(), k -> new ArrayList<>()).add(pfcpReport);
            lastReportAt.put(key, now);
        }
        registry.persistThrottled();
        for (Map.Entry<Long, List<PfcpUsageReport>> e : bySeid.entrySet()) {
            try {
                sink.report(e.getKey(), List.copyOf(e.getValue()));
            } catch (RuntimeException ex) {
                LOG.warn("urr report sink failed seid={} err={}", e.getKey(), ex.toString());
            }
        }
    }

    /**
     * The trigger a URR reports on, or 0 when no provisioned trigger fired yet (the delta
     * accumulates). Truthful labelling per TS 29.244 §8.2.19: VOLTH only when the volume threshold
     * is provisioned and reached, TIMTH only when the time threshold is provisioned and elapsed,
     * PERIO only when periodic reporting is provisioned and this tick is its due time.
     */
    static int triggerOf(LinuxUrrSpec spec, long pendingBytes, long elapsedSeconds) {
        int triggers = spec.reportingTriggers();
        if ((triggers & PfcpIe.UT_VOLTH) != 0 && spec.volumeThresholdBytes() > 0
                && pendingBytes >= spec.volumeThresholdBytes()) {
            return PfcpIe.UT_VOLTH;
        }
        if ((triggers & PfcpIe.UT_TIMTH) != 0 && spec.timeThresholdSeconds() > 0
                && elapsedSeconds >= spec.timeThresholdSeconds()) {
            return PfcpIe.UT_TIMTH;
        }
        if ((triggers & PfcpIe.UT_PERIO) != 0 && spec.measurementPeriodSeconds() > 0
                && elapsedSeconds >= spec.measurementPeriodSeconds()) {
            return PfcpIe.UT_PERIO;
        }
        return 0;
    }

    private void feedDeltas(Map<UrrKey, UrrSample> cumulative) {
        for (Map.Entry<UrrKey, UrrSample> e : cumulative.entrySet()) {
            UrrKey key = e.getKey();
            if (!registry.contains(key)) {
                continue;
            }
            UrrSample current = e.getValue() == null ? new UrrSample(0, 0) : e.getValue();
            UrrSample prev = lastSampled.put(key, current);
            long uplink;
            long downlink;
            if (prev == null) {
                // First sight: count only bytes beyond the registry's restored baseline,
                // never the whole history (JVM restart must not double count).
                LinuxUrrUsage known = registry.readCounter(key).orElse(null);
                uplink = current.uplinkBytes() - (known == null ? 0 : known.uplinkCumulativeBytes());
                downlink = current.downlinkBytes() - (known == null ? 0 : known.downlinkCumulativeBytes());
            } else {
                uplink = current.uplinkBytes() - prev.uplinkBytes();
                downlink = current.downlinkBytes() - prev.downlinkBytes();
            }
            if (uplink < 0 || downlink < 0) {
                // Daemon counter reset (restart): re-base, no report for that direction.
                LOG.info("urr counter reset key={} prev={} current={}", key,
                        prev == null ? "restored-baseline" : prev, current);
            }
            if (uplink > 0 || downlink > 0) {
                registry.addBytes(key, Math.max(0, uplink), Math.max(0, downlink));
            }
        }
    }

    /**
     * A session can be deleted and re-created with the same (SEID, URR-ID): its old daemon
     * counter sample must not leak into the new session's first delta.
     */
    private void pruneRemoved() {
        for (UrrKey key : registry.drainRemoved()) {
            lastSampled.remove(key);
            lastReportAt.remove(key);
        }
        lastSampled.keySet().removeIf(key -> !registry.contains(key));
        lastReportAt.keySet().removeIf(key -> !registry.contains(key));
    }

    private void tickSafely() {
        try {
            tick();
        } catch (Throwable t) {
            LOG.warn("urr poll tick failed: {}", t.toString());
        }
    }
}
