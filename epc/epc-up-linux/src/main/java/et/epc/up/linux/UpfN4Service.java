package et.epc.up.linux;

import com.microjainslee.api.RaCommandPort;
import com.microjainslee.ra.pfcp.PfcpFar;
import com.microjainslee.ra.pfcp.PfcpFteid;
import com.microjainslee.ra.pfcp.PfcpIe;
import com.microjainslee.ra.pfcp.PfcpIes;
import com.microjainslee.ra.pfcp.PfcpMessage;
import com.microjainslee.ra.pfcp.PfcpSessionState;
import com.microjainslee.ra.pfcp.PfcpUrr;
import com.microjainslee.ra.pfcp.PfcpUsageReport;
import com.microjainslee.ra.pfcp.command.SendPfcpMessage;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * User-plane control service of the epc-up-linux module: owns the epc-upd link, the PFCP session
 * table, and the URR counter registry. It serialises the daemon exchanges (the SBB event
 * thread never blocks on the socket), replays installed sessions after a daemon restart, and
 * sends Session Reports (downlink data / usage) to the CP peer that owns each session.
 */
public final class UpfN4Service implements AutoCloseable {

    private static final Logger LOG = LogManager.getLogger(UpfN4Service.class);
    private static final Duration DEFAULT_PING_INTERVAL = Duration.ofSeconds(5);

    private final UpdClient upd;
    private final UpfSessionTable sessions;
    private final LinuxUrrRegistry urr;
    private final ConcurrentHashMap<Long, Map<Integer, String>> sdfFlows = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, Map<Integer, PfcpUrr>> urrDefinitions = new ConcurrentHashMap<>();
    private final Executor executor;
    private final ExecutorService ownedExecutor;
    private final Duration pingInterval;
    /**
     * One queue for the node: a re-attach deletes the old session and establishes a new one with the same UE address
     * under another SEID, and the daemon must see them in the order they arrived. The daemon is single threaded anyway.
     */
    private final SerialQueue queue;
    private final AtomicInteger pending = new AtomicInteger();
    private final Object idleLock = new Object();
    private final AtomicInteger sequence = new AtomicInteger(1);

    private volatile RaCommandPort pfcpPort;
    private volatile UpdClient.Watch watch;
    private volatile boolean linkUp;
    private volatile String linkEvidence = "not probed";
    private volatile boolean started;
    private ExecutorService replayExecutor;
    private ScheduledExecutorService pingWatchdog;

    public UpfN4Service(UpdClient upd, UpfSessionTable sessions, LinuxUrrRegistry urr) {
        this(upd, sessions, urr, Executors.newVirtualThreadPerTaskExecutor(), DEFAULT_PING_INTERVAL);
    }

    /**
     * @param executor      runs the per-SEID ordered exchanges (virtual threads in production)
     * @param pingInterval  link watchdog cadence; zero/negative disables it (tests)
     */
    public UpfN4Service(UpdClient upd, UpfSessionTable sessions, LinuxUrrRegistry urr,
                        Executor executor, Duration pingInterval) {
        this(upd, sessions, urr, executor, pingInterval,
                executor instanceof ExecutorService service ? service : null);
    }

    private UpfN4Service(UpdClient upd, UpfSessionTable sessions, LinuxUrrRegistry urr,
                         Executor executor, Duration pingInterval, ExecutorService ownedExecutor) {
        this.upd = Objects.requireNonNull(upd, "upd");
        this.sessions = Objects.requireNonNull(sessions, "sessions");
        this.urr = Objects.requireNonNull(urr, "urr");
        this.executor = Objects.requireNonNull(executor, "executor");
        this.ownedExecutor = ownedExecutor;
        this.queue = new SerialQueue(executor);
        this.pingInterval = pingInterval == null ? Duration.ZERO : pingInterval;
    }

    public UpdClient upd() {
        return upd;
    }

    public UpfSessionTable sessions() {
        return sessions;
    }

    public LinuxUrrRegistry urr() {
        return urr;
    }

    /** SDF filters retained because the installed PfcpPdr record has no SDF component. */
    public Map<Integer, String> sdfFlows(long seid) {
        return sdfFlows.getOrDefault(seid, Map.of());
    }

    /** URR definitions retained for subsequent Update URR operations. */
    public Map<Integer, PfcpUrr> urrDefinitions(long seid) {
        return urrDefinitions.getOrDefault(seid, Map.of());
    }

    /** {@code pfcp-ra} command port, bound by the host once the RA is registered. */
    public void attachPfcp(RaCommandPort port) {
        this.pfcpPort = port;
    }

    /** Last PING result: the UP link is up only while the daemon answers PING. */
    public boolean linkUp() {
        return linkUp;
    }

    public String linkEvidence() {
        return linkEvidence;
    }

    /** PING now and refresh the link state (the watchdog does this periodically too). */
    public boolean pingNow() {
        try {
            UpdPing ping = upd.ping();
            linkUp = true;
            linkEvidence = "PING OK version=" + ping.version() + " sessions=" + ping.sessions();
        } catch (RuntimeException e) {
            if (linkUp) {
                LOG.warn("epc-upd PING failed: {}", e.toString());
            }
            linkUp = false;
            linkEvidence = "PING failed: " + e.getMessage();
        }
        return linkUp;
    }

    /**
     * JVM start: PING, then FLUSH (stale daemon sessions from a previous process), then replay
     * what this JVM already holds, then WATCH for downlink notifications.
     */
    public synchronized void start() {
        if (started) {
            return;
        }
        started = true;
        replayExecutor = Executors.newSingleThreadExecutor(r ->
                Thread.ofPlatform().daemon(true).name("epc-upd-replay").unstarted(r));
        if (pingNow()) {
            try {
                upd.flush();
                LOG.info("epc-upd FLUSH done at start");
            } catch (RuntimeException e) {
                LOG.warn("epc-upd FLUSH failed: {}", e.toString());
            }
            replayAll();
        } else {
            LOG.warn("epc-upd not reachable at {}: UP link down until it answers", upd.socket());
        }
        upd.setReconnectListener(this::onReconnect);
        watch = upd.watch(this::onDdn, this::onEi);
        if (!pingInterval.isZero() && !pingInterval.isNegative()) {
            pingWatchdog = Executors.newSingleThreadScheduledExecutor(r ->
                    Thread.ofPlatform().daemon(true).name("epc-upd-ping").unstarted(r));
            long ms = pingInterval.toMillis();
            pingWatchdog.scheduleWithFixedDelay(this::pingNow, ms, ms, TimeUnit.MILLISECONDS);
        }
    }

    public boolean started() {
        return started;
    }

    @Override
    public synchronized void close() {
        UpdClient.Watch w = watch;
        watch = null;
        if (w != null) {
            w.close();
        }
        if (pingWatchdog != null) {
            pingWatchdog.shutdownNow();
            pingWatchdog = null;
        }
        awaitIdle(1000);
        if (replayExecutor != null) {
            replayExecutor.shutdownNow();
            replayExecutor = null;
        }
        try {
            urr.persist();
        } catch (RuntimeException e) {
            LOG.warn("URR baseline persist on shutdown failed: {}", e.toString());
        }
        upd.close();
        if (ownedExecutor != null) {
            ownedExecutor.shutdownNow();
        }
        started = false;
    }

    /** Runs {@code task} after every earlier task, off the caller thread. */
    public void enqueue(long seid, Runnable task) {
        Objects.requireNonNull(task, "task");
        pending.incrementAndGet();
        queue.execute(() -> {
            try {
                task.run();
            } catch (RuntimeException e) {
                LOG.warn("UP N4 task failed seid={}: {}", seid, e.toString());
            } finally {
                if (pending.decrementAndGet() == 0) {
                    synchronized (idleLock) {
                        idleLock.notifyAll();
                    }
                }
            }
        });
    }

    /** Waits until every queued exchange ran (tests, shutdown). */
    public void awaitIdle(long timeoutMs) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(0, timeoutMs));
        synchronized (idleLock) {
            while (pending.get() > 0) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) {
                    return;
                }
                try {
                    idleLock.wait(Math.max(1, TimeUnit.NANOSECONDS.toMillis(remaining)));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    /** Commits the new session state and URR context after the daemon accepted the PUT. */
    public void commitSession(long seid, PfcpSessionState before, PfcpSessionState after,
                              InetSocketAddress peer, Map<Integer, PfcpUrr> urrDefinitions) {
        commitSession(seid, before, after, peer, urrDefinitions, sdfFlows(seid));
    }

    /** Commits the RA session state and the PDI SDF metadata after the daemon accepted the PUT. */
    public void commitSession(long seid, PfcpSessionState before, PfcpSessionState after,
                              InetSocketAddress peer, Map<Integer, PfcpUrr> urrDefinitions,
                              Map<Integer, String> nextSdfFlows) {
        sessions.put(seid, after, peer);
        if (nextSdfFlows == null || nextSdfFlows.isEmpty()) {
            sdfFlows.remove(seid);
        } else {
            sdfFlows.put(seid, Map.copyOf(nextSdfFlows));
        }
        Set<Integer> beforeIds = UpfSessionCodec.urrIds(before);
        Set<Integer> afterIds = UpfSessionCodec.urrIds(after);
        Map<Integer, PfcpUrr> activeDefinitions = new java.util.LinkedHashMap<>();
        if (urrDefinitions != null) {
            for (int id : afterIds) {
                PfcpUrr definition = urrDefinitions.get(id);
                if (definition != null) {
                    activeDefinitions.put(id, definition);
                }
            }
        }
        if (activeDefinitions.isEmpty()) {
            this.urrDefinitions.remove(seid);
        } else {
            this.urrDefinitions.put(seid, Map.copyOf(activeDefinitions));
        }
        try {
            for (int urrId : afterIds) {
                UrrKey key = new UrrKey(seid, urrId);
                PfcpUrr definition = activeDefinitions.get(urrId);
                if (definition != null) {
                    urr.create(key, LinuxUrrSpec.of(key, definition));
                } else {
                    urr.ensure(key);
                }
            }
            for (int urrId : beforeIds) {
                if (!afterIds.contains(urrId)) {
                    urr.remove(new UrrKey(seid, urrId));
                }
            }
        } catch (RuntimeException e) {
            // The daemon already holds the rules: keep the session state, surface the
            // charging-context failure instead of dropping the CP's accepted answer.
            LOG.warn("URR context update failed seid={}: {}", seid, e.toString());
        }
    }

    /** Drops a session and its URR counters (daemon deletion or NOTFOUND). */
    public void forget(long seid) {
        sessions.remove(seid);
        sdfFlows.remove(seid);
        urrDefinitions.remove(seid);
        urr.removeSession(seid);
    }

    /** Re-PUT every session this JVM holds (daemon restart or start after FLUSH). */
    public void replayAll() {
        for (Map.Entry<Long, PfcpSessionState> e : sessions.snapshot().entrySet()) {
            try {
                upd.put(e.getKey(), UpfSessionCodec.rules(e.getKey(), e.getValue(),
                        sdfFlows(e.getKey()), Set.of()));
            } catch (RuntimeException ex) {
                LOG.warn("epc-upd replay failed seid={}: {}", e.getKey(), ex.toString());
                return;
            }
        }
        LOG.info("epc-upd replay done sessions={}", sessions.size());
    }

    /** PFCP Session Report (Usage Report) toward the CP peer that owns the session. */
    public void reportUsage(long seid, List<PfcpUsageReport> reports) {
        if (reports == null || reports.isEmpty()) {
            return;
        }
        InetSocketAddress peer = sessions.peer(seid);
        if (peer == null) {
            LOG.warn("usage report for unknown seid={} dropped (no CP peer)", seid);
            return;
        }
        RaCommandPort port = pfcpPort;
        if (port == null) {
            LOG.warn("usage report seid={} not sent: pfcp-ra is not bound", seid);
            return;
        }
        List<PfcpIe> ies = new ArrayList<>(reports.size() + 1);
        ies.add(PfcpIes.reportType(PfcpIe.REPORT_TYPE_USAR));
        for (PfcpUsageReport report : reports) {
            ies.add(PfcpIes.usageReport(PfcpIe.USAGE_REPORT_SRR, report));
        }
        port.sendCommand(new SendPfcpMessage(
                PfcpMessage.sessionReportRequest(seid, nextSequence(), ies), peer));
        LOG.debug("PFCP Session Report (USAR) sent seid={} reports={} peer={}", seid, reports.size(), peer);
    }

    private void onReconnect() {
        LOG.info("epc-upd reconnected: replaying {} sessions", sessions.size());
        ExecutorService replay = replayExecutor;
        if (replay != null) {
            try {
                replay.execute(this::replayAll);
            } catch (RejectedExecutionException e) {
                LOG.debug("epc-upd replay rejected: {}", e.toString());
            }
        }
    }

    private void onDdn(UpdDdn ddn) {
        enqueue(ddn.seid(), () -> sendDdn(ddn));
    }

    private void onEi(UpdErrorIndication ei) {
        enqueue(ei.seid(), () -> sendEi(ei));
    }

    /**
     * PFCP Session Report (Report Type ERIR + Error Indication Report, TS 29.244 §5.10 and
     * §7.5.8.4) toward the CP peer that owns the session. The reported remote F-TEID is the one
     * the session's FAR actually uses (its interface type comes from the PFCP state, which the
     * GTP-U Error Indication does not carry).
     */
    private void sendEi(UpdErrorIndication ei) {
        PfcpSessionState state = sessions.get(ei.seid());
        if (state == null) {
            LOG.warn("Error Indication for unknown seid={} teid={}", ei.seid(),
                    Integer.toUnsignedString(ei.remoteTeid()));
            return;
        }
        PfcpFteid remote = null;
        for (PfcpFar far : state.fars().values()) {
            PfcpFteid candidate = far.remote();
            if (candidate != null && candidate.teid() == ei.remoteTeid()
                    && ei.remoteAddress().equals(candidate.address())) {
                remote = candidate;
                break;
            }
        }
        if (remote == null) {
            LOG.warn("Error Indication seid={} names no FAR remote F-TEID: teid={} addr={}",
                    ei.seid(), Integer.toUnsignedString(ei.remoteTeid()), ei.remoteAddress());
            return;
        }
        InetSocketAddress peer = sessions.peer(ei.seid());
        if (peer == null) {
            LOG.warn("Error Indication seid={} dropped: no CP peer", ei.seid());
            return;
        }
        RaCommandPort port = pfcpPort;
        if (port == null) {
            LOG.warn("Error Indication seid={} not sent: pfcp-ra is not bound", ei.seid());
            return;
        }
        List<PfcpIe> ies = List.of(PfcpIes.reportType(PfcpIe.REPORT_TYPE_ERIR),
                PfcpIes.errorIndicationReport(List.of(remote)));
        port.sendCommand(new SendPfcpMessage(
                PfcpMessage.sessionReportRequest(ei.seid(), nextSequence(), ies), peer));
        LOG.info("PFCP Session Report (ERIR) sent seid={} remote={}", ei.seid(), remote);
    }

    /** PFCP Session Report (Report Type DLDR + Downlink Data Report, TS 29.244 §7.5.8). */
    private void sendDdn(UpdDdn ddn) {
        InetSocketAddress peer = sessions.peer(ddn.seid());
        if (peer == null) {
            LOG.warn("DDN for unknown seid={} pdr={}: no CP peer", ddn.seid(), ddn.pdrId());
            return;
        }
        RaCommandPort port = pfcpPort;
        if (port == null) {
            LOG.warn("DDN seid={} pdr={} not sent: pfcp-ra is not bound", ddn.seid(), ddn.pdrId());
            return;
        }
        List<PfcpIe> ies = List.of(
                PfcpIes.reportType(PfcpIe.REPORT_TYPE_DLDR),
                downlinkDataReport(ddn.pdrId()));
        port.sendCommand(new SendPfcpMessage(
                PfcpMessage.sessionReportRequest(ddn.seid(), nextSequence(), ies), peer));
        LOG.info("PFCP Session Report (DLDR) sent seid={} pdr={} peer={}",
                ddn.seid(), ddn.pdrId(), peer);
    }

    private int nextSequence() {
        return sequence.getAndIncrement() & 0xff_ffff;
    }

    /**
     * Downlink Data Report (TS 29.244 Table 7.5.8.2-1) with the PDR ID IE (type 56) inside. Every PFCP IE has a
     * 2-octet type and a 2-octet length (§8.1.1); the Rule ID is 2 octets (§8.2.36).
     */
    static PfcpIe downlinkDataReport(int pdrId) {
        if (pdrId < 0 || pdrId > 0xffff) {
            throw new IllegalArgumentException("PDR ID out of range: " + pdrId);
        }
        byte[] pdrIdIe = {(byte) (PfcpIe.PDR_ID >>> 8), (byte) PfcpIe.PDR_ID, 0, 2, (byte) (pdrId >>> 8), (byte) pdrId};
        return new PfcpIe(PfcpIe.DOWNLINK_DATA_REPORT, pdrIdIe);
    }
}
