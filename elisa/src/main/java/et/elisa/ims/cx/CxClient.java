package et.elisa.ims.cx;

import com.microjainslee.api.RaCommandPort;
import com.microjainslee.ra.diameter.command.SendDiameterRequest;
import et.elisa.ims.config.ImsRoleFlags;
import et.elisa.ims.hss.HssLiteService;
import io.quarkus.runtime.StartupEvent;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * Cx client (S-CSCF / I-CSCF side of TS 29.229).
 *
 * <p>{@code sf.ims.hss.mode=remote} (default) is Diameter only: a REGISTER / INVITE is
 * answered 504 when no peer is CER/CEA ready or when the request deadline passes.
 * There is no HSS-lite fallback. {@code embedded} is the explicit single-box lab mode
 * that serves Cx from the local HSS-lite.</p>
 *
 * <p>Requests are asynchronous: the pending SIP transaction state is kept keyed by
 * Diameter Session-Id with a deadline and continued from the answer event. No SBB
 * thread waits for an answer.</p>
 */
@ApplicationScoped
public class CxClient {

    private static final Logger LOG = LogManager.getLogger(CxClient.class);

    public static final String MODE_REMOTE = "remote";
    public static final String MODE_EMBEDDED = "embedded";

    /** How a Cx request ended. */
    public enum Outcome { ANSWER, TIMEOUT, LINK_DOWN }

    /** One Cx request outcome handed to the continuation. */
    public record CxAnswer(Outcome outcome, Map<Integer, String> avps) {

        public CxAnswer {
            if (avps == null || avps.isEmpty()) {
                avps = Map.of();
            } else {
                java.util.LinkedHashMap<Integer, String> clean = new java.util.LinkedHashMap<>();
                for (Map.Entry<Integer, String> e : avps.entrySet()) {
                    if (e.getKey() != null && e.getValue() != null) {
                        clean.put(e.getKey(), e.getValue());
                    }
                }
                avps = Map.copyOf(clean);
            }
        }

        public static CxAnswer answer(Map<Integer, String> avps) {
            return new CxAnswer(Outcome.ANSWER, avps);
        }

        public static CxAnswer timeout() {
            return new CxAnswer(Outcome.TIMEOUT, Map.of(CxCodec.RESULT_CODE, "3002"));
        }

        public static CxAnswer linkDown() {
            return new CxAnswer(Outcome.LINK_DOWN, Map.of());
        }

        /** True when the HSS answered (even with an error Result-Code). */
        public boolean available() {
            return outcome == Outcome.ANSWER;
        }

        public boolean timedOut() {
            return outcome == Outcome.TIMEOUT;
        }

        public boolean isLinkDown() {
            return outcome == Outcome.LINK_DOWN;
        }
        public String resultCode() {
            return avps.get(CxCodec.RESULT_CODE);
        }
    }

    /** Continuation run once per request: answer, deadline or link failure. */
    @FunctionalInterface
    public interface CxCallback {
        void onAnswer(CxAnswer answer);
    }

    @Inject ImsRoleFlags roles;
    @Inject HssLiteService hss;
    @Inject DiameterRaBridge diameter;

    @ConfigProperty(name = "sf.ims.hss.mode", defaultValue = "remote")
    String hssMode;

    @ConfigProperty(name = "sf.ims.cx.request-timeout-ms", defaultValue = "3000")
    long requestTimeoutMs;

    @ConfigProperty(name = "sf.ims.cx.log-rate-limit-ms", defaultValue = "10000")
    long logRateLimitMs;

    @ConfigProperty(name = "sf.ims.cx.destination-host", defaultValue = "hss.ims.lab")
    String destHost;

    @ConfigProperty(name = "sf.ims.cx.destination-realm", defaultValue = "ims.lab")
    String destRealm;

    private static final int MAX_PENDING = 100_000;

    private volatile RaCommandPort diameterRa;
    private final ConcurrentHashMap<String, Pending> pending = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> pendingByKey = new ConcurrentHashMap<>();
    private final AtomicLong lastLinkErrorAt = new AtomicLong();
    private volatile ScheduledExecutorService deadlineExec;

    private static final class Pending {
        final String sessionId;
        final String dedupeKey;
        final int command;
        final CxCallback callback;
        volatile ScheduledFuture<?> deadline;

        Pending(String sessionId, String dedupeKey, int command, CxCallback callback) {
            this.sessionId = sessionId;
            this.dedupeKey = dedupeKey;
            this.command = command;
            this.callback = callback;
        }
    }

    public void bindDiameter(RaCommandPort port) {
        this.diameterRa = port;
    }

    public boolean embedded() {
        return MODE_EMBEDDED.equalsIgnoreCase(hssMode == null ? "" : hssMode.trim());
    }

    public String mode() {
        return embedded() ? MODE_EMBEDDED : MODE_REMOTE;
    }

    public int pendingCount() {
        return pending.size();
    }

    /** Cx link truth for {@code /admin/status}: ready only on CER/CEA. */
    public boolean linkUp() {
        return diameter != null && diameter.peerReady();
    }

    /** Embedded mode is a lab shortcut, never a silent production default. */
    void onStart(@Observes StartupEvent ev) {
        String raw = hssMode == null ? "" : hssMode.trim();
        if (!raw.isEmpty() && !MODE_REMOTE.equalsIgnoreCase(raw)
                && !MODE_EMBEDDED.equalsIgnoreCase(raw)) {
            LOG.error("sf.ims.hss.mode='{}' is not remote|embedded — using remote "
                    + "(no HSS-lite fallback)", raw);
        }
        if (embedded()) {
            LOG.warn("sf.ims.hss.mode=embedded — single-box lab: Cx is served by the local "
                    + "HSS-lite, no Diameter link. Use remote for a real HSS.");
        } else {
            LOG.info("Cx mode=remote (no HSS-lite fallback) peerReady={}", linkUp());
        }
    }

    // ── Cx operations ───────────────────────────────────────────────────

    public void uar(String impi, String impu, String dedupeKey, CxCallback cb) {
        request(CxCodec.UAR, CxCodec.uarAvps(impi, impu), dedupeKey, cb,
                () -> hss.handleUar(impi, impu));
    }

    public void lir(String impu, String dedupeKey, CxCallback cb) {
        request(CxCodec.LIR, CxCodec.lirAvps(impu), dedupeKey, cb,
                () -> hss.handleLir(impu));
    }

    public void mar(String impi, String impu, String dedupeKey, CxCallback cb) {
        request(CxCodec.MAR, CxCodec.marAvps(impi, impu, serverName()), dedupeKey, cb,
                () -> hss.handleMar(impi, impu, serverName(), null, null, dedupeKey, null));
    }

    /** Synchronisation-failure MAR: RAND ‖ AUTS from the UE (TS 33.203 §6.1.2). */
    public void marResync(String impi, String impu, String dedupeKey, String randAutsHex, CxCallback cb) {
        request(CxCodec.MAR, CxCodec.marResyncAvps(impi, impu, serverName(), randAutsHex), dedupeKey, cb,
                () -> hss.handleMar(impi, impu, serverName(), null, null, dedupeKey, randAutsHex));
    }

    /** SAR with the TS 29.228 Server-Assignment-Type (1 registration, 5 deregistration, 4 timeout). */
    public void sar(String impi, String impu, int assignmentType, String dedupeKey, CxCallback cb) {
        request(CxCodec.SAR, CxCodec.sarAvps(impi, impu, serverName(), assignmentType), dedupeKey, cb,
                () -> hss.handleSar(impi, impu, assignmentType));
    }

    private String serverName() {
        return roles == null || roles.scscfUri() == null ? "" : roles.scscfUri();
    }

    /**
     * Send one Cx request, or serve it from the local HSS-lite in embedded mode.
     * The callback runs exactly once: immediately on link failure or embedded
     * answer, later from {@link #onAnswer} / the deadline.
     */
    private void request(int cmd, Map<Integer, String> avps, String dedupeKey, CxCallback cb,
                         Supplier<Map<Integer, String>> local) {
        if (cb == null) {
            return;
        }
        if (embedded()) {
            Map<Integer, String> answer;
            try {
                answer = local == null ? Map.of() : local.get();
            } catch (RuntimeException ex) {
                LOG.error("Cx embedded cmd={} failed: {}", cmd, ex.toString(), ex);
                cb.onAnswer(CxAnswer.linkDown());
                return;
            }
            cb.onAnswer(CxAnswer.answer(answer));
            return;
        }
        if (diameter == null || !diameter.peerReady()) {
            linkDownError(cmd);
            cb.onAnswer(CxAnswer.linkDown());
            return;
        }
        RaCommandPort port = diameterRa;
        if (port == null) {
            linkDownError(cmd);
            cb.onAnswer(CxAnswer.linkDown());
            return;
        }
        if (pending.size() >= MAX_PENDING) {
            LOG.error("Cx pending map full ({}), rejecting cmd={}", pending.size(), cmd);
            cb.onAnswer(CxAnswer.linkDown());
            return;
        }
        String sessionId = "cx-" + UUID.randomUUID();
        if (dedupeKey != null && pendingByKey.putIfAbsent(dedupeKey, sessionId) != null) {
            LOG.debug("Cx retransmission suppressed cmd={} key={}", cmd, dedupeKey);
            return;
        }
        Pending p = new Pending(sessionId, dedupeKey, cmd, cb);
        pending.put(sessionId, p);
        try {
            port.sendCommand(new SendDiameterRequest(sessionId, CxCodec.CX_APP_ID, cmd,
                    destinationHost(), destinationRealm(), Map.of(), CxCodec.toWire(avps)));
        } catch (RuntimeException ex) {
            LOG.error("Cx send failed cmd={} session={}: {}", cmd, sessionId, ex.toString(), ex);
            complete(sessionId, CxAnswer.linkDown());
            return;
        }
        if (pending.containsKey(sessionId)) {
            try {
                p.deadline = scheduleDeadline(sessionId);
            } catch (RuntimeException ex) {
                LOG.error("Cx deadline scheduling failed cmd={} session={}: {}",
                        cmd, sessionId, ex.toString());
                complete(sessionId, CxAnswer.linkDown());
            }
        }
    }

    /** Diameter answer for {@code sessionId} (called by {@link DiameterCxSbb}). */
    public void onAnswer(String sessionId, Map<Integer, String> avps) {
        complete(sessionId, CxAnswer.answer(avps));
    }

    /**
     * Give up a request that is still waiting for its answer (the SIP request behind it was cancelled).
     *
     * @return true when it was pending; its callback will not run any more
     */
    public boolean abandon(String dedupeKey) {
        String sessionId = dedupeKey == null ? null : pendingByKey.remove(dedupeKey);
        Pending p = sessionId == null ? null : pending.remove(sessionId);
        if (p == null) {
            return false;
        }
        ScheduledFuture<?> d = p.deadline;
        if (d != null) {
            d.cancel(false);
        }
        return true;
    }

    /** Deadline expiry (also the test hook for the timer). */
    public void onTimeout(String sessionId) {
        complete(sessionId, CxAnswer.timeout());
    }

    private void complete(String sessionId, CxAnswer answer) {
        if (sessionId == null) {
            return;
        }
        Pending p = pending.remove(sessionId);
        if (p == null) {
            return;
        }
        if (p.dedupeKey != null) {
            pendingByKey.remove(p.dedupeKey, sessionId);
        }
        ScheduledFuture<?> d = p.deadline;
        if (d != null) {
            d.cancel(false);
        }
        try {
            p.callback.onAnswer(answer);
        } catch (RuntimeException ex) {
            LOG.error("Cx continuation failed cmd={} session={}: {}",
                    p.command, sessionId, ex.toString(), ex);
        }
    }

    private ScheduledFuture<?> scheduleDeadline(String sessionId) {
        long ms = requestTimeoutMs > 0 ? requestTimeoutMs : 3000;
        return executor().schedule(() -> {
            LOG.warn("Cx request deadline {}ms reached session={}", ms, sessionId);
            onTimeout(sessionId);
        }, ms, TimeUnit.MILLISECONDS);
    }

    private ScheduledExecutorService executor() {
        ScheduledExecutorService e = deadlineExec;
        if (e == null) {
            synchronized (this) {
                if (deadlineExec == null) {
                    deadlineExec = Executors.newSingleThreadScheduledExecutor(r -> {
                        Thread t = new Thread(r, "cx-deadline");
                        t.setDaemon(true);
                        return t;
                    });
                }
                e = deadlineExec;
            }
        }
        return e;
    }

    /** ERROR at most once per {@code sf.ims.cx.log-rate-limit-ms}: a down link must not flood. */
    private void linkDownError(int cmd) {
        long now = System.currentTimeMillis();
        long window = logRateLimitMs > 0 ? logRateLimitMs : 10_000;
        long prev = lastLinkErrorAt.get();
        if (now - prev >= window && lastLinkErrorAt.compareAndSet(prev, now)) {
            LOG.error("Cx link DOWN cmd={} mode=remote peerReady=false bound={} — "
                            + "answering 504, no HSS-lite fallback",
                    cmd, diameter != null && diameter.bound());
        }
    }

    private String destinationHost() {
        return destHost == null || destHost.isBlank() ? "hss.ims.lab" : destHost;
    }

    private String destinationRealm() {
        return destRealm == null || destRealm.isBlank() ? "ims.lab" : destRealm;
    }

    @PreDestroy
    void stop() {
        ScheduledExecutorService e = deadlineExec;
        if (e != null) {
            e.shutdownNow();
        }
    }
}
