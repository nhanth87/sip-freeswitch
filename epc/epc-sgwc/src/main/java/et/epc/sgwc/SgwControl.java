package et.epc.sgwc;

import com.microjainslee.api.RaCommandPort;
import com.microjainslee.ra.gtpv2c.GtpFteid;
import com.microjainslee.ra.gtpv2c.Gtpv2Ie;
import com.microjainslee.ra.gtpv2c.Gtpv2Ies;
import com.microjainslee.ra.gtpv2c.Gtpv2Message;
import com.microjainslee.ra.gtpv2c.Gtpv2MessageType;
import com.microjainslee.ra.gtpv2c.command.GtpEchoCommand;
import com.microjainslee.ra.gtpv2c.command.SendGtpv2Message;
import com.microjainslee.ra.pfcp.PfcpFteid;
import com.microjainslee.ra.pfcp.PfcpIe;
import com.microjainslee.ra.pfcp.PfcpIes;
import com.microjainslee.ra.pfcp.PfcpMessage;
import com.microjainslee.ra.pfcp.PfcpMessageType;
import com.microjainslee.ra.pfcp.PfcpSmReqFlags;
import com.microjainslee.ra.pfcp.command.PfcpAssociateCommand;
import com.microjainslee.ra.pfcp.command.PfcpSessionDeletion;
import com.microjainslee.ra.pfcp.command.PfcpSessionEstablishment;
import com.microjainslee.ra.pfcp.command.PfcpSessionModification;
import com.microjainslee.ra.pfcp.command.SendPfcpMessage;
import et.epc.api.ApnConfig;
import et.epc.api.BearerId;
import et.epc.api.Fteid;
import et.epc.api.Imsi;
import et.epc.api.SessionKeys;
import et.epc.api.UeAddresses;
import et.epc.api.cluster.EpcClusterConfig;
import et.epc.api.cluster.SessionCheckpoint;
import et.epc.api.cluster.SessionStore;
import et.epc.api.cluster.TeidAllocator;
import et.epc.pcef.ChargingId;
import et.epc.pcef.PolicyDecision;
import et.epc.pgwc.CreateSessionResult;
import et.epc.pgwc.PgwControl;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * SGW-C: S11 procedures, mobility anchor, Sxa PFCP. The default bearer is ack'd
 * only after PGW-C IP allocation, the Sxb rules and the Sxa rules are all
 * accepted by their UPs (PFCP Cause 1, TS 29.244 §7.5.2): every PFCP step is
 * send-and-return, completed by {@link #onPfcpEstablishmentResponse} /
 * {@link #onPfcpModificationResponse} or by the response timer
 * ({@link #onSxaEstablishTimeout} / {@link #onModifyTimeout}; {@code ra-pfcp}
 * raises no PFCP timeout event, so the timer lives here). PFCP-stage outcomes
 * are both returned to the event caller and pushed to {@link #addOutcomeListener
 * listeners} (exactly one pending entry completes, whichever path wins).
 *
 * <p>One PDN connection is one session, identified by [IMSI, EBI] (TS 29.274
 * §7.2.1). The S11 GTP-C tunnel is per UE (§5.5.2: TEID=0 in a Create Session
 * Request on S4/S11 only until the MME has obtained the SGW Control TEID "for
 * a given UE"; §7.2.1's header-TEID≠0 collision case; §7.2.21 Release Access
 * Bearers has no EBI and releases every PDN connection of the UE), so all PDN connections of an IMSI share one
 * S11-C TEID while each keeps its own S1-U / S5-U / S5-C TEIDs, Sxa SEID,
 * address and checkpoint row.
 *
 * <p>S5-C can run either in-process (lab fallback, {@code epc.s5c.wire=false}:
 * PGW-C PFCP phase → SGW-C PFCP phase) or on the wire (split SGW-C/PGW-C,
 * {@code epc.s5c.wire=true}: S11 → S5-C → Sxa). Nothing waits on the SBB thread.
 *
 * <p>User-plane F-TEIDs (S1-U, S5-U SGW) advertise the SGW-U address
 * ({@code sgwuUserAddress}); control-plane F-TEIDs (S11, S5-C) advertise
 * {@code localS11} — the eNB and the PGW-U must be able to reach the UP, not
 * this control node.
 */
public final class SgwControl {

    private static final Logger LOG = LogManager.getLogger(SgwControl.class);

    private final EpcClusterConfig cluster;
    private final TeidAllocator teids;
    private final SessionStore sessions;
    private final PgwControl pgw;
    private final RaCommandPort pfcp;
    private final RaCommandPort gtp;
    /** Default PFCP response timer when none is configured. */
    public static final long DEFAULT_PFCP_TIMEOUT_MS = 5_000L;

    private final boolean wire;
    private final InetSocketAddress pgwcPeer;
    /** Control-plane address advertised in S11 / S5-C F-TEIDs. */
    private final InetAddress localS11;
    /** User-plane (SGW-U) address advertised in S1-U / S5-U SGW F-TEIDs. */
    private final InetAddress sgwuUserAddress;
    private final InetSocketAddress sgwu;
    private final long pfcpTimeoutMs;
    private volatile BooleanSupplier endMarkerSupported = () -> false;
    private final AtomicLong seid;
    private final AtomicLong generation = new AtomicLong(1);
    private final AtomicInteger s5cSequence = new AtomicInteger(1);
    /** Pending S5-C procedures keyed by our S5-C TEID (the response's header TEID). */
    private final ConcurrentHashMap<Integer, PendingCreate> pendingCreates = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Integer, PendingDelete> pendingDeletes = new ConcurrentHashMap<>();
    /** S5-C sequence → S5-C TEID, for the RA's procedure timeout (keyed on sequence). */
    private final ConcurrentHashMap<Integer, Integer> pendingBySeq = new ConcurrentHashMap<>();
    /** Session id → GTP-C peers of that PDN connection (node-local cache of the checkpoint). */
    private final ConcurrentHashMap<String, ControlPeers> controlPeers = new ConcurrentHashMap<>();
    /** IMSI → the S11-C TEID of the UE's single S11 tunnel (cache of what the checkpoints hold). */
    private final ConcurrentHashMap<String, Integer> s11cByImsi = new ConcurrentHashMap<>();
    /** Sxa CP SEID → establishment in flight (awaiting the UP's response). */
    private final ConcurrentHashMap<Long, PendingSxaEstablish> pendingSxaEstablishments = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, ScheduledFuture<?>> sxaTimers = new ConcurrentHashMap<>();
    /** PGW CP SEID → in-process create waiting on the Sxb phase. */
    private final ConcurrentHashMap<Long, PendingPgwCreate> pendingPgwCreates = new ConcurrentHashMap<>();
    /** Sxa CP SEID → Modify Bearer in flight (awaiting the UP's response). */
    private final ConcurrentHashMap<Long, PendingModify> pendingModifications = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, ScheduledFuture<?>> modifyTimers = new ConcurrentHashMap<>();
    /** Sxa CP SEID → Release Access Bearers modification in flight (awaiting the UP's response). */
    private final ConcurrentHashMap<Long, ReleasePending> pendingReleases = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, ScheduledFuture<?>> releaseTimers = new ConcurrentHashMap<>();
    /** Outstanding GTP Downlink Data Notifications: DDN sequence ↔ Sxa SEID (cleared by the Ack). */
    private final ConcurrentHashMap<Integer, Long> ddnBySequence = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, Integer> ddnBySeid = new ConcurrentHashMap<>();
    /** {@code IMSI|EBI} of creates in flight across every phase (S11 retransmissions are dropped). */
    private final java.util.Set<String> createsInFlight = ConcurrentHashMap.newKeySet();
    /** S11 Create Bearer Response sequence → dedicated-bearer create relayed from S5 (pre-Sxa). */
    private final ConcurrentHashMap<Integer, PendingCreateBearer> pendingCreateBearers = new ConcurrentHashMap<>();
    /** Sxa CP SEID → the same create pending, awaiting the UP's Session Modification Response. */
    private final ConcurrentHashMap<Long, PendingDedicatedCreate> pendingDedicatedCreates = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, ScheduledFuture<?>> dedicatedCreateTimers = new ConcurrentHashMap<>();
    /** S11 Delete Bearer Response sequence → dedicated-bearer delete relayed from S5 (pre-Sxa). */
    private final ConcurrentHashMap<Integer, PendingDeleteBearer> pendingDeleteBearers = new ConcurrentHashMap<>();
    /** Sxa CP SEID → the same delete pending, awaiting the UP's Session Modification Response. */
    private final ConcurrentHashMap<Long, PendingDeleteBearer> pendingDedicatedDeletes = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, ScheduledFuture<?>> dedicatedDeleteTimers = new ConcurrentHashMap<>();
    /** S5-C sequence of a forwarded Delete Bearer Command → the PDN connection and MME it named. */
    private final ConcurrentHashMap<Integer, PendingBearerCommand> pendingBearerCommands = new ConcurrentHashMap<>();
    /** S11 sequence → whole-PDN Delete Bearer relayed S5→S11, awaiting the MME's response. */
    private final ConcurrentHashMap<Integer, PendingPdnDelete> pendingPdnDeletes = new ConcurrentHashMap<>();
    /** {@code IMSI|EBI} → node-local dedicated-bearer state (S1-U/S5-U F-TEIDs). */
    private final ConcurrentHashMap<String, DedicatedBearer> dedicated = new ConcurrentHashMap<>();
    private final CopyOnWriteArrayList<Consumer<Object>> outcomeListeners = new CopyOnWriteArrayList<>();
    private final ScheduledExecutorService pfcpTimers;

    /**
     * @param localS1u user-plane address advertised in S1-U / S5-U F-TEIDs (the
     *                 SGW-U's address in split deployments; combined lab nodes
     *                 pass their control address here as before)
     */
    public SgwControl(
            EpcClusterConfig cluster,
            SessionStore sessions,
            PgwControl pgw,
            RaCommandPort pfcp,
            InetAddress localS11,
            InetAddress localS1u,
            InetSocketAddress sgwu) {
        this(cluster, sessions, pgw, pfcp, localS11, localS1u, sgwu, null, false, null, DEFAULT_PFCP_TIMEOUT_MS);
    }

    public SgwControl(
            EpcClusterConfig cluster,
            SessionStore sessions,
            PgwControl pgw,
            RaCommandPort pfcp,
            InetAddress localS11,
            InetAddress sgwuUserAddress,
            InetSocketAddress sgwu,
            RaCommandPort gtp,
            boolean wire,
            InetSocketAddress pgwcPeer) {
        this(cluster, sessions, pgw, pfcp, localS11, sgwuUserAddress, sgwu, gtp, wire, pgwcPeer,
                DEFAULT_PFCP_TIMEOUT_MS);
    }

    /**
     * @param pfcpTimeoutMs Sxa response timer (establishment and modification phases)
     */
    public SgwControl(
            EpcClusterConfig cluster,
            SessionStore sessions,
            PgwControl pgw,
            RaCommandPort pfcp,
            InetAddress localS11,
            InetAddress sgwuUserAddress,
            InetSocketAddress sgwu,
            RaCommandPort gtp,
            boolean wire,
            InetSocketAddress pgwcPeer,
            long pfcpTimeoutMs) {
        this.cluster = Objects.requireNonNull(cluster);
        this.teids = new TeidAllocator(cluster.nodeIndex());
        this.sessions = Objects.requireNonNull(sessions);
        this.pgw = Objects.requireNonNull(pgw);
        this.pfcp = Objects.requireNonNull(pfcp);
        this.gtp = gtp;
        this.wire = wire;
        this.pgwcPeer = pgwcPeer;
        this.localS11 = Objects.requireNonNull(localS11);
        this.sgwuUserAddress = Objects.requireNonNull(sgwuUserAddress);
        this.sgwu = Objects.requireNonNull(sgwu);
        if (pfcpTimeoutMs <= 0) {
            throw new IllegalArgumentException("pfcpTimeoutMs must be > 0");
        }
        this.pfcpTimeoutMs = pfcpTimeoutMs;
        this.seid = new AtomicLong((((long) cluster.nodeIndex()) << 32) | 1_000L);
        this.pfcpTimers = Executors.newScheduledThreadPool(1, r -> {
            Thread t = new Thread(r, "sgwc-pfcp-timer");
            t.setDaemon(true);
            return t;
        });
        // In-process S5: the PGW-C Sxb completion chains into the Sxa phase here.
        this.pgw.addEstablishListener(this::onPgwEstablishOutcome);
    }

    /** Stop the PFCP response timers (host shutdown). */
    public void close() {
        pfcpTimers.shutdownNow();
    }

    /** Peer feature gate from pfcp-ra; SNDEM is sent only after the UP advertised EMPU. */
    public void setEndMarkerSupport(BooleanSupplier supported) {
        endMarkerSupported = Objects.requireNonNull(supported);
    }

    /**
     * Register a listener for PFCP-stage outcomes ({@link CreateOutcome} /
     * {@link ModifyOutcome} objects). Notified exactly once per completion, on
     * the PFCP response event and on timer expiry alike; the completed outcome
     * is also returned to the event caller, which must not answer twice.
     */
    public void addOutcomeListener(Consumer<Object> listener) {
        outcomeListeners.add(Objects.requireNonNull(listener));
    }

    /** An S11 Modify Bearer outcome: accepted (cause 16) with the SGW S1-U F-TEID, or rejected. */
    public record ModifyOutcome(S11Context s11, int s11cTeid, Fteid sgwS1u, int cause) {
        public boolean accepted() {
            return cause == GtpcShapes.CAUSE_ACCEPTED;
        }
    }

    /**
     * A Release Access Bearers outcome (TS 23.401 §5.3.5 steps 2-3): accepted (cause 16) only when
     * every Sxa Session Modification toward the SGW-U was accepted; a rejected or timed-out
     * modification is cause 72, never a silent success.
     */
    public record ReleaseAccessOutcome(S11Context s11, int s11cTeid, int cause) {
        public boolean accepted() {
            return cause == GtpcShapes.CAUSE_ACCEPTED;
        }
    }

    /** A GTP Downlink Data Notification (TS 29.274 §7.2.11) to send to the MME. */
    public record DownlinkNotification(InetSocketAddress mme, Gtpv2Message message) {}

    private record PendingPgwCreate(S11Context s11, Imsi imsi, ApnConfig apn, Fteid s11c, Fteid s1u,
                                    Fteid s5u, Fteid s5c) {}

    private record PendingSxaEstablish(S11Context s11, Imsi imsi, ApnConfig apn, Fteid s11c, Fteid s1u,
                                       Fteid s5u, Fteid s5c, CreateSessionResult pgwResult, long seid,
                                       byte[] modifiedBearerQos) {}

    private record PendingModify(S11Context s11, int s11cTeid, Fteid newEnbS1u, long seid) {}

    /**
     * One Release Access Bearers in flight: the Sxa modifications of every PDN connection on the
     * UE's S11-C tunnel. {@code remaining} counts the SEIDs whose PFCP response (or timer) is still
     * outstanding; {@code failed} latches the first rejection/timeout so the final outcome is never
     * reported as success.
     */
    private static final class ReleasePending {
        final S11Context s11;
        final int s11cTeid;
        final AtomicInteger remaining;
        final AtomicBoolean failed = new AtomicBoolean();

        ReleasePending(S11Context s11, int s11cTeid, int count) {
            this.s11 = s11;
            this.s11cTeid = s11cTeid;
            this.remaining = new AtomicInteger(count);
        }
    }

    /** The S11 transaction an SGW-C answers once its S5-C leg completes. */
    public record S11Context(InetSocketAddress mme, int sequence, byte recovery, Fteid mmeS11,
                             int ebi, byte[] bearerQos, List<Gtpv2Ie> passThrough) {
        public S11Context {
            Objects.requireNonNull(mme);
            passThrough = passThrough == null ? List.of() : List.copyOf(passThrough);
        }

        /** The Bearer QoS the PGW-C authorised replaces the requested one (TS 23.401 §5.3.2.1 step 15). */
        S11Context withBearerQos(byte[] authorised) {
            return authorised == null ? this
                    : new S11Context(mme, sequence, recovery, mmeS11, ebi, authorised, passThrough);
        }
    }

    /** An S11 Create Session outcome: accepted with its result, or rejected with a GTP cause. */
    public record CreateOutcome(S11Context s11, SgwCreateSessionResult result, int cause) {
        public boolean accepted() {
            return result != null;
        }
    }

    /** An S11 Delete Session outcome (always answered; cause 16 or the PGW-C's cause). */
    public record DeleteOutcome(S11Context s11, Fteid mmeS11, int cause) {}

    private record PendingCreate(S11Context s11, Imsi imsi, ApnConfig apn, Fteid s11c, Fteid s1u,
                                 Fteid s5c, Fteid s5u, int sequence) {}

    private record PendingDelete(S11Context s11, String sessionId, int sequence) {}

    /** A dedicated-bearer create relayed S5→S11, awaiting the MME's Create Bearer Response (then Sxa). */
    private record PendingCreateBearer(int s11Sequence, int s5Sequence, InetSocketAddress pgwc, Fteid pgwS5c,
                                       Fteid s5uPgw, Fteid s1uSgw, Fteid s5uSgw, long seid,
                                       byte[] bearerQos) {}

    /** A dedicated-bearer create in its Sxa phase, awaiting the UP's Session Modification Response. */
    private record PendingDedicatedCreate(InetSocketAddress pgwc, Fteid pgwS5c, Fteid s5uPgw,
                                          Fteid s1uSgw, Fteid s5uSgw, long seid, int ebi,
                                          Fteid enbS1u, int s5Sequence) {}

    /** A dedicated-bearer delete relayed S5→S11, awaiting the MME's Delete Bearer Response (then Sxa). */
    private record PendingDeleteBearer(int s11Sequence, int s5Sequence, InetSocketAddress pgwc, Fteid pgwS5c, long seid,
                                       List<Integer> ebis) {}

    /** A Delete Bearer Command relayed S11→S5: the PDN connection it named and the MME to answer. */
    private record PendingBearerCommand(String sessionId, Fteid mmeS11, int lbi) {}

    /** A whole-PDN Delete Bearer Request relayed S5→S11, awaiting the MME's Delete Bearer Response. */
    private record PendingPdnDelete(String sessionId, int lbi, int s5Sequence, InetSocketAddress pgwc,
                                    Fteid pgwS5c) {}

    /**
     * Node-local state of one dedicated bearer (TS 29.274 §7.2.3): its EBI and the S1-U / S5-U
     * F-TEIDs of its own GTP-U tunnel. Not checkpointed — a dedicated-bearer in flight across a
     * node failover is a documented gap (see REPORT).
     */
    public record DedicatedBearer(int ebi, Fteid s1uSgw, Fteid s5uSgw, Fteid s5uPgw, Fteid enbS1u) {}

    /**
     * Per-session control-plane peers. Kept in the {@link SessionCheckpoint} (shared store), the
     * map is a node-local cache: after a failover another node rebuilds them from the store.
     */
    public record ControlPeers(Fteid mmeS11, Fteid sgwS5c, Fteid pgwS5c, Fteid pgwS5u,
                               InetSocketAddress pgwc) {}

    /**
     * S11 Create Session. In-process S5 → the outcome now. Wire S5-C → a Create Session Request to
     * the PGW-C (TS 29.274 §7.2.1) and an empty result: the S11 answer follows
     * {@link #onS5cCreateResponse} or {@link #onS5cTimeout}. Never blocks the SBB thread — the
     * S5-C response is itself a SLEE event that a blocked router could not deliver.
     *
     * @param headerTeid TEID of the received Create Session Request header (0 = the MME has no
     *                   SGW TEID yet); TS 29.274 §7.2.1 collision handling
     */
    public Optional<CreateOutcome> beginCreateSession(
            Imsi imsi, ApnConfig apn, S11Context s11, Fteid pgwS5cFromMme, int headerTeid) {
        if (s11.ebi() < 5 || s11.ebi() > 15) {
            throw new IllegalArgumentException("Create Session needs the EBI of the bearer to create");
        }
        if (!createsInFlight.add(createKey(imsi, s11.ebi()))) {
            // Retransmission of a request whose PFCP/S5-C phases are still running:
            // the gtpv2c-ra cached response answers it once the first completes.
            LOG.debug("SgwControl duplicate Create Session ignored imsi={} ebi={}",
                    imsi.digits(), s11.ebi());
            return Optional.empty();
        }
        releaseExistingSgwSession(imsi, s11.ebi(), headerTeid, pgwS5cFromMme);
        if (!wire) {
            Fteid s11c = s11FteidFor(imsi);
            Fteid s1u = teids.allocate(sgwuUserAddress, GtpcShapes.IF_S1U_SGW);
            Fteid s5u = teids.allocate(sgwuUserAddress, GtpcShapes.IF_S5U_SGW);
            // Our S5-C F-TEID exists in-process too: the co-located PGW-C answers on it (Delete
            // Bearer Command/Request/Response), and a checkpoint needs it after a failover.
            Fteid s5c = teids.allocate(localS11, GtpcShapes.IF_S5C_SGW);
            // Phase 1 (Sxb inside the co-located PGW-C); its outcome chains here.
            // The correlation is registered before the request leaves.
            PgwControl.Allocation alloc;
            try {
                alloc = pgw.beginCreate(imsi, apn, s11.ebi(), s5u,
                        a -> pendingPgwCreates.put(a.seid(),
                                new PendingPgwCreate(s11, imsi, apn, s11c, s1u, s5u, s5c)));
            } catch (RuntimeException e) {
                createsInFlight.remove(createKey(imsi, s11.ebi()));
                teids.release(s1u.teid());
                teids.release(s5u.teid());
                teids.release(s5c.teid());
                throw e;
            }
            return Optional.empty();
        }
        InetSocketAddress peer = resolvePgwcPeer(pgwS5cFromMme);
        if (gtp == null || peer == null) {
            createsInFlight.remove(createKey(imsi, s11.ebi()));
            throw new IllegalStateException(
                    "epc.s5c.wire=true but gtpv2c-ra / epc.s5c.pgwc.peer not configured");
        }
        Fteid s11c = s11FteidFor(imsi);
        Fteid s1u = teids.allocate(sgwuUserAddress, GtpcShapes.IF_S1U_SGW);
        Fteid s5c = teids.allocate(localS11, GtpcShapes.IF_S5C_SGW);
        Fteid s5u = teids.allocate(sgwuUserAddress, GtpcShapes.IF_S5U_SGW);
        int seq = nextS5cSequence();
        pendingCreates.put(s5c.teid(), new PendingCreate(s11, imsi, apn, s11c, s1u, s5c, s5u, seq));
        pendingBySeq.put(seq, s5c.teid());
        gtp.sendCommand(new SendGtpv2Message(
                buildS5cCreateSessionRequest(imsi, apn, s5c, s5u, s11, seq), peer));
        return Optional.empty();
    }

    private static String createKey(Imsi imsi, int ebi) {
        return imsi.digits() + '|' + ebi;
    }

    /**
     * TS 29.274 §7.2.1, SGW side: the existing PDN connection context is the tuple
     * [IMSI, EPS Bearer ID]. If this Create Session Request collides with the default
     * bearer of an existing PDN connection (the only bearer kind this node keeps),
     * it is treated as a request for a new session: the old context is deleted
     * locally first, and if the PGW S5/S8 control-plane address in the new request
     * differs from the old one's, the old PDN connection is also deleted at that PGW
     * with a Delete Session Request (§7.2.9.1: Sender F-TEID is included when the
     * Delete Session is sent to clean up a hanging PDN connection context).
     * A collision with a dedicated bearer (header TEID not zero, second bullet) is
     * not represented here: every checkpoint row is one PDN connection whose EBI
     * is its default bearer's.
     */
    private void releaseExistingSgwSession(Imsi imsi, int ebi, int headerTeid, Fteid newPgwS5c) {
        SessionKeys keys = new SessionKeys(imsi, new BearerId(ebi));
        sessions.get(SessionCheckpoint.sgwId(keys)).ifPresent(cp -> {
            LOG.warn("SgwControl superseding existing PDN connection imsi={} ebi={} headerTeid={}"
                            + " oldSeid={} oldPgwS5c={}",
                    imsi.digits(), ebi, headerTeid, cp.pfcpSeid(),
                    cp.pgwS5c() == null ? "-" : cp.pgwS5c().address().getHostAddress());
            controlPeers.remove(cp.sessionId());
            clearDdn(cp.pfcpSeid());
            // Keep the UE's S11 TEID for the replacement PDN connection (same tunnel).
            s11cByImsi.putIfAbsent(cp.imsiDigits(), cp.s11cTeid());
            sessions.remove(cp.sessionId());
            pfcp.sendCommand(new PfcpSessionDeletion(sgwu, cp.pfcpSeid(), List.of()));
            releaseUserPlaneTeids(cp);
            if (newPgwS5c != null && newPgwS5c.address() != null
                    && cp.pgwS5c() != null && cp.pgwS5c().address() != null
                    && !newPgwS5c.address().equals(cp.pgwS5c().address())) {
                sendDeleteSessionToPgw(cp, ebi);
            }
        });
    }

    /** §7.2.9.1: clean up the hanging PDN connection at the PGW named by the old checkpoint. */
    private void sendDeleteSessionToPgw(SessionCheckpoint cp, int ebi) {
        InetSocketAddress peer = hostPort(cp.pgwcPeer());
        Fteid pgwS5c = cp.pgwS5c();
        if (gtp == null || peer == null || pgwS5c == null) {
            LOG.warn("SgwControl cannot delete hanging PDN connection at PGW imsi={} ebi={} peer={}",
                    cp.imsiDigits(), ebi, peer);
            return;
        }
        gtp.sendCommand(new SendGtpv2Message(new Gtpv2Message(Gtpv2MessageType.DELETE_SESSION_REQUEST,
                pgwS5c.teid(), nextS5cSequence(), (byte) 1,
                List.of(new Gtpv2Ie(Gtpv2Ie.EBI, 0, new byte[] {(byte) ebi}),
                        GtpcShapes.fteid(0, cp.sgwS5c()))), peer));
    }

    /**
     * The S11 GTP-C tunnel is per UE: a UE with several PDN connections keeps one
     * S11-C TEID (TS 29.274 §5.5.2 TEID=0 condition per UE, §7.2.1, §7.2.21). Reuses the TEID of any checkpoint of
     * that IMSI (also after a failover) before allocating a new one.
     */
    private synchronized Fteid s11FteidFor(Imsi imsi) {
        Integer teid = s11cByImsi.get(imsi.digits());
        if (teid == null) {
            teid = sessions.findByImsi(imsi.digits(), "sgw")
                    .map(SessionCheckpoint::s11cTeid)
                    .filter(t -> t != 0)
                    .orElse(0);
        }
        if (teid == 0) {
            teid = teids.allocate(localS11, GtpcShapes.IF_S11_SGW).teid();
        }
        s11cByImsi.put(imsi.digits(), teid);
        return new Fteid(teid, localS11, GtpcShapes.IF_S11_SGW);
    }

    /** The last PDN connection of the UE is gone: the S11 tunnel can go too. */
    private synchronized void releaseS11IfLast(Imsi imsi) {
        if (sessions.findByImsi(imsi.digits(), "sgw").isPresent()) {
            return;
        }
        Integer teid = s11cByImsi.remove(imsi.digits());
        if (teid != null) {
            teids.release(teid);
        }
    }

    /** Sxb phase done (in-process S5): chain into the Sxa phase, or reject. */
    private void onPgwEstablishOutcome(PgwControl.EstablishOutcome outcome) {
        PendingPgwCreate p = pendingPgwCreates.remove(outcome.seid());
        if (p == null) {
            return;
        }
        if (!outcome.accepted()) {
            createsInFlight.remove(createKey(p.imsi(), p.s11().ebi()));
            teids.release(p.s1u().teid());
            teids.release(p.s5u().teid());
            if (p.s5c() != null) {
                teids.release(p.s5c().teid());
            }
            notifyOutcomeListeners(new CreateOutcome(p.s11(), null, GtpcShapes.CAUSE_NO_RESOURCES));
            return;
        }
        // TS 29.274 Table 7.2.2-2: Bearer Level QoS is relayed on S11 only when the PGW modified
        // the received QoS. The authorised QoS replaces the requested one (TS 23.401 §5.3.2.1 step 15).
        byte[] modified = modifiedBearerQos(p.s11().bearerQos(), outcome.result().policy());
        S11Context s11 = modified == null ? p.s11() : p.s11().withBearerQos(modified);
        // The PGW-C must be able to name this PDN connection on the S5-C leg it initiates
        // (Delete Bearer Command answer, Delete Bearer Request): register the in-process peer.
        pgw.registerS5c(outcome.result().pgwS5c().teid(),
                new PgwControl.S5cPeer(p.imsi(), p.apn().apn(), p.s11().ebi(), p.s5c()));
        beginSxa(s11, p.imsi(), p.apn(), p.s11c(), p.s1u(), p.s5u(), p.s5c(), outcome.result(), modified);
    }

    /** Send the Sxa Session Establishment Request and await its response (phase 1). */
    private void beginSxa(S11Context s11, Imsi imsi, ApnConfig apn, Fteid s11c, Fteid s1u, Fteid s5u,
                          Fteid s5c, CreateSessionResult pgwResult, byte[] modifiedBearerQos) {
        long se = seid.getAndIncrement();
        PendingSxaEstablish pending =
                new PendingSxaEstablish(s11, imsi, apn, s11c, s1u, s5u, s5c, pgwResult, se,
                        modifiedBearerQos);
        pendingSxaEstablishments.put(se, pending);
        try {
            // Bearer-level QoS from the authorised Bearer QoS (TS 29.274 §8.15): the SGW-U
            // enforces it in QER 1 (TS 23.401 §4.7.3 :7087). Non-GBR bearers carry no rate.
            GtpcShapes.BearerQos bearerQos = GtpcShapes.BearerQos.decode(s11.bearerQos());
            pfcp.sendCommand(new PfcpSessionEstablishment(sgwu, se,
                    SxaRules.establish(s1u, s5u, pgwResult.pgwS5u(), null, pgwResult.ue().ipv4(),
                            SxaRules.mbr(bearerQos), SxaRules.gbr(bearerQos), SxaRules.GATE_OPEN)));
        } catch (RuntimeException e) {
            pendingSxaEstablishments.remove(se);
            createsInFlight.remove(createKey(pending.imsi(), pending.s11().ebi()));
            LOG.warn("SgwControl Sxa Establishment send failed seid={}: {}", se, e.toString());
            notifyOutcomeListeners(failSxa(pending));
            return;
        }
        ScheduledFuture<?> timer = pfcpTimers.schedule(() -> onSxaEstablishTimeout(se),
                pfcpTimeoutMs, TimeUnit.MILLISECONDS);
        sxaTimers.put(se, timer);
    }

    /**
     * The Bearer QoS the PGW-C authorised, or null when it equals the requested QoS — TS 29.274
     * Table 7.2.2-2 requires the Bearer Level QoS IE only "if the received QoS parameters have been
     * modified" (TS 23.401 §5.3.2.1 step 15: the PGW may modify the QoS the MME requested).
     */
    private static byte[] modifiedBearerQos(byte[] requested, PolicyDecision policy) {
        byte[] authorised = GtpcShapes.bearerQos(policy.qos());
        return Arrays.equals(requested, authorised) ? null : authorised;
    }

    /** Release everything a failed Sxa establishment allocated; outcome is a 73 rejection. */
    private CreateOutcome failSxa(PendingSxaEstablish p) {
        pfcp.sendCommand(new PfcpSessionDeletion(sgwu, p.seid(), List.of()));
        teids.release(p.s1u().teid());
        teids.release(p.s5u().teid());
        if (p.s5c() != null) {
            teids.release(p.s5c().teid());
        }
        if (!wire) {
            // In-process S5: release the co-located PGW-C leg directly.
            pgw.deleteSession(p.imsi(), p.s11().ebi());
        } else if (p.s5c() != null) {
            // Wire S5-C: release the PGW-C leg (its Delete Session releases IP/PCEF/CCR-T there).
            InetSocketAddress peer = resolvePgwcPeer(p.pgwResult().pgwS5c());
            if (gtp != null && peer != null) {
                gtp.sendCommand(new SendGtpv2Message(new Gtpv2Message(Gtpv2MessageType.DELETE_SESSION_REQUEST,
                        p.pgwResult().pgwS5c().teid(), nextS5cSequence(), (byte) 1,
                        List.of(new Gtpv2Ie(Gtpv2Ie.EBI, 0, new byte[] {(byte) p.s11().ebi()}))), peer));
            } else {
                LOG.warn("SgwControl Sxa failed but no S5-C peer to release the PGW-C leg seid={}", p.seid());
            }
        }
        return new CreateOutcome(p.s11(), null, GtpcShapes.CAUSE_NO_RESOURCES);
    }

    /** S5-C Create Session Response: correlated on the header TEID (= our S5-C TEID, §5.5.2). */
    public Optional<CreateOutcome> onS5cCreateResponse(Gtpv2Message rsp) {
        PendingCreate p = takePendingCreate(rsp);
        if (p == null) {
            LOG.debug("SgwControl unsolicited S5-C Create Session Response teid=0x{} seq={}",
                    Integer.toHexString(rsp.teid()), rsp.sequence());
            return Optional.empty();
        }
        int cause = GtpcShapes.cause(rsp);
        if (cause != GtpcShapes.CAUSE_ACCEPTED) {
            createsInFlight.remove(createKey(p.imsi(), p.s11().ebi()));
            teids.release(p.s1u().teid());
            teids.release(p.s5u().teid());
            teids.release(p.s5c().teid());
            return Optional.of(new CreateOutcome(p.s11(), null, cause < 0
                    ? GtpcShapes.CAUSE_MANDATORY_IE_MISSING : cause));
        }
        S5cSessionResult s5;
        try {
            s5 = decodeS5cResponse(rsp);
        } catch (RuntimeException malformed) {
            LOG.warn("SgwControl S5-C Create Session Response unusable: {}", malformed.getMessage());
            createsInFlight.remove(createKey(p.imsi(), p.s11().ebi()));
            teids.release(p.s1u().teid());
            teids.release(p.s5u().teid());
            teids.release(p.s5c().teid());
            // TS 29.274 §7.7.6: a mandatory IE missing in a response the SGW forwards is
            // answered with "Invalid reply from remote peer" (§8.4 value 107).
            return Optional.of(new CreateOutcome(p.s11(), null,
                    GtpcShapes.CAUSE_INVALID_REPLY_FROM_REMOTE_PEER));
        }
        int rspEbi = GtpcShapes.ebi(rsp);
        if (rspEbi != p.s11().ebi()) {
            LOG.warn("SgwControl S5-C Create Session Response for EBI {} but S11 asked for {}",
                    rspEbi, p.s11().ebi());
            createsInFlight.remove(createKey(p.imsi(), p.s11().ebi()));
            teids.release(p.s1u().teid());
            teids.release(p.s5u().teid());
            teids.release(p.s5c().teid());
            return Optional.of(new CreateOutcome(p.s11(), null,
                    GtpcShapes.CAUSE_INVALID_REPLY_FROM_REMOTE_PEER));
        }
        CreateSessionResult pgwResult = new CreateSessionResult(s5.ue(), s5.pgwS5c(), s5.pgwS5u(),
                ChargingId.NONE, PolicyDecision.staticDefault(), 0L, s5.pco());
        // S5-C accepted; the S11 answer waits for the Sxa establishment cause. The PGW includes a
        // Bearer Level QoS in its response only when it modified the received QoS (TS 29.274
        // Table 7.2.2-2): its presence is the "modified" signal relayed onto S11.
        byte[] modified = GtpcShapes.bearerIe(GtpcShapes.firstBearer(rsp), GtpcShapes.BEARER_QOS);
        beginSxa(p.s11().withBearerQos(modified),
                p.imsi(), p.apn(), p.s11c(), p.s1u(), p.s5u(), p.s5c(), pgwResult, modified);
        return Optional.empty();
    }

    /**
     * Sxa Session Establishment Response (TS 29.244 §7.5.2), correlated on the CP
     * SEID in the response header ({@code ra-pfcp} assigns the request sequence
     * internally; the response sequence is logged for de-duplication). Cause 1
     * checkpoints the session and completes the S11 create; any other cause
     * releases the PGW-C leg and rejects with GTP Cause 73.
     */
    public Optional<CreateOutcome> onPfcpEstablishmentResponse(PfcpMessage msg) {
        if (msg == null || msg.type() != PfcpMessageType.SESSION_ESTABLISHMENT_RESPONSE) {
            return Optional.empty();
        }
        PendingSxaEstablish p = pendingSxaEstablishments.remove(msg.seid());
        if (p == null) {
            LOG.debug("SgwControl unsolicited/duplicate Sxa Establishment Response seid={} seq={}",
                    msg.seid(), msg.sequence());
            return Optional.empty();
        }
        cancel(sxaTimers.remove(msg.seid()));
        int cause = PgwControl.pfcpCause(msg);
        createsInFlight.remove(createKey(p.imsi(), p.s11().ebi()));
        CreateOutcome outcome;
        if (PgwControl.pfcpAccepted(cause)) {
            SessionKeys keys = new SessionKeys(p.imsi(), new BearerId(p.s11().ebi()));
            String ue = p.pgwResult().ue().ipv4() == null ? "" : p.pgwResult().ue().ipv4().getHostAddress();
            byte[] qos = p.s11().bearerQos();
            // TS 29.274 §8.15 Bearer QoS, first octet = ARP (§8.86: PCI/PL/PVI + priority).
            int arp = qos == null || qos.length == 0 ? 0 : qos[0] & 0xff;
            SessionCheckpoint cp = new SessionCheckpoint(
                    SessionCheckpoint.sgwId(keys), "sgw", p.imsi().digits(), p.apn().apn(), p.s11().ebi(),
                    cluster.nodeId(), generation.getAndIncrement(), ue,
                    p.s1u().key(), p.s5u().key(), p.pgwResult().pgwS5u().key(),
                    p.pgwResult().chargingId().value(), Long.toUnsignedString(p.seid()),
                    p.s11c().teid(), p.seid(), null, null, null, null, 0, arp);
            sessions.put(cp);
            ControlPeers peers = new ControlPeers(p.s11().mmeS11(), p.s5c(),
                    p.pgwResult().pgwS5c(), p.pgwResult().pgwS5u(),
                    resolvePgwcPeer(p.pgwResult().pgwS5c()));
            rememberPeers(cp, peers);
            SgwCreateSessionResult r = new SgwCreateSessionResult(p.pgwResult().ue(), p.s11c(), p.s1u(),
                    p.s5u(), p.pgwResult(), p.modifiedBearerQos());
            outcome = new CreateOutcome(p.s11(), r, GtpcShapes.CAUSE_ACCEPTED);
        } else {
            LOG.warn("SgwControl Sxa Establishment rejected seid={} seq={} pfcpCause={}",
                    msg.seid(), msg.sequence(), cause);
            outcome = failSxa(p);
        }
        notifyOutcomeListeners(outcome);
        return Optional.of(outcome);
    }

    /** Sxa establishment response timer expired: reject (73) and release the PGW-C leg. */
    public Optional<CreateOutcome> onSxaEstablishTimeout(long seid) {
        sxaTimers.remove(seid);
        PendingSxaEstablish p = pendingSxaEstablishments.remove(seid);
        if (p == null) {
            return Optional.empty();
        }
        LOG.warn("SgwControl Sxa Establishment timeout seid={} after {}ms", seid, pfcpTimeoutMs);
        createsInFlight.remove(createKey(p.imsi(), p.s11().ebi()));
        CreateOutcome outcome = failSxa(p);
        notifyOutcomeListeners(outcome);
        return Optional.of(outcome);
    }

    /**
     * T3 × N3 expired on an S5-C request ({@code GtpProcedureTimeoutEvent}): the MME gets
     * "Remote peer not responding" (Create) or a local-cleanup accept (Delete).
     */
    public Optional<Object> onS5cTimeout(int sequence) {
        Integer key = pendingBySeq.remove(sequence);
        if (key == null) {
            Long silent = ddnBySequence.remove(sequence);
            if (silent != null) {
                // No Acknowledge after T3 x N3 (TS 29.274 §7.6): the next downlink packet must page again.
                ddnBySeid.remove(silent);
                LOG.warn("SgwControl Downlink Data Notification unanswered seq={} seid={}", sequence, silent);
            }
            return Optional.empty();
        }
        PendingCreate c = pendingCreates.remove(key);
        if (c != null) {
            createsInFlight.remove(createKey(c.imsi(), c.s11().ebi()));
            teids.release(c.s1u().teid());
            teids.release(c.s5u().teid());
            teids.release(c.s5c().teid());
            return Optional.of(new CreateOutcome(c.s11(), null,
                    GtpcShapes.CAUSE_REMOTE_PEER_NOT_RESPONDING));
        }
        PendingDelete d = pendingDeletes.remove(key);
        if (d != null) {
            return Optional.of(finishDelete(d.s11(), d.sessionId(), GtpcShapes.CAUSE_ACCEPTED));
        }
        return Optional.empty();
    }

    /**
     * S11 Delete Session (§7.2.9): the Linked EPS Bearer ID names the PDN connection
     * (LBI, Table 7.2.9.1-1). Without it only the handover/TAU/RAU case is legal; a UE
     * with one PDN connection can still be resolved, a UE with several cannot and gets
     * "Conditional IE missing" (§7.7.6). Wire → Delete Session Request to the PGW-C on
     * its S5-C TEID, answer when it responds (or times out); in-process → now. The Sxa
     * session goes either way.
     */
    public Optional<DeleteOutcome> beginDeleteSession(int s11cTeid, S11Context s11) {
        List<SessionCheckpoint> all = sessions.findAllByS11cTeid(s11cTeid);
        SessionCheckpoint cp = null;
        if (s11.ebi() >= 0) {
            for (SessionCheckpoint c : all) {
                if (c.ebi() == s11.ebi()) {
                    cp = c;
                    break;
                }
            }
        } else if (all.size() == 1) {
            cp = all.get(0);
        } else if (all.size() > 1) {
            LOG.warn("SgwControl Delete Session without LBI for a UE with {} PDN connections s11cTeid={}",
                    all.size(), s11cTeid);
            return Optional.of(new DeleteOutcome(s11, null, GtpcShapes.CAUSE_CONDITIONAL_IE_MISSING));
        }
        if (cp == null) {
            return Optional.of(new DeleteOutcome(s11, null, GtpcShapes.CAUSE_CONTEXT_NOT_FOUND));
        }
        ControlPeers peers = peersFor(cp);
        if (!wire || peers == null || peers.pgwS5c() == null || peers.sgwS5c() == null
                || peers.pgwc() == null || gtp == null) {
            pgw.deleteSession(new Imsi(cp.imsiDigits()), cp.ebi());
            return Optional.of(finishDelete(s11, cp.sessionId(), GtpcShapes.CAUSE_ACCEPTED));
        }
        int seq = nextS5cSequence();
        pendingDeletes.put(peers.sgwS5c().teid(), new PendingDelete(s11, cp.sessionId(), seq));
        pendingBySeq.put(seq, peers.sgwS5c().teid());
        gtp.sendCommand(new SendGtpv2Message(new Gtpv2Message(Gtpv2MessageType.DELETE_SESSION_REQUEST,
                peers.pgwS5c().teid(), seq, (byte) 1,
                List.of(new Gtpv2Ie(Gtpv2Ie.EBI, 0, new byte[] {(byte) cp.ebi()}))), peers.pgwc()));
        return Optional.empty();
    }

    /** S5-C Delete Session Response, correlated on the header TEID (our S5-C TEID). */
    public Optional<DeleteOutcome> onS5cDeleteResponse(Gtpv2Message rsp) {
        PendingDelete d = pendingDeletes.remove(rsp.teid());
        if (d == null) {
            Integer key = pendingBySeq.get(rsp.sequence());
            d = key == null ? null : pendingDeletes.remove(key);
        }
        if (d == null) {
            return Optional.empty();
        }
        pendingBySeq.remove(d.sequence());
        int cause = GtpcShapes.cause(rsp);
        return Optional.of(finishDelete(d.s11(), d.sessionId(),
                cause == GtpcShapes.CAUSE_CONTEXT_NOT_FOUND ? GtpcShapes.CAUSE_ACCEPTED : cause));
    }

    /** MME S11 F-TEID of a UE (any of its PDN connections; the S11 tunnel is per UE). */
    public Fteid mmeS11(int s11cTeid) {
        for (SessionCheckpoint cp : sessions.findAllByS11cTeid(s11cTeid)) {
            ControlPeers p = peersFor(cp);
            if (p != null && p.mmeS11() != null) {
                return p.mmeS11();
            }
        }
        return null;
    }

    /** Local cache, else the shared session store (a session another node set up). */
    public ControlPeers controlPeers(int s11cTeid, int ebi) {
        for (SessionCheckpoint cp : sessions.findAllByS11cTeid(s11cTeid)) {
            if (cp.ebi() == ebi) {
                return peersFor(cp);
            }
        }
        return null;
    }

    private ControlPeers peersFor(SessionCheckpoint cp) {
        ControlPeers local = controlPeers.get(cp.sessionId());
        if (local != null) {
            return local;
        }
        if (cp.mmeS11Key() == null && cp.sgwS5cKey() == null && cp.s5cTeid() == 0) {
            return null;
        }
        ControlPeers p = new ControlPeers(cp.mmeS11(), cp.sgwS5c(), cp.pgwS5c(), cp.pgwS5u(),
                hostPort(cp.pgwcPeer()));
        controlPeers.put(cp.sessionId(), p);
        return p;
    }

    private DeleteOutcome finishDelete(S11Context s11, String sessionId, int cause) {
        SessionCheckpoint cp = sessions.get(sessionId).orElse(null);
        ControlPeers peers = cp == null ? null : peersFor(cp);
        releaseSession(sessionId);
        Fteid mme = peers != null && peers.mmeS11() != null ? peers.mmeS11() : s11.mmeS11();
        return new DeleteOutcome(s11, mme, cause);
    }

    /**
     * Release one PDN connection completely: supersede any in-flight Modify / Release, delete the
     * Sxa session at the SGW-U, give the user-plane TEIDs back, remove the checkpoint and the S11
     * tunnel when it was the UE's last PDN connection. Used by Delete Session and by the whole-PDN
     * Delete Bearer relay (TS 23.401 §5.4.4.1 step 9).
     */
    private void releaseSession(String sessionId) {
        SessionCheckpoint cp = sessions.get(sessionId).orElse(null);
        controlPeers.remove(sessionId);
        if (cp == null) {
            return;
        }
        if (pendingModifications.remove(cp.pfcpSeid()) != null) {
            cancel(modifyTimers.remove(cp.pfcpSeid()));
            LOG.warn("SgwControl Modify Bearer superseded by Delete Session seid={}", cp.pfcpSeid());
        }
        if (pendingReleases.remove(cp.pfcpSeid()) != null) {
            cancel(releaseTimers.remove(cp.pfcpSeid()));
            LOG.warn("SgwControl Release Access Bearers superseded by Delete Session seid={}",
                    cp.pfcpSeid());
        }
        clearDdn(cp.pfcpSeid());
        pfcp.sendCommand(new PfcpSessionDeletion(sgwu, cp.pfcpSeid(), List.of()));
        releaseUserPlaneTeids(cp);
        sessions.remove(cp.sessionId());
        releaseS11IfLast(cp.imsi());
    }

    /** S1-U and S5 TEIDs of one PDN connection are done; the S11 TEID belongs to the UE. */
    private void releaseUserPlaneTeids(SessionCheckpoint cp) {
        if (cp.sgwS1u() != null) {
            teids.release(cp.sgwS1u().teid());
        }
        if (cp.sgwS5u() != null) {
            teids.release(cp.sgwS5u().teid());
        }
        if (cp.sgwS5c() != null) {
            teids.release(cp.sgwS5c().teid());
        }
    }

    private PendingCreate takePendingCreate(Gtpv2Message rsp) {
        PendingCreate p = pendingCreates.remove(rsp.teid());
        if (p == null) {
            // A PGW-C that put TEID 0 in the header (pre-§5.5.2) still correlates on sequence.
            Integer key = pendingBySeq.get(rsp.sequence());
            p = key == null ? null : pendingCreates.remove(key);
        }
        if (p != null) {
            pendingBySeq.remove(p.sequence());
        }
        return p;
    }

    private int nextS5cSequence() {
        // Bottom half of the 24-bit space; gtpv2c-ra keeps the top half for its Echo.
        return s5cSequence.getAndIncrement() & 0x7f_ffff;
    }

    private void rememberPeers(SessionCheckpoint cp, ControlPeers peers) {
        controlPeers.put(cp.sessionId(), peers);
        sessions.put(cp.withControlPeers(
                peers.mmeS11(), peers.sgwS5c(), peers.pgwS5c(),
                peers.pgwc() == null ? null : peers.pgwc().getAddress().getHostAddress() + ":" + peers.pgwc().getPort(),
                0));
    }

    private static InetSocketAddress hostPort(String hp) {
        if (hp == null || hp.isBlank()) {
            return null;
        }
        int c = hp.lastIndexOf(':');
        return new InetSocketAddress(hp.substring(0, c), Integer.parseInt(hp.substring(c + 1)));
    }

    /**
     * Resolve the S5-C peer: prefer the MME-provided PGW S5/S8 control F-TEID,
     * falling back to the configured {@code epc.s5c.pgwc.peer}. The GTP-C port is
     * inherited from the configured peer (default 2123).
     */
    private InetSocketAddress resolvePgwcPeer(Fteid pgwS5c) {
        if (pgwS5c != null && pgwS5c.address() != null) {
            int port = pgwcPeer != null ? pgwcPeer.getPort() : 2123;
            return new InetSocketAddress(pgwS5c.address(), port);
        }
        return pgwcPeer;
    }

    /**
     * S5-C Create Session Request (TS 29.274 Table 7.2.1-1, S5/S8): IMSI, the MME's pass-through
     * IEs, Sender F-TEID for CP (SGW S5-C, instance 0), APN, Bearer Context to be created
     * {EBI, S5/S8-U SGW F-TEID (instance 2), Bearer QoS}. Header TEID 0 (first message).
     */
    public static Gtpv2Message buildS5cCreateSessionRequest(
            Imsi imsi, ApnConfig apn, Fteid sgwS5c, Fteid sgwS5u, S11Context s11, int sequence) {
        List<Gtpv2Ie> ies = new java.util.ArrayList<>();
        ies.add(new Gtpv2Ie(Gtpv2Ie.IMSI, 0, Gtpv2Ies.tbcd(imsi.digits())));
        if (s11 != null) {
            ies.addAll(s11.passThrough());
        }
        ies.add(GtpcShapes.fteid(0, sgwS5c));
        ies.add(new Gtpv2Ie(Gtpv2Ie.APN, 0, Gtpv2Ies.encodeApn(apn.apn())));
        List<Gtpv2Ie> bearer = new java.util.ArrayList<>();
        bearer.add(GtpcShapes.fteid(2, sgwS5u));
        if (s11 != null && s11.bearerQos() != null) {
            bearer.add(new Gtpv2Ie(GtpcShapes.BEARER_QOS, 0, s11.bearerQos()));
        }
        if (s11 == null || s11.ebi() < 5 || s11.ebi() > 15) {
            throw new IllegalArgumentException("S5-C Create Session needs the EBI of the bearer to create");
        }
        ies.add(GtpcShapes.bearerContext(s11.ebi(), null, bearer));
        return new Gtpv2Message(Gtpv2MessageType.CREATE_SESSION_REQUEST, 0, sequence, (byte) 1, ies);
    }

    /**
     * S5-C Create Session Response: PGW S5/S8 F-TEID for the GTP-based control plane interface
     * (instance 1 — Table 7.2.2-1, not the instance-0 "Sender F-TEID" of S11/S4), PAA, Bearer
     * Context created {EBI, Cause, S5/S8-U PGW F-TEID}, PCO relayed toward the MME.
     */
    public static S5cSessionResult decodeS5cResponse(Gtpv2Message response) {
        Fteid pgwS5c = GtpcShapes.fteidAt(response, 1);
        if (pgwS5c == null) {
            throw new IllegalArgumentException("CREATE_SESSION_RESPONSE missing the PGW S5-C F-TEID");
        }
        Fteid pgwS5u = GtpcShapes.bearerFteid(GtpcShapes.firstBearer(response), GtpcShapes.IF_S5U_PGW);
        if (pgwS5u == null) {
            throw new IllegalArgumentException("CREATE_SESSION_RESPONSE missing the S5/S8-U PGW F-TEID");
        }
        UeAddresses ue = decodePdnAddress(response);
        return new S5cSessionResult(ue, pgwS5c, pgwS5u, Gtpv2Ies.pcoFrom(response));
    }

    /**
     * Phase 1 of Modify Bearer (TS 23.401 §5.3.4.1 step 13 / TS 29.244 §7.5.4):
     * Session Modification on the existing Sxa session of the bearer the request
     * names (Bearer Context EBI, Table 7.2.7-1) — Update FAR of the downlink to
     * FORW toward the eNB S1-U F-TEID — and return. The Modify Bearer Response
     * follows {@link #onPfcpModificationResponse} (Cause 1) or
     * {@link #onModifyTimeout} (rejected, GTP Cause 72).
     *
     * @throws java.util.NoSuchElementException when no session has this S11-C TEID and EBI
     * @throws IllegalStateException when a modification for this session is already in flight
     */
    public void beginModifyAccessByTeid(int s11cTeid, Fteid newEnbS1u, S11Context s11) {
        SessionCheckpoint cp = sessionByBearer(s11cTeid, s11.ebi());
        if (cp == null) {
            throw new java.util.NoSuchElementException(
                    "no PDN connection for s11cTeid=" + s11cTeid + " ebi=" + s11.ebi());
        }
        long se = cp.pfcpSeid();
        if (pendingModifications.containsKey(se) || pendingReleases.containsKey(se)) {
            throw new IllegalStateException("Sxa modification already in progress seid=" + se);
        }
        pendingModifications.put(se, new PendingModify(s11, s11cTeid, newEnbS1u, se));
        try {
            List<PfcpIe> ies = new ArrayList<>(SxaRules.downlinkTo(newEnbS1u));
            // TS 29.244 §5.3.2 :2784-2786: only request End Markers from an UP that advertised EMPU.
            if (endMarkerSupported.getAsBoolean()) {
                ies.add(PfcpIes.pfcpSmReqFlags(new PfcpSmReqFlags(false, true, false)));
            }
            pfcp.sendCommand(new PfcpSessionModification(sgwu, se, ies));
        } catch (RuntimeException e) {
            pendingModifications.remove(se);
            throw e;
        }
        ScheduledFuture<?> timer = pfcpTimers.schedule(() -> onModifyTimeout(se),
                pfcpTimeoutMs, TimeUnit.MILLISECONDS);
        modifyTimers.put(se, timer);
    }

    /** One PDN connection by the S11-C tunnel of its UE and its default-bearer EBI. */
    private SessionCheckpoint sessionByBearer(int s11cTeid, int ebi) {
        for (SessionCheckpoint cp : sessions.findAllByS11cTeid(s11cTeid)) {
            if (cp.ebi() == ebi) {
                return cp;
            }
        }
        return null;
    }

    /** Phase 2, on the Sxa Session Modification Response (correlated on the CP SEID). */
    public Optional<ModifyOutcome> onPfcpModificationResponse(PfcpMessage msg) {
        if (msg == null || msg.type() != PfcpMessageType.SESSION_MODIFICATION_RESPONSE) {
            return Optional.empty();
        }
        // A dedicated-bearer create/delete modification for this SEID (TS 29.244 §7.5.4.17): the
        // S5 Create/Delete Bearer Response follows this modification's outcome, never a Modify
        // Bearer outcome.
        PendingDedicatedCreate dcb = pendingDedicatedCreates.remove(msg.seid());
        if (dcb != null) {
            cancel(dedicatedCreateTimers.remove(msg.seid()));
            completeDedicatedCreate(dcb, PgwControl.pfcpAccepted(PgwControl.pfcpCause(msg)));
            return Optional.empty();
        }
        PendingDeleteBearer ddb = pendingDedicatedDeletes.remove(msg.seid());
        if (ddb != null) {
            cancel(dedicatedDeleteTimers.remove(msg.seid()));
            completeDedicatedDelete(ddb, PgwControl.pfcpAccepted(PgwControl.pfcpCause(msg)));
            return Optional.empty();
        }
        // A Release Access Bearers modification for this SEID (TS 23.401 §5.3.5 steps 2-3): the
        // final Release Access Bearers Response waits until every PDN connection's modification has
        // been answered. It is never reported as a Modify Bearer outcome.
        ReleasePending rp = pendingReleases.remove(msg.seid());
        if (rp != null) {
            cancel(releaseTimers.remove(msg.seid()));
            int cause = PgwControl.pfcpCause(msg);
            if (!PgwControl.pfcpAccepted(cause)) {
                LOG.warn("SgwControl Sxa Release Access Bearers rejected seid={} seq={} pfcpCause={}",
                        msg.seid(), msg.sequence(), cause);
            }
            completeRelease(rp, PgwControl.pfcpAccepted(cause));
            return Optional.empty();
        }
        PendingModify p = pendingModifications.remove(msg.seid());
        if (p == null) {
            LOG.debug("SgwControl unsolicited/duplicate Sxa Modification Response seid={} seq={}",
                    msg.seid(), msg.sequence());
            return Optional.empty();
        }
        cancel(modifyTimers.remove(msg.seid()));
        int cause = PgwControl.pfcpCause(msg);
        ModifyOutcome outcome;
        if (PgwControl.pfcpAccepted(cause)) {
            Fteid s1u = sessions.findByPfcpSeid(p.seid(), "sgw").map(SessionCheckpoint::sgwS1u).orElse(null);
            if (s1u == null) {
                LOG.warn("SgwControl Sxa Modification accepted but session gone seid={}", msg.seid());
                outcome = new ModifyOutcome(p.s11(), p.s11cTeid(), null, GtpcShapes.CAUSE_SYSTEM_FAILURE);
            } else {
                clearDdn(p.seid());   // the UE is reachable again: a later idle period pages anew
                outcome = new ModifyOutcome(p.s11(), p.s11cTeid(), s1u, GtpcShapes.CAUSE_ACCEPTED);
            }
        } else {
            LOG.warn("SgwControl Sxa Modification rejected seid={} seq={} pfcpCause={}",
                    msg.seid(), msg.sequence(), cause);
            outcome = new ModifyOutcome(p.s11(), p.s11cTeid(), null, GtpcShapes.CAUSE_SYSTEM_FAILURE);
        }
        notifyOutcomeListeners(outcome);
        return Optional.of(outcome);
    }

    /**
     * Whether a PFCP Session Modification Response for {@code seid} belongs to this SGW-C
     * (dedicated-bearer create/delete, Release Access Bearers or Modify Bearer pending).
     * The dedicated/release completions return {@code Optional.empty()} from
     * {@link #onPfcpModificationResponse} by design (they are not ModifyOutcomes), so a
     * caller routing by SEID needs this precise check instead of {@code isPresent()}.
     */
    public boolean hasPendingPfcpModification(long seid) {
        return pendingDedicatedCreates.containsKey(seid)
                || pendingDedicatedDeletes.containsKey(seid)
                || pendingReleases.containsKey(seid)
                || pendingModifications.containsKey(seid);
    }

    /** Sxa modification response timer expired: rejected (GTP Cause 72). */
    public Optional<ModifyOutcome> onModifyTimeout(long seid) {
        modifyTimers.remove(seid);
        PendingModify p = pendingModifications.remove(seid);
        if (p == null) {
            return Optional.empty();
        }
        LOG.warn("SgwControl Sxa Modification timeout seid={} after {}ms", seid, pfcpTimeoutMs);
        ModifyOutcome outcome = new ModifyOutcome(p.s11(), p.s11cTeid(), null, GtpcShapes.CAUSE_SYSTEM_FAILURE);
        notifyOutcomeListeners(outcome);
        return Optional.of(outcome);
    }

    /**
     * Release Access Bearers (TS 23.401 §5.3.5 steps 2-3): drop the S1-U forwarding of every PDN
     * connection on the UE's S11-C tunnel (the SGW-U buffers and notifies downlink data), keep the
     * S5/Sxa checkpoint, and answer only after the PFCP Session Modifications have been accepted
     * (TS 29.244 §6.3.3.3). A rejected or timed-out modification is cause 72, never cause 16. The
     * outcome arrives via the {@link #addOutcomeListener listener}.
     *
     * @throws java.util.NoSuchElementException when no session has this S11-C TEID
     * @throws IllegalStateException when a modification for one of these sessions is in flight
     */
    public void beginReleaseAccess(int s11cTeid, S11Context s11) {
        List<SessionCheckpoint> all = sessions.findAllByS11cTeid(s11cTeid);
        if (all.isEmpty()) {
            throw new java.util.NoSuchElementException("no PDN connection for s11cTeid=" + s11cTeid);
        }
        for (SessionCheckpoint cp : all) {
            if (pendingModifications.containsKey(cp.pfcpSeid()) || pendingReleases.containsKey(cp.pfcpSeid())) {
                throw new IllegalStateException("Sxa modification already in progress seid=" + cp.pfcpSeid());
            }
        }
        ReleasePending pending = new ReleasePending(s11, s11cTeid, all.size());
        try {
            for (SessionCheckpoint cp : all) {
                pendingReleases.put(cp.pfcpSeid(), pending);
                pfcp.sendCommand(new PfcpSessionModification(sgwu, cp.pfcpSeid(),
                        SxaRules.downlinkBuffered()));
            }
        } catch (RuntimeException e) {
            for (SessionCheckpoint cp : all) {
                pendingReleases.remove(cp.pfcpSeid());
            }
            throw e;
        }
        for (SessionCheckpoint cp : all) {
            long se = cp.pfcpSeid();
            ScheduledFuture<?> timer = pfcpTimers.schedule(() -> onReleaseAccessTimeout(se),
                    pfcpTimeoutMs, TimeUnit.MILLISECONDS);
            releaseTimers.put(se, timer);
        }
    }

    /** Release Access Bearers Sxa modification response timer expired: rejected (GTP Cause 72). */
    public Optional<ReleaseAccessOutcome> onReleaseAccessTimeout(long seid) {
        releaseTimers.remove(seid);
        ReleasePending rp = pendingReleases.remove(seid);
        if (rp == null) {
            return Optional.empty();
        }
        LOG.warn("SgwControl Sxa Release Access Bearers timeout seid={} after {}ms", seid, pfcpTimeoutMs);
        return completeRelease(rp, false);
    }

    /** One release-access modification answered: emit the outcome only when the last one lands. */
    private Optional<ReleaseAccessOutcome> completeRelease(ReleasePending rp, boolean accepted) {
        if (!accepted) {
            rp.failed.set(true);
        }
        if (rp.remaining.decrementAndGet() != 0) {
            return Optional.empty();
        }
        int cause = rp.failed.get() ? GtpcShapes.CAUSE_SYSTEM_FAILURE : GtpcShapes.CAUSE_ACCEPTED;
        ReleaseAccessOutcome outcome = new ReleaseAccessOutcome(rp.s11, rp.s11cTeid, cause);
        notifyOutcomeListeners(outcome);
        return Optional.of(outcome);
    }

    /**
     * PFCP Session Report Request (TS 29.244 §7.5.5) at the SGW-C. Report Type
     * DLDR (§7.5.5.1: downlink data arrived while the FAR buffers it) becomes a
     * GTP Downlink Data Notification to the MME (TS 29.274 §7.2.11) carrying
     * the EBI and ARP of the bearer that has data; an Error Indication Report
     * (§5.10, §7.5.8.4) becomes a DDN with Cause 6 "Error Indication received
     * from RNC/eNodeB/S4-SGSN/MME" (Table 7.2.11.1-1). The PFCP Session Report
     * Response is sent here. Other report types carry usage and are acknowledged
     * for known sessions.
     *
     * @return the Downlink Data Notification to send, when this report is DLDR
     *         or ERIR for a known session
     */
    public Optional<DownlinkNotification> onSessionReport(PfcpMessage msg, InetSocketAddress peer) {
        boolean dldr = isDldr(msg);
        boolean erir = isErir(msg);
        Optional<SessionCheckpoint> cp = sessions.findByPfcpSeid(msg.seid(), "sgw");
        Optional<DownlinkNotification> out = Optional.empty();
        int cause;
        if (cp.isEmpty()) {
            LOG.warn("SgwControl SESSION_REPORT_REQUEST unknown seid={} seq={} dldr={} erir={}",
                    msg.seid(), msg.sequence(), dldr, erir);
            cause = 65;
        } else if (dldr || erir) {
            if (ddnBySeid.containsKey(msg.seid())) {
                // One outstanding DDN per session: the MME's Ack (or its absence) still owns it.
                LOG.debug("SgwControl report seid={} already notified seq={}",
                        msg.seid(), ddnBySeid.get(msg.seid()));
                cause = PfcpIe.CAUSE_REQUEST_ACCEPTED;
            } else {
                out = erir
                        ? buildDownlinkNotification(cp.get(), GtpcShapes.CAUSE_ERROR_INDICATION,
                                errorIndicationRemoteFteid(msg))
                        : buildDownlinkNotification(cp.get());
                cause = out.isPresent() ? PfcpIe.CAUSE_REQUEST_ACCEPTED : 65;
            }
        } else {
            LOG.debug("SgwControl SESSION_REPORT_REQUEST non-DLDR seid={} seq={} acknowledged",
                    msg.seid(), msg.sequence());
            cause = PfcpIe.CAUSE_REQUEST_ACCEPTED;
        }
        try {
            pfcp.sendCommand(new SendPfcpMessage(PfcpMessage.sessionReportResponse(msg.seid(), msg.sequence(),
                    List.of(PfcpIes.cause(cause))), peer));
        } catch (RuntimeException e) {
            LOG.warn("SgwControl Session Report Response send failed seid={}: {}",
                    msg.seid(), e.toString());
        }
        return out;
    }

    private Optional<DownlinkNotification> buildDownlinkNotification(SessionCheckpoint cp) {
        return buildDownlinkNotification(cp, null, null);
    }

    /**
     * @param cause  GTP-C Cause of the DDN (Table 7.2.11.1-1: present only for an Error Indication),
     *               or null
     * @param remote the remote F-TEID an Error Indication named, to pick the bearer it belongs to
     */
    private Optional<DownlinkNotification> buildDownlinkNotification(SessionCheckpoint cp,
                                                                     Integer cause,
                                                                     PfcpFteid remote) {
        Fteid mme = cp.mmeS11();
        if (mme == null || mme.address() == null) {
            LOG.warn("SgwControl DLDR without MME peer context sessionId={}", cp.sessionId());
            return Optional.empty();
        }
        int ebi = cp.ebi();
        int arp = cp.arp();
        if (remote != null) {
            int dedicatedEbi = dedicatedEbiFor(cp.pfcpSeid(), remote);
            if (dedicatedEbi >= 0) {
                ebi = dedicatedEbi;
                arp = 0; // dedicated-bearer state keeps no ARP; the IE is omitted below
            }
        }
        // TS 29.274 Table 7.2.11.1-1, arrival of downlink data: the EBI and the ARP stored in the
        // bearer context. Header TEID = MME S11 TEID (§5.5.2 applies to messages to that peer);
        // destination port is the GTP-C port.
        int seq = nextS5cSequence();
        List<Gtpv2Ie> ies = new java.util.ArrayList<>();
        if (cause != null) {
            ies.add(Gtpv2Ies.cause(cause));
        }
        ies.add(new Gtpv2Ie(Gtpv2Ie.EBI, 0, new byte[] {(byte) ebi}));
        if (arp != 0) {
            ies.add(new Gtpv2Ie(GtpcShapes.ARP, 0, new byte[] {(byte) arp}));
        } else {
            LOG.warn("SgwControl DDN without ARP sessionId={} ebi={}: checkpoint from before the ARP field",
                    cp.sessionId(), ebi);
        }
        Gtpv2Message ddn = new Gtpv2Message(Gtpv2MessageType.DOWNLINK_DATA_NOTIFICATION,
                mme.teid(), seq, (byte) 1, ies);
        ddnBySequence.put(seq, cp.pfcpSeid());
        ddnBySeid.put(cp.pfcpSeid(), seq);
        return Optional.of(new DownlinkNotification(
                new InetSocketAddress(mme.address(), 2123), ddn));
    }

    /** EBI of the dedicated bearer whose remote F-TEIDs include {@code remote}, or -1. */
    private int dedicatedEbiFor(long seid, PfcpFteid remote) {
        if (remote == null || remote.address() == null) {
            return -1;
        }
        String prefix = seid + "|";
        for (Map.Entry<String, DedicatedBearer> entry : dedicated.entrySet()) {
            if (!entry.getKey().startsWith(prefix)) {
                continue;
            }
            DedicatedBearer bearer = entry.getValue();
            for (Fteid f : new Fteid[] {bearer.s1uSgw(), bearer.s5uSgw(), bearer.s5uPgw(), bearer.enbS1u()}) {
                if (f != null && f.teid() == remote.teid() && remote.address().equals(f.address())) {
                    return bearer.ebi();
                }
            }
        }
        return -1;
    }

    /** Remote F-TEID of the first Error Indication Report IE (TS 29.244 §7.5.8.4), or null. */
    private static PfcpFteid errorIndicationRemoteFteid(PfcpMessage msg) {
        PfcpIe grouped = msg.first(PfcpIe.ERROR_INDICATION_REPORT);
        if (grouped == null) {
            return null;
        }
        for (PfcpIe child : PfcpIes.children(grouped)) {
            if (child.type() == PfcpIe.F_TEID) {
                return PfcpIes.parseFteid(child);
            }
        }
        return null;
    }

    /** True when this PFCP SEID belongs to one of this node's Sxa sessions. */
    public boolean ownsSession(long seid) {
        return sessions.findByPfcpSeid(seid, "sgw").isPresent();
    }

    /**
     * Downlink Data Notification Ack (TS 29.274 §7.2.12): clears the outstanding
     * notification of that sequence. A non-accepted MME cause is logged (the
     * SGW-U keeps buffering; the next DLDR report notifies again).
     *
     * @return true when this Ack matched an outstanding DDN
     */
    public boolean onDdnAck(Gtpv2Message ack) {
        if (ack == null) {
            return false;
        }
        Long sxaSeid = ddnBySequence.remove(ack.sequence());
        if (sxaSeid == null) {
            LOG.debug("SgwControl DDN-Ack without outstanding notification seq={}", ack.sequence());
            return false;
        }
        ddnBySeid.remove(sxaSeid);
        int cause = GtpcShapes.cause(ack);
        if (cause != GtpcShapes.CAUSE_ACCEPTED) {
            LOG.warn("SgwControl DDN-Ack rejected seq={} cause={} seid={}",
                    ack.sequence(), cause, sxaSeid);
        }
        return true;
    }

    /** Outstanding Downlink Data Notifications (awaiting the MME's Ack). */
    public int pendingDdnCount() {
        return ddnBySequence.size();
    }

    private void clearDdn(long sxaSeid) {
        Integer seq = ddnBySeid.remove(sxaSeid);
        if (seq != null) {
            ddnBySequence.remove(seq);
        }
    }

    private static boolean isDldr(PfcpMessage msg) {
        PfcpIe rt = msg.first(PfcpIe.REPORT_TYPE);
        return rt != null && rt.value().length > 0 && (rt.value()[0] & PfcpIe.REPORT_TYPE_DLDR) != 0;
    }

    private static boolean isErir(PfcpMessage msg) {
        PfcpIe rt = msg.first(PfcpIe.REPORT_TYPE);
        return rt != null && rt.value().length > 0 && (rt.value()[0] & PfcpIe.REPORT_TYPE_ERIR) != 0;
    }

    /**
     * Sxa Session Deletion Response: the SGW-U session was already released by
     * {@link #finishDelete}; the SGW-U holds no URR, so there is no final usage
     * to collect here. Late/duplicate responses are logged and dropped.
     */
    public boolean onPfcpDeletionResponse(PfcpMessage msg) {
        if (msg == null || msg.type() != PfcpMessageType.SESSION_DELETION_RESPONSE) {
            return false;
        }
        LOG.debug("SgwControl Sxa Deletion Response seid={} seq={} cause={}",
                msg.seid(), msg.sequence(), PgwControl.pfcpCause(msg));
        return false;
    }

    /** The MME peer address of a session's control peers (GTP-C port). */
    private static InetSocketAddress mmeAddr(ControlPeers p) {
        return p.mmeS11() == null || p.mmeS11().address() == null
                ? null : new InetSocketAddress(p.mmeS11().address(), 2123);
    }

    /** One PDN connection by the SGW-C's own S5-C TEID (header TEID of a Create/Delete Bearer Request). */
    private SessionCheckpoint sessionBySgwS5c(int sgwS5cTeid) {
        for (Map.Entry<String, ControlPeers> e : controlPeers.entrySet()) {
            if (e.getValue().sgwS5c() != null && e.getValue().sgwS5c().teid() == sgwS5cTeid) {
                return sessions.get(e.getKey()).orElse(null);
            }
        }
        return null;
    }

    /**
     * S5 Create Bearer Request (TS 29.274 §7.2.3) received from the PGW-C: the SGW-C allocates the
     * dedicated bearer's S1-U and S5-U SGW F-TEIDs and relays the request on S11 to the MME with the
     * S1-U SGW F-TEID (Table 7.2.3-2). The S5 answer follows the MME's Create Bearer Response and
     * the Sxa modification outcome ({@link #onS11CreateBearerResponse}).
     *
     * @return false when the header TEID names no S5-C session — the caller answers "Context not
     *         found" (§8.4 value 64) with header TEID 0 (§5.5.2 unknown TEID-C)
     */
    public boolean onS5cCreateBearerRequest(Gtpv2Message req) {
        SessionCheckpoint cp = sessionBySgwS5c(req.teid());
        if (cp == null) {
            return false;
        }
        ControlPeers peers = peersFor(cp);
        if (peers == null || peers.mmeS11() == null || peers.pgwS5c() == null || peers.pgwc() == null) {
            return false;
        }
        int lbi = GtpcShapes.topEbi(req);
        if (lbi != cp.ebi()) {
            LOG.warn("SgwControl Create Bearer LBI {} != S5-C session EBI {} teid=0x{}",
                    lbi, cp.ebi(), Integer.toHexString(req.teid()));
            return false;
        }
        List<Gtpv2Ie> bearer = GtpcShapes.firstBearer(req);
        Fteid s5uPgw = GtpcShapes.bearerFteid(bearer, GtpcShapes.IF_S5U_PGW);
        byte[] qos = GtpcShapes.bearerIe(bearer, GtpcShapes.BEARER_QOS);
        if (s5uPgw == null || qos == null) {
            // TS 29.274 Table 7.2.3-2: S5/8-U PGW F-TEID (C) and Bearer Level QoS (M) are required.
            LOG.warn("SgwControl Create Bearer missing S5-U PGW F-TEID / Bearer QoS teid=0x{}",
                    Integer.toHexString(req.teid()));
            return false;
        }
        byte[] tft = GtpcShapes.bearerIe(bearer, GtpcShapes.BEARER_TFT);
        Fteid s1uSgw = teids.allocate(sgwuUserAddress, GtpcShapes.IF_S1U_SGW);
        Fteid s5uSgw = teids.allocate(sgwuUserAddress, GtpcShapes.IF_S5U_SGW);
        int seq = nextS5cSequence();
        pendingCreateBearers.put(seq, new PendingCreateBearer(seq, req.sequence(), peers.pgwc(), peers.pgwS5c(),
                s5uPgw, s1uSgw, s5uSgw, cp.pfcpSeid(), qos));
        Gtpv2Message s11 = GtpcShapes.buildS11CreateBearerRequest(lbi, tft, s1uSgw, s5uPgw, qos,
                peers.mmeS11().teid(), seq, (byte) 1);
        gtp.sendCommand(new SendGtpv2Message(s11, mmeAddr(peers)));
        return true;
    }

    /**
     * S11 Create Bearer Response (TS 29.274 §7.2.4) from the MME: read the assigned EBI and the
     * S1-U eNodeB F-TEID (Table 7.2.4-2), program the dedicated bearer's Sxa PDR/FAR pair by a
     * Session Modification (TS 29.244 §7.5.4.17), and only then relay the S5 Create Bearer Response
     * to the PGW-C — the S5 answer follows the modification outcome (TS 23.401 §5.4.1 steps 10-11).
     *
     * @return true when this response completed one of our relays
     */
    public boolean onS11CreateBearerResponse(Gtpv2Message rsp) {
        PendingCreateBearer p = pendingCreateBearers.remove(rsp.sequence());
        if (p == null) {
            return false;
        }
        List<Gtpv2Ie> bearer = GtpcShapes.firstBearer(rsp);
        int ebi = GtpcShapes.ebi(rsp);
        int cause = GtpcShapes.causeOf(bearer);
        if (ebi < 5 || ebi > 15 || cause != GtpcShapes.CAUSE_ACCEPTED) {
            // The MME rejected or the EBI is unusable: relay the rejection on S5 without programming Sxa.
            // The request's EBI was 0 (Table 7.2.3-2), so an unknown EBI is echoed as 0, never -1.
            // TS 29.274 §7.6: the triggered S5 response copies the S5 request's sequence, not S11's.
            Gtpv2Message reject = GtpcShapes.buildS5cCreateBearerResponse(Math.max(ebi, 0),
                    cause < 0 ? GtpcShapes.CAUSE_SYSTEM_FAILURE : cause,
                    p.s5uSgw(), p.s5uPgw(), p.pgwS5c().teid(), p.s5Sequence(), (byte) 1);
            sendGtp(reject, p.pgwc());
            teids.release(p.s1uSgw().teid());
            teids.release(p.s5uSgw().teid());
            return true;
        }
        Fteid enbS1u = GtpcShapes.bearerFteid(bearer, GtpcShapes.IF_S1U_ENB);
        PendingDedicatedCreate d = new PendingDedicatedCreate(p.pgwc(), p.pgwS5c(), p.s5uPgw(),
                p.s1uSgw(), p.s5uSgw(), p.seid(), ebi, enbS1u, p.s5Sequence());
        pendingDedicatedCreates.put(p.seid(), d);
        try {
            // The MME's answer carries no Bearer QoS (Table 7.2.4-2), so the SGW-U gets the
            // rate of the Create Bearer Request's bearer QoS (TS 29.274 §8.15).
            GtpcShapes.BearerQos bearerQos = GtpcShapes.BearerQos.decode(p.bearerQos());
            pfcp.sendCommand(new PfcpSessionModification(sgwu, p.seid(),
                    SxaRules.createDedicated(ebi, p.s1uSgw(), p.s5uSgw(), p.s5uPgw(), enbS1u,
                            SxaRules.mbr(bearerQos), SxaRules.gbr(bearerQos), SxaRules.GATE_OPEN)));
        } catch (RuntimeException e) {
            pendingDedicatedCreates.remove(p.seid());
            LOG.warn("SgwControl Sxa dedicated create send failed seid={}: {}", p.seid(), e.toString());
            completeDedicatedCreate(d, false);
            return true;
        }
        ScheduledFuture<?> timer = pfcpTimers.schedule(() -> onDedicatedCreateTimeout(p.seid()),
                pfcpTimeoutMs, TimeUnit.MILLISECONDS);
        dedicatedCreateTimers.put(p.seid(), timer);
        return true;
    }

    /** The Sxa modification for a dedicated-bearer create answered (or timed out): relay the S5 response. */
    private void completeDedicatedCreate(PendingDedicatedCreate d, boolean accepted) {
        if (accepted) {
            dedicated.put(dedicatedKey(d.seid(), d.ebi()),
                    new DedicatedBearer(d.ebi(), d.s1uSgw(), d.s5uSgw(), d.s5uPgw(), d.enbS1u()));
            // TS 29.274 §7.6: copy the S5 Create Bearer Request's sequence.
            Gtpv2Message ok = GtpcShapes.buildS5cCreateBearerResponse(d.ebi(), GtpcShapes.CAUSE_ACCEPTED,
                    d.s5uSgw(), d.s5uPgw(), d.pgwS5c().teid(), d.s5Sequence(), (byte) 1);
            sendGtp(ok, d.pgwc());
        } else {
            LOG.warn("SgwControl Sxa dedicated create rejected — S5 Create Bearer Response rejected");
            Gtpv2Message reject = GtpcShapes.buildS5cCreateBearerResponse(d.ebi(),
                    GtpcShapes.CAUSE_SYSTEM_FAILURE, d.s5uSgw(), d.s5uPgw(),
                    d.pgwS5c().teid(), d.s5Sequence(), (byte) 1);
            sendGtp(reject, d.pgwc());
            teids.release(d.s1uSgw().teid());
            teids.release(d.s5uSgw().teid());
        }
    }

    /** Sxa dedicated-create modification response timer expired: reject the S5 response. */
    public void onDedicatedCreateTimeout(long seid) {
        dedicatedCreateTimers.remove(seid);
        PendingDedicatedCreate d = pendingDedicatedCreates.remove(seid);
        if (d == null) {
            return;
        }
        LOG.warn("SgwControl Sxa dedicated create timeout seid={} after {}ms", seid, pfcpTimeoutMs);
        completeDedicatedCreate(d, false);
    }

    /**
     * S5 Delete Bearer Request (TS 29.274 §7.2.9.2) received from the PGW-C, two shapes:
     * <ul>
     *   <li>dedicated bearers (Table 7.2.9.2-1 :1735): relay the EPS Bearer IDs on S11; the S5 answer
     *       follows the MME's Delete Bearer Response and the Sxa removal
     *       ({@link #onS11DeleteBearerResponse});</li>
     *   <li>whole PDN connection (:1733, LBI only): relay the LBI on S11; the S11 Delete Bearer
     *       Response releases the Sxa session and the checkpoint before the S5 answer
     *       ({@link #onS11DeleteBearerResponse}).</li>
     * </ul>
     *
     * @return false when the header TEID names no S5-C session (caller answers "Context not found")
     */
    public boolean onS5cDeleteBearerRequest(Gtpv2Message req) {
        SessionCheckpoint cp = sessionBySgwS5c(req.teid());
        if (cp == null) {
            return false;
        }
        ControlPeers peers = peersFor(cp);
        if (peers == null || peers.mmeS11() == null || peers.pgwS5c() == null || peers.pgwc() == null) {
            return false;
        }
        int lbi = GtpcShapes.topEbi(req);
        if (lbi >= 0) {
            // Table 7.2.9.2-1 :1733: LBI only, no EPS Bearer IDs IE (whole PDN connection).
            // §7.6 :3641: a Request triggered by a Command copies its sequence (MSB set).
            int seq = (req.sequence() & 0x80_0000) != 0 ? req.sequence() : nextS5cSequence();
            int cause = GtpcShapes.cause(req);
            pendingPdnDeletes.put(seq, new PendingPdnDelete(cp.sessionId(), lbi, req.sequence(),
                    peers.pgwc(), peers.pgwS5c()));
            gtp.sendCommand(new SendGtpv2Message(
                    GtpcShapes.buildS11PdnDeleteBearerRequest(lbi,
                            cause < 0 ? null : cause, peers.mmeS11().teid(), seq, req.recovery()),
                    mmeAddr(peers)));
            return true;
        }
        List<Integer> ebis = GtpcShapes.bearerEbis(req);
        if (ebis.isEmpty()) {
            // TS 29.274 Table 7.2.9.2-1: at least one dedicated EBI is required when no LBI is present.
            LOG.warn("SgwControl Delete Bearer without EPS Bearer IDs teid=0x{}",
                    Integer.toHexString(req.teid()));
            return false;
        }
        // §7.6 :3641: copy the Command-triggered sequence (MSB set); else a fresh one.
        int seq = (req.sequence() & 0x80_0000) != 0 ? req.sequence() : nextS5cSequence();
        pendingDeleteBearers.put(seq, new PendingDeleteBearer(seq, req.sequence(), peers.pgwc(), peers.pgwS5c(),
                cp.pfcpSeid(), ebis));
        gtp.sendCommand(new SendGtpv2Message(
                GtpcShapes.buildS11DeleteBearerRequest(ebis, peers.mmeS11().teid(), seq, (byte) 1),
                mmeAddr(peers)));
        return true;
    }

    /**
     * S11 Delete Bearer Response (TS 29.274 §7.2.10.2) from the MME: for a dedicated-bearer relay,
     * remove the Sxa PDR/FAR pairs by a Session Modification, then relay the S5 Delete Bearer
     * Response with the bearer contexts the MME answered (Table 7.2.10.2-2). For a whole-PDN
     * release, the Sxa session and the checkpoint go first and then the S5 response is relayed
     * (TS 23.401 §5.4.4.1 steps 8a-9): a failed PFCP deletion is logged, never a fake success.
     *
     * @return true when this response completed one of our relays
     */
    public boolean onS11DeleteBearerResponse(Gtpv2Message rsp) {
        PendingDeleteBearer p = pendingDeleteBearers.remove(rsp.sequence());
        if (p == null) {
            PendingPdnDelete pd = pendingPdnDeletes.remove(rsp.sequence());
            if (pd == null) {
                return false;
            }
            int cause = GtpcShapes.cause(rsp);
            releaseSession(pd.sessionId());
            sendGtp(GtpcShapes.buildS5cPdnDeleteBearerResponse(rsp, pd.lbi(), cause,
                    pd.pgwS5c().teid(), pd.s5Sequence(), rsp.recovery()), pd.pgwc());
            return true;
        }
        List<GtpcShapes.BearerCause> causes = GtpcShapes.bearerCauses(rsp);
        pendingDedicatedDeletes.put(p.seid(), p);
        try {
            pfcp.sendCommand(new PfcpSessionModification(sgwu, p.seid(),
                    SxaRules.removeDedicated(p.ebis())));
        } catch (RuntimeException e) {
            pendingDedicatedDeletes.remove(p.seid());
            LOG.warn("SgwControl Sxa dedicated delete send failed seid={}: {}", p.seid(), e.toString());
            completeDedicatedDelete(p, false);
            return true;
        }
        ScheduledFuture<?> timer = pfcpTimers.schedule(() -> onDedicatedDeleteTimeout(p.seid()),
                pfcpTimeoutMs, TimeUnit.MILLISECONDS);
        dedicatedDeleteTimers.put(p.seid(), timer);
        return true;
    }

    /** True when this TEID is an S11-C tunnel of this SGW: a Delete Bearer Command can arrive on S11 or S5. */
    public boolean ownsS11Teid(int teid) {
        return !sessions.findAllByS11cTeid(teid).isEmpty();
    }

    /**
     * S11 Delete Bearer Command (TS 29.274 §7.2.17.1) from the MME: resolve the PDN connection (the
     * S11 tunnel is per UE, §5.5.2, so the Bearer Contexts' EBIs are matched against the dedicated
     * bearers of each of its PDN connections), remember it, and forward the Command on S5/S8 with
     * the SGW S5-C F-TEID (:2389). The PGW answers with a Delete Bearer Request (handled by
     * {@link #onS5cDeleteBearerRequest}) or a Delete Bearer Failure Indication
     * ({@link #onS5cDeleteBearerFailureIndication}).
     *
     * <p>When no PDN connection can be named the SGW answers the Failure Indication itself
     * (§7.2.17.2, Table 7.2.17.2-1/-2): Cause 64 "Context not found" for an unknown tunnel, 72
     * "System failure" when several PDN connections share the tunnel and the EBIs select none.</p>
     *
     * @return false when the message is not a Delete Bearer Command
     */
    public boolean onS11DeleteBearerCommand(Gtpv2Message req, InetSocketAddress mmePeer) {
        if (req == null || req.type() != Gtpv2MessageType.DELETE_BEARER_COMMAND) {
            return false;
        }
        List<Integer> named = GtpcShapes.bearerContextEbis(req);
        List<SessionCheckpoint> all = sessions.findAllByS11cTeid(req.teid());
        SessionCheckpoint cp = null;
        for (SessionCheckpoint c : all) {
            for (int ebi : named) {
                if (dedicated.containsKey(dedicatedKey(c.pfcpSeid(), ebi))) {
                    cp = c;
                    break;
                }
            }
            if (cp != null) {
                break;
            }
        }
        if (cp == null && all.size() == 1) {
            cp = all.get(0);
        }
        Fteid mme = mmeS11(req.teid());
        ControlPeers peers = cp == null ? null : peersFor(cp);
        if (cp == null || peers == null || peers.sgwS5c() == null || peers.pgwS5c() == null) {
            int cause = all.isEmpty() ? GtpcShapes.CAUSE_CONTEXT_NOT_FOUND : GtpcShapes.CAUSE_SYSTEM_FAILURE;
            List<GtpcShapes.BearerCause> failed = named.stream().distinct()
                    .map(ebi -> new GtpcShapes.BearerCause(ebi, cause)).toList();
            LOG.warn("SgwControl Delete Bearer Command not forwardable teid=0x{} pdns={} cause={}",
                    Integer.toHexString(req.teid()), all.size(), cause);
            sendGtp(GtpcShapes.buildS11DeleteBearerFailureIndication(cause, failed,
                    mme == null ? 0 : mme.teid(), req.sequence(), req.recovery()),
                    mme == null ? mmePeer : new InetSocketAddress(mme.address(), 2123));
            return true;
        }
        Gtpv2Message s5 = GtpcShapes.buildS5cDeleteBearerCommand(req, peers.sgwS5c(),
                peers.pgwS5c().teid());
        if (wire && (gtp == null || peers.pgwc() == null)) {
            // The PGW-C is remote and not reachable from this context: answer the MME now.
            LOG.warn("SgwControl Delete Bearer Command cannot reach the PGW-C teid=0x{} peer={}",
                    Integer.toHexString(req.teid()), peers.pgwc());
            List<GtpcShapes.BearerCause> failed = named.stream().distinct()
                    .map(ebi -> new GtpcShapes.BearerCause(ebi, GtpcShapes.CAUSE_SYSTEM_FAILURE)).toList();
            sendGtp(GtpcShapes.buildS11DeleteBearerFailureIndication(GtpcShapes.CAUSE_SYSTEM_FAILURE,
                    failed, peers.mmeS11() == null ? 0 : peers.mmeS11().teid(), req.sequence(),
                    req.recovery()), mmeAddr(peers));
            return true;
        }
        pendingBearerCommands.put(req.sequence(),
                new PendingBearerCommand(cp.sessionId(), peers.mmeS11(), cp.ebi()));
        if (wire) {
            sendGtp(s5, peers.pgwc());
        } else {
            // In-process S5: hand the S5-shaped Command to the co-located PGW-C.
            pgw.onDeleteBearerCommand(s5);
        }
        return true;
    }

    /**
     * S5 Delete Bearer Failure Indication (TS 29.274 §7.2.17.2) from the PGW-C: relay Cause and the
     * failed Bearer Contexts to the MME on S11 (Table 7.2.17.2-1/-2), correlated by sequence with
     * the Command the SGW forwarded (§7.6 :3641).
     *
     * @return false when the MME cannot be named (no pending Command and no S5-C session for the
     *         header TEID): the message is logged, never answered with a fake success
     */
    public boolean onS5cDeleteBearerFailureIndication(Gtpv2Message msg) {
        if (msg == null || msg.type() != Gtpv2MessageType.DELETE_BEARER_FAILURE_INDICATION) {
            return false;
        }
        PendingBearerCommand pending = pendingBearerCommands.remove(msg.sequence());
        Fteid mme = pending == null ? null : pending.mmeS11();
        if (mme == null && msg.teid() != 0) {
            SessionCheckpoint cp = sessionBySgwS5c(msg.teid());
            ControlPeers peers = cp == null ? null : peersFor(cp);
            mme = peers == null ? null : peers.mmeS11();
        }
        if (mme == null) {
            LOG.warn("SgwControl Delete Bearer Failure Indication seq={} teid=0x{} cannot be routed to the MME",
                    msg.sequence(), Integer.toHexString(msg.teid()));
            return false;
        }
        sendGtp(GtpcShapes.buildS11DeleteBearerFailureIndication(msg, mme.teid()),
                new InetSocketAddress(mme.address(), 2123));
        return true;
    }

    /** The Sxa removal for a dedicated-bearer delete answered (or timed out): relay the S5 response. */
    private void completeDedicatedDelete(PendingDeleteBearer p, boolean accepted) {
        List<GtpcShapes.BearerCause> causes = new ArrayList<>();
        for (int ebi : p.ebis()) {
            dedicated.remove(dedicatedKey(p.seid(), ebi));
            causes.add(new GtpcShapes.BearerCause(ebi, accepted
                    ? GtpcShapes.CAUSE_ACCEPTED : GtpcShapes.CAUSE_SYSTEM_FAILURE));
        }
        // TS 29.274 §7.6: copy the S5 Delete Bearer Request's sequence.
        Gtpv2Message s5 = GtpcShapes.buildS5cDeleteBearerResponse(causes,
                accepted ? GtpcShapes.CAUSE_ACCEPTED : GtpcShapes.CAUSE_SYSTEM_FAILURE,
                p.pgwS5c().teid(), p.s5Sequence(), (byte) 1);
        sendGtp(s5, p.pgwc());
    }

    /** Sxa dedicated-delete modification response timer expired: relay a rejected S5 response. */
    public void onDedicatedDeleteTimeout(long seid) {
        dedicatedDeleteTimers.remove(seid);
        PendingDeleteBearer p = pendingDedicatedDeletes.remove(seid);
        if (p == null) {
            return;
        }
        LOG.warn("SgwControl Sxa dedicated delete timeout seid={} after {}ms", seid, pfcpTimeoutMs);
        completeDedicatedDelete(p, false);
    }

    /** The node-local dedicated-bearer record of one EBI on a PDN connection, or null. */
    public DedicatedBearer dedicated(long seid, int ebi) {
        return dedicated.get(dedicatedKey(seid, ebi));
    }

    private static String dedicatedKey(long seid, int ebi) {
        return seid + "|" + ebi;
    }

    private void sendGtp(Gtpv2Message msg, InetSocketAddress peer) {
        if (gtp == null) {
            LOG.warn("SgwControl: gtpv2c-ra not injected; {} not sent", msg.type());
            return;
        }
        gtp.sendCommand(new SendGtpv2Message(msg, peer));
    }

    private void notifyOutcomeListeners(Object outcome) {
        for (Consumer<Object> listener : outcomeListeners) {
            try {
                listener.accept(outcome);
            } catch (RuntimeException e) {
                LOG.warn("SgwControl outcome listener failed: {}", e.toString());
            }
        }
    }

    private static void cancel(ScheduledFuture<?> f) {
        if (f != null) {
            f.cancel(false);
        }
    }

    /**
     * Boot-time peer probes: PFCP association to the SGW-U, and (in wire mode) a
     * GTP Echo to the S5-C PGW-C peer so the link status board reflects honest
     * peer evidence instead of just a bound socket.
     */
    public void probePeers() {
        if (pfcp != null && sgwu != null) {
            pfcp.sendCommand(new PfcpAssociateCommand(sgwu));
        }
        if (gtp != null && wire && pgwcPeer != null) {
            gtp.sendCommand(new GtpEchoCommand(pgwcPeer));
        }
    }

    private static UeAddresses decodePdnAddress(Gtpv2Message msg) {
        Gtpv2Ie ie = msg.first(Gtpv2Ie.PDN_ADDRESS);
        if (ie == null || ie.value().length < 5 || (ie.value()[0] & 0x07) != 1) {
            return UeAddresses.none();
        }
        try {
            InetAddress a = InetAddress.getByAddress(Arrays.copyOfRange(ie.value(), 1, 5));
            if (a instanceof Inet4Address v4) {
                return new UeAddresses(v4, null);
            }
        } catch (Exception ignored) {
        }
        return UeAddresses.none();
    }

    private static PfcpFteid pf(Fteid f) {
        return new PfcpFteid(f.teid(), f.address(), f.interfaceType());
    }

    private static GtpFteid gtpFteid(Fteid f) {
        return new GtpFteid(f.teid(), f.address(), f.interfaceType());
    }

    private static Fteid apiFteid(GtpFteid g) {
        return new Fteid(g.teid(), g.address(), g.interfaceType());
    }
}
