package et.epc.pgwc;

import com.microjainslee.api.RaCommandPort;
import com.microjainslee.ra.diameter.avp.DiameterAvp;
import com.microjainslee.ra.diameter.events.DiameterAnswerEvent;
import com.microjainslee.ra.diameter.events.DiameterTimeoutEvent;
import com.microjainslee.ra.gtpv2c.Gtpv2Ie;
import com.microjainslee.ra.gtpv2c.Gtpv2Message;
import com.microjainslee.ra.gtpv2c.Gtpv2MessageType;
import com.microjainslee.ra.gtpv2c.command.SendGtpv2Message;
import et.epc.api.ApnConfig;
import et.epc.api.BearerId;
import et.epc.api.Fteid;
import et.epc.api.Imsi;
import et.epc.api.QosProfile;
import et.epc.api.SessionKeys;
import et.epc.api.UeAddresses;
import et.epc.api.cluster.EpcClusterConfig;
import et.epc.api.cluster.SessionCheckpoint;
import et.epc.api.cluster.SessionStore;
import et.epc.api.cluster.TeidAllocator;
import et.epc.pcef.ChargingId;
import et.epc.pcef.GxPolicy;
import et.epc.pcef.GxSession;
import et.epc.pcef.GxUpdate;
import et.epc.pcef.PccRule;
import et.epc.pcef.PcefService;
import et.epc.pcef.PolicyDecision;
import com.microjainslee.ra.pfcp.PfcpCodec;
import com.microjainslee.ra.pfcp.PfcpBitrate;
import com.microjainslee.ra.pfcp.PfcpFteid;
import com.microjainslee.ra.pfcp.PfcpIe;
import com.microjainslee.ra.pfcp.PfcpIes;
import com.microjainslee.ra.pfcp.PfcpMessage;
import com.microjainslee.ra.pfcp.PfcpMessageType;
import com.microjainslee.ra.pfcp.PfcpUsageReport;
import com.microjainslee.ra.pfcp.command.PfcpAssociateCommand;
import com.microjainslee.ra.pfcp.command.PfcpSessionDeletion;
import com.microjainslee.ra.pfcp.command.PfcpSessionEstablishment;
import com.microjainslee.ra.pfcp.command.PfcpSessionModification;
import com.microjainslee.ra.pfcp.command.SendPfcpMessage;
import et.epc.pcef.UsageRecord;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * PGW-C domain helper invoked by {@code GtpGatewaySbb}. PFCP leaves on
 * {@code pfcp-ra} via {@link RaCommandPort}; this class does not bind sockets.
 *
 * <p>A session is one PDN connection, identified by the IMSI and the EBI of its
 * default bearer; the interface type is always S5/S8 in this node (the only
 * GTP-C interface an EPC PGW-C has here), which completes the TS 29.274 §7.2.1
 * collision triplet [IMSI, EPS Bearer ID, Interface type]. Two PDN connections
 * of one UE (e.g. {@code internet} and {@code ims}) therefore hold separate
 * checkpoints, TEIDs, SEIDs, charging ids and addresses.
 *
 * <p>Sxb session establishment is two-phase (TS 29.244 §7.5.2): {@link #beginEstablish}
 * sends the Session Establishment Request and returns; the checkpoint and the
 * {@link CreateSessionResult} exist only after {@link #onPfcpEstablishmentResponse}
 * returns Cause 1 ("Request accepted"). Any other cause, or the response timer
 * expiring ({@code ra-pfcp} raises no PFCP timeout event, so a scheduled timer in
 * this class fires {@link #onEstablishmentTimeout}), releases everything the
 * allocation reserved (UE IP, TEIDs, PCEF session) and completes with a rejection
 * the caller turns into a GTP-v2 Cause 73 on S5-C. Nothing blocks a caller thread.
 *
 * <p>Session deletion is likewise two-phase so the final Usage Reports the UP
 * may carry in the Session Deletion Response (TS 29.244 §7.5.7) are charged
 * before the PCEF session closes; the response timer finalises without them.
 */
public final class PgwControl {

    private static final Logger LOG = LogManager.getLogger(PgwControl.class);

    /** Defaults for the compat constructor (combined CP+UP lab addressing). */
    public static final long DEFAULT_URR_VOLUME_THRESHOLD_BYTES = SxbRules.DEFAULT_VOLUME_THRESHOLD_BYTES;
    public static final int DEFAULT_URR_TIME_THRESHOLD_SECONDS = SxbRules.DEFAULT_TIME_THRESHOLD_SECONDS;
    public static final long DEFAULT_PFCP_TIMEOUT_MS = 5_000L;

    /** TS 29.244 §8.2.1 cause 65 — no PFCP session context for the SEID. */
    public static final int PFCP_CAUSE_SESSION_CONTEXT_NOT_FOUND = 65;

    /** Gx application id and CCR/CCA command code (TS 29.212 §5.6.2). */
    public static final long GX_APPLICATION_ID = 16_777_238L;
    public static final int GX_CCR_CMD = 272;

    /** TS 29.274 IE types carried by a Delete Bearer Command (Table 7.2.17.1-1). */
    static final int IE_USER_LOCATION_INFO = 86;
    static final int IE_UE_TIME_ZONE = 114;
    static final int IE_RAN_NAS_CAUSE = 172;

    /** TS 29.212 §5.3.7 Event-Trigger values the bearer-loss CCR-U reports. */
    static final long TRIGGER_USER_LOCATION_CHANGE = 13L;
    static final long TRIGGER_UE_TIME_ZONE_CHANGE = 25L;
    static final long TRIGGER_TAI_CHANGE = 26L;
    static final long TRIGGER_ECGI_CHANGE = 27L;
    static final long TRIGGER_ACCESS_NETWORK_INFO_REPORT = 45L;
    static final long TRIGGER_RESOURCE_RELEASE = 53L;
    static final long TRIGGER_ENODEB_CHANGE = 54L;

    private final EpcClusterConfig cluster;
    private final TeidAllocator teids;
    private final Ipam ipam;
    private final PcefService pcef;
    private final SessionStore sessions;
    private final RaCommandPort pfcp;
    /** Control-plane address advertised in the S5-C F-TEID (TS 29.274 §8.22 type 7). */
    private final InetAddress localS5;
    /** User-plane address advertised in the S5-U F-TEID (type 5): the PGW-U, not this node. */
    private final InetAddress localS5u;
    private final InetSocketAddress pgwu;
    private final long urrVolumeThresholdBytes;
    private final int urrTimeThresholdSeconds;
    private final long pfcpTimeoutMs;
    private final AtomicLong seid;
    private final AtomicLong generation = new AtomicLong(1);
    /** Sxb SEID -> PGW checkpoint id correlate for inbound PFCP Session Reports. */
    private final ConcurrentHashMap<Long, String> bySeid = new ConcurrentHashMap<>();
    /** PGW S5-C TEID → SGW-C peer: a cache of the PGW checkpoint (shared store, survives failover). */
    private final ConcurrentHashMap<Integer, S5cPeer> s5cPeers = new ConcurrentHashMap<>();
    /** CP SEID → establishment in flight (phase 1 done, PFCP response awaited). */
    private final ConcurrentHashMap<Long, PendingEstablish> pendingEstablishments = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, ScheduledFuture<?>> establishTimers = new ConcurrentHashMap<>();
    /** CP SEID → deletion in flight (PFCP Deletion sent, final usage awaited). */
    private final ConcurrentHashMap<Long, PendingDelete> pendingDeletions = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, ScheduledFuture<?>> deletionTimers = new ConcurrentHashMap<>();
    private final CopyOnWriteArrayList<Consumer<EstablishOutcome>> establishListeners = new CopyOnWriteArrayList<>();
    private final ScheduledExecutorService pfcpTimers;
    /** Optional GTP-C command port for PGW-C-initiated S5-C bearer messages (wire mode). */
    private final RaCommandPort gtp;
    private final AtomicInteger s5cSequence = new AtomicInteger(1);
    private final AtomicLong chargingIds = new AtomicLong(0x1000_0000L);
    /** S5-C sequence → dedicated-bearer create pending (awaiting the SGW-C's Create Bearer Response). */
    private final ConcurrentHashMap<Integer, PendingCreateBearer> pendingCreateBearers = new ConcurrentHashMap<>();
    /** Sxb CP SEID → dedicated-bearer create awaiting the UP's Session Modification Response. */
    private final ConcurrentHashMap<Long, PendingDedicatedCreate> pendingDedicatedCreates = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, ScheduledFuture<?>> dedicatedCreateTimers = new ConcurrentHashMap<>();
    /**
     * (our S5-C TEID, sequence) → dedicated-bearer delete pending (awaiting the SGW-C's Delete
     * Bearer Response). §7.6 :3638: a sequence number is unique per peer endpoint only, so the
     * local TEID of the PDN connection is part of the identity.
     */
    private final ConcurrentHashMap<BearerKey, PendingDeleteBearer> pendingDeleteBearers = new ConcurrentHashMap<>();
    /** (our S5-C TEID, sequence) → GTP-phase response timer of a PGW-C-initiated Delete Bearer Request. */
    private final ConcurrentHashMap<BearerKey, ScheduledFuture<?>> bearerDeleteTimers = new ConcurrentHashMap<>();
    /** S5-C sequence → PDN disconnect pending (operator action, awaiting the SGW-C's Delete Bearer Response). */
    private final ConcurrentHashMap<Integer, PendingPdnDisconnect> pendingPdnDisconnects = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Integer, ScheduledFuture<?>> pdnDisconnectTimers = new ConcurrentHashMap<>();
    /** Sxb CP SEID → dedicated-bearer delete awaiting the UP's Session Modification Response. */
    private final ConcurrentHashMap<Long, PendingDeleteBearer> pendingDedicatedDeletes = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, ScheduledFuture<?>> dedicatedDeleteTimers = new ConcurrentHashMap<>();
    /** {@code [imsi|ebi]} → dedicated-bearer state (S5-U PGW/SGW F-TEIDs). */
    private final ConcurrentHashMap<String, DedicatedBearer> dedicated = new ConcurrentHashMap<>();
    /** Gx client seam for PCEF-initiated IP-CAN Session Modification; null until the host wires it. */
    private volatile Supplier<? extends GxPort> gxPort;
    /** Gx Session-Id → outstanding CCR-U procedures, oldest first (one per CC-Request-Number). */
    private final ConcurrentHashMap<String, ConcurrentLinkedQueue<PendingGxUpdate>> pendingGxUpdates =
            new ConcurrentHashMap<>();
    /** Visible outcome counters of the Gx update path (no silent success). */
    private final AtomicLong gxUpdatesSent = new AtomicLong();
    private final AtomicLong gxUpdatesRefused = new AtomicLong();
    private final AtomicLong gxUpdatesFailed = new AtomicLong();
    private final AtomicLong gxUpdatesTimedOut = new AtomicLong();
    /** Sxb SEID → Gx session whose default-bearer QER is being re-authorised (Update QER in flight). */
    private final ConcurrentHashMap<Long, String> pendingGxQerUpdates = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, ScheduledFuture<?>> gxQerTimers = new ConcurrentHashMap<>();
    private final AtomicLong gxQerUpdates = new AtomicLong();

    public PgwControl(
            EpcClusterConfig cluster,
            Ipam ipam,
            PcefService pcef,
            SessionStore sessions,
            RaCommandPort pfcp,
            InetAddress localS5,
            InetSocketAddress pgwu) {
        this(cluster, ipam, pcef, sessions, pfcp, localS5, pgwu, localS5,
                DEFAULT_URR_VOLUME_THRESHOLD_BYTES, DEFAULT_URR_TIME_THRESHOLD_SECONDS, DEFAULT_PFCP_TIMEOUT_MS);
    }

    /**
     * @param localS5u user-plane address put in the S5-U PGW F-TEID (the PGW-U's
     *                 address; {@code localS5} stays the S5-C control address)
     * @param urrVolumeThresholdBytes URR volume threshold (TS 29.244 §8.2.24)
     * @param urrTimeThresholdSeconds URR periodic-reporting interval (§8.2.25)
     * @param pfcpTimeoutMs PFCP response timer for establishment/deletion phases
     */
    public PgwControl(
            EpcClusterConfig cluster,
            Ipam ipam,
            PcefService pcef,
            SessionStore sessions,
            RaCommandPort pfcp,
            InetAddress localS5,
            InetSocketAddress pgwu,
            InetAddress localS5u,
            long urrVolumeThresholdBytes,
            int urrTimeThresholdSeconds,
            long pfcpTimeoutMs) {
        this(cluster, ipam, pcef, sessions, pfcp, localS5, pgwu, localS5u,
                urrVolumeThresholdBytes, urrTimeThresholdSeconds, pfcpTimeoutMs, null);
    }

    /**
     * @param gtp the GTP-C command port for PGW-C-initiated S5-C Create/Delete Bearer messages;
     *             {@code null} in a combined (in-process) deployment where the SGW-C owns the S5 leg
     */
    public PgwControl(
            EpcClusterConfig cluster,
            Ipam ipam,
            PcefService pcef,
            SessionStore sessions,
            RaCommandPort pfcp,
            InetAddress localS5,
            InetSocketAddress pgwu,
            InetAddress localS5u,
            long urrVolumeThresholdBytes,
            int urrTimeThresholdSeconds,
            long pfcpTimeoutMs,
            RaCommandPort gtp) {
        this.cluster = Objects.requireNonNull(cluster);
        this.teids = new TeidAllocator(cluster.nodeIndex());
        this.ipam = Objects.requireNonNull(ipam);
        this.pcef = Objects.requireNonNull(pcef);
        this.sessions = Objects.requireNonNull(sessions);
        this.pfcp = Objects.requireNonNull(pfcp);
        this.localS5 = Objects.requireNonNull(localS5);
        this.pgwu = Objects.requireNonNull(pgwu);
        this.localS5u = Objects.requireNonNull(localS5u);
        if (urrVolumeThresholdBytes < 0 || urrTimeThresholdSeconds < 0) {
            throw new IllegalArgumentException("URR thresholds must be >= 0");
        }
        if (pfcpTimeoutMs <= 0) {
            throw new IllegalArgumentException("pfcpTimeoutMs must be > 0");
        }
        this.urrVolumeThresholdBytes = urrVolumeThresholdBytes;
        this.urrTimeThresholdSeconds = urrTimeThresholdSeconds;
        this.pfcpTimeoutMs = pfcpTimeoutMs;
        this.gtp = gtp;
        this.seid = new AtomicLong((((long) cluster.nodeIndex()) << 32) | 1L);
        this.pfcpTimers = Executors.newScheduledThreadPool(1, r -> {
            Thread t = new Thread(r, "pgwc-pfcp-timer");
            t.setDaemon(true);
            return t;
        });
        // Bearer-plane consumer of CCA-U/RAR decisions (TS 29.212 §4.5.8, §4.5.9).
        this.pcef.addGxPolicyListener(this::onGxPolicy);
    }

    /** Stop the PFCP response timers (host shutdown). */
    public void close() {
        pfcpTimers.shutdownNow();
    }

    /** Register a completion listener for Sxb establishments (event- and timer-driven). */
    public void addEstablishListener(Consumer<EstablishOutcome> listener) {
        establishListeners.add(Objects.requireNonNull(listener));
    }

    /** Boot-time Sxb PFCP association probe to the PGW-U. */
    public void probePeers() {
        if (pfcp != null && pgwu != null) {
            pfcp.sendCommand(new PfcpAssociateCommand(pgwu));
        }
    }

    /** Resources of one PDN connection reserved before the policy is known (TS 23.401 §5.3.2.1 step 14). */
    public record Allocation(Imsi imsi, ApnConfig apn, UeAddresses ue, ChargingId charging,
                             Fteid pgwS5c, Fteid pgwS5u, long seid, int ebi) {
        public String ueIpv4() {
            return ue.ipv4() == null ? "" : ue.ipv4().getHostAddress();
        }
    }

    /** Outcome of one Sxb establishment phase. */
    public record EstablishOutcome(long seid, CreateSessionResult result, int pfcpCause) {
        public boolean accepted() {
            return result != null;
        }
    }

    private record PendingEstablish(Allocation alloc, Fteid sgwS5u, PolicyDecision policy) {}

    private record PendingDelete(Imsi imsi, String apn, int ebi, long chargingId, long seid,
                                 int pgwS5cTeid, int pgwS5uTeid) {}

    /** A PGW-C-initiated Create Bearer awaiting the SGW-C's Create Bearer Response (then Sxb). */
    private record PendingCreateBearer(Imsi imsi, int lbi, Fteid pgwS5u, long chargingId, int sgwS5cTeid,
                                       PccRule rule) {}

    /** A dedicated-bearer create in its Sxb phase, awaiting the UP's Session Modification Response. */
    private record PendingDedicatedCreate(Imsi imsi, Fteid pgwS5u, Fteid sgwS5u, long seid, int ebi,
                                          long chargingId, String ruleName) {}

    /** A PGW-C-initiated Delete Bearer awaiting the SGW-C's Delete Bearer Response (then Sxb). */
    private record PendingDeleteBearer(Imsi imsi, long seid, List<Integer> ebis, int sgwS5cTeid,
                                       boolean fromCommand) {}

    /**
     * Identity of one outstanding S5-C procedure: our own S5-C TEID for the PDN connection (the
     * header TEID a Command addresses, §5.5.2, and the one its Response carries back) plus the
     * sequence number, which §7.6 :3638 makes unique per peer endpoint only.
     */
    private record BearerKey(int localTeid, int sequence) {}

    /** A whole-PDN-connection Delete Bearer Request awaiting the SGW-C's Delete Bearer Response. */
    private record PendingPdnDisconnect(Imsi imsi, int lbi, int sgwS5cTeid) {}

    /** One CCR-U sent for a bearer loss, awaiting its CCA-U (or the Tx timeout). */
    private record PendingGxUpdate(String sessionId, long requestNumber, Imsi imsi, int lbi, String apn) {}

    /**
     * Gx transport seam of the PGW-C: the wire client sends the CCR-U and parses the CCA/RAR policy.
     * Kept as an interface so the S5/Sxb procedures stay testable without a Diameter peer.
     */
    public interface GxPort {
        /** True when a CCR can go out now (wire mode and a CEA-ready PCRF). */
        boolean canSend();

        /** Send one CCR-U; the returned Session-Id is the Gx session it went out on. */
        Optional<String> sendCcrUpdate(GxUpdate update);

        /** Send the CCR-T of a PDN connection that is gone (TS 29.212 §4.5.7). */
        Optional<String> sendCcrTermination(Imsi imsi, String apn, long chargingId, long requestNumber);

        /** Parse a CCA/RAR into its policy, or null when it is not a usable Gx answer. */
        GxPolicy policy(String apn, DiameterAnswerEvent answer);
    }

    /**
     * Outcome of an operator-requested PDN disconnect: whether the S5-C Delete Bearer Request left
     * this node, its sequence, and why not when it did not.
     */
    public record DisconnectOutcome(boolean sent, int sequence, String reason) {
        static DisconnectOutcome refused(String reason) {
            return new DisconnectOutcome(false, 0, reason);
        }
    }

    /** Node-local dedicated-bearer state: its EBI and the S5-U PGW/SGW F-TEIDs of its GTP-U tunnel. */
    public record DedicatedBearer(int ebi, Fteid pgwS5u, Fteid sgwS5u, long chargingId,
                                  String ruleName) {}

    /**
     * UE IP, Charging-Id, S5-C / S5-U TEIDs and the Sxb SEID of one PDN connection;
     * nothing is programmed yet. A still-live session with the same [IMSI, EBI]
     * (UE re-attached without a Delete Session) is released first: its PFCP
     * session is deleted and its charging continues in the pending-deletion
     * state until the UP's final usage arrives. A session with another EBI of
     * the same UE is left alone (TS 29.274 §7.2.1).
     */
    public Allocation allocate(Imsi imsi, ApnConfig apn, int ebi) {
        releaseExisting(imsi, ebi);
        UeAddresses ue = ipam.allocate(imsi, ebi, apn.pdnType());
        try {
            ChargingId charging = pcef.open(imsi, apn.apn(), PcefService.Product.POSTPAID);
            // TS 29.274 §8.22: 7 = S5/S8 PGW GTP-C, 5 = S5/S8 PGW GTP-U.
            return new Allocation(imsi, apn, ue, charging, teids.allocate(localS5, 7),
                    teids.allocate(localS5u, 5), seid.getAndIncrement(), ebi);
        } catch (RuntimeException e) {
            ipam.release(imsi, ebi);
            throw e;
        }
    }

    /** Give back what {@link #allocate} reserved (policy rejected the session). */
    public void release(Allocation a) {
        ipam.release(a.imsi(), a.ebi());
        teids.release(a.pgwS5c().teid());
        teids.release(a.pgwS5u().teid());
        pcef.close(a.charging());
    }

    /**
     * Phase 1 of Sxb establishment (TS 29.244 §7.5.2): send the Session
     * Establishment Request (with the URR of {@link SxbRules}) and return.
     * Completion arrives on {@link #onPfcpEstablishmentResponse} or
     * {@link #onEstablishmentTimeout}; listeners are notified in both cases.
     */
    public void beginEstablish(Allocation a, Fteid sgwS5u, PolicyDecision policy) {
        Objects.requireNonNull(a);
        Objects.requireNonNull(sgwS5u);
        Objects.requireNonNull(policy);
        pendingEstablishments.put(a.seid(), new PendingEstablish(a, sgwS5u, policy));
        try {
            pfcp.sendCommand(new PfcpSessionEstablishment(pgwu, a.seid(),
                    SxbRules.establish(pf(a.pgwS5u()), pf(sgwS5u), a.ue().ipv4(),
                            urrVolumeThresholdBytes, urrTimeThresholdSeconds, policy)));
        } catch (RuntimeException e) {
            pendingEstablishments.remove(a.seid());
            release(a);
            throw e;
        }
        scheduleEstablishTimeout(a.seid());
    }

    /**
     * One step to phase 1 with the synchronous policy
     * ({@link PcefService#beginGxSession} never waits on the wire here): allocate,
     * take the in-process/static decision, start Sxb establishment. Completion is
     * {@link #onPfcpEstablishmentResponse} / {@link #onEstablishmentTimeout}.
     * The wire Gx path is two-phase in {@code PgwS5cProcedure}:
     * {@link #allocate} → CCA event → {@link #beginEstablish}.
     *
     * @return the allocation (its SEID correlates the PFCP response)
     */
    public Allocation beginCreate(Imsi imsi, ApnConfig apn, int ebi, Fteid sgwS5u) {
        return beginCreate(imsi, apn, ebi, sgwS5u, null);
    }

    /**
     * @param beforeSend runs with the allocation (hence its SEID) after the policy
     *                   exists but before the Sxb request leaves; the caller
     *                   registers its PFCP-response correlation there so a fast
     *                   response cannot overtake the registration
     */
    public Allocation beginCreate(Imsi imsi, ApnConfig apn, int ebi, Fteid sgwS5u,
                                  java.util.function.Consumer<Allocation> beforeSend) {
        Allocation a = allocate(imsi, apn, ebi);
        PolicyDecision policy;
        try {
            policy = pcef.beginGxSession(imsi, apn.apn(), a.ueIpv4(), a.charging().value(),
                    WirePcrfClient.REQ_TYPE_INITIAL);
        } catch (RuntimeException e) {
            release(a);
            throw e;
        }
        if (beforeSend != null) {
            beforeSend.accept(a);
        }
        beginEstablish(a, sgwS5u, policy);
        return a;
    }

    /**
     * Phase 2, on the PFCP Session Establishment Response (correlated on the CP
     * SEID in the response header, TS 29.244 §7.5.2; the RA assigns the request
     * sequence internally, the response sequence is logged for de-duplication).
     * Cause 1 checkpoints the session; any other cause (or a missing Cause)
     * deletes the half-built UP session and releases the allocation.
     */
    public Optional<EstablishOutcome> onPfcpEstablishmentResponse(PfcpMessage msg) {
        if (msg == null || msg.type() != PfcpMessageType.SESSION_ESTABLISHMENT_RESPONSE) {
            return Optional.empty();
        }
        PendingEstablish p = pendingEstablishments.remove(msg.seid());
        if (p == null) {
            LOG.debug("PgwControl unsolicited/duplicate Sxb Establishment Response seid={} seq={}",
                    msg.seid(), msg.sequence());
            return Optional.empty();
        }
        cancel(establishTimers.remove(msg.seid()));
        int cause = pfcpCause(msg);
        EstablishOutcome outcome;
        if (pfcpAccepted(cause)) {
            Allocation a = p.alloc();
            SessionKeys keys = new SessionKeys(a.imsi(), new BearerId(a.ebi()));
            sessions.put(new SessionCheckpoint(
                    SessionCheckpoint.pgwId(keys), "pgw", a.imsi().digits(), a.apn().apn(), a.ebi(),
                    cluster.nodeId(), generation.getAndIncrement(), a.ueIpv4(),
                    null, p.sgwS5u().key(), a.pgwS5u().key(), a.charging().value(),
                    Long.toUnsignedString(a.seid()), 0, a.seid()));
            bySeid.put(a.seid(), SessionCheckpoint.pgwId(keys));
            CreateSessionResult result = new CreateSessionResult(a.ue(), a.pgwS5c(), a.pgwS5u(), a.charging(),
                    p.policy(), a.seid(), a.apn().pcoContainers());
            outcome = new EstablishOutcome(a.seid(), result, cause);
        } else {
            LOG.warn("PgwControl Sxb Establishment rejected seid={} seq={} pfcpCause={}",
                    msg.seid(), msg.sequence(), cause);
            pfcp.sendCommand(new PfcpSessionDeletion(pgwu, p.alloc().seid(), List.of()));
            release(p.alloc());
            outcome = new EstablishOutcome(p.alloc().seid(), null, cause);
        }
        notifyEstablishListeners(outcome);
        return Optional.of(outcome);
    }

    /** PFCP response timer expired (scheduled by {@link #beginEstablish}): reject and release. */
    public Optional<EstablishOutcome> onEstablishmentTimeout(long seid) {
        establishTimers.remove(seid);
        PendingEstablish p = pendingEstablishments.remove(seid);
        if (p == null) {
            return Optional.empty();
        }
        LOG.warn("PgwControl Sxb Establishment timeout seid={} after {}ms", seid, pfcpTimeoutMs);
        pfcp.sendCommand(new PfcpSessionDeletion(pgwu, seid, List.of()));
        release(p.alloc());
        EstablishOutcome outcome = new EstablishOutcome(seid, null, -1);
        notifyEstablishListeners(outcome);
        return Optional.of(outcome);
    }

    public int pendingEstablishmentCount() {
        return pendingEstablishments.size();
    }

    public int pendingDeletionCount() {
        return pendingDeletions.size();
    }

    /** The Charging-Id of one PDN connection (the Gx session is keyed on it), or 0. */
    public long chargingId(Imsi imsi, int ebi) {
        return sessions.get(SessionCheckpoint.pgwId(new SessionKeys(imsi, new BearerId(ebi))))
                .map(SessionCheckpoint::chargingId).orElse(0L);
    }

    /**
     * Start Sxb deletion of one PDN connection (TS 29.244 §7.5.6): send the
     * Session Deletion Request and keep the charging identity in the
     * pending-deletion state so the final Usage Reports of the Session Deletion
     * Response (§7.5.7) are charged before the PCEF session closes
     * ({@link #onPfcpDeletionResponse}); the response timer finalises without
     * them ({@link #onDeletionTimeout}). Other PDN connections of the UE are
     * untouched.
     */
    public void deleteSession(Imsi imsi, int ebi) {
        SessionKeys keys = new SessionKeys(imsi, new BearerId(ebi));
        Optional<SessionCheckpoint> found = sessions.get(SessionCheckpoint.pgwId(keys));
        if (found.isEmpty()) {
            if (cancelPendingEstablishment(imsi, ebi) && !hasActiveSession(imsi, ebi)) {
                ipam.release(imsi, ebi);
            }
            return;
        }
        SessionCheckpoint cp = found.get();
        sessions.remove(cp.sessionId());
        bySeid.remove(cp.pfcpSeid());
        // The S5-C peer cache mirrors the checkpoint: a deleted PDN connection leaves no peer
        // behind, so a later Command for that TEID gets TEID 0 + Context not found (§5.5.2).
        if (cp.s5cTeid() != 0) {
            s5cPeers.remove(cp.s5cTeid());
        }
        if (cp.pgwS5c() != null) {
            s5cPeers.remove(cp.pgwS5c().teid());
        }
        PendingDelete pd = new PendingDelete(cp.imsi(), cp.apn(), cp.ebi(), cp.chargingId(), cp.pfcpSeid(),
                cp.pgwS5c() == null ? 0 : cp.pgwS5c().teid(),
                cp.pgwS5u() == null ? 0 : cp.pgwS5u().teid());
        pendingDeletions.put(pd.seid(), pd);
        try {
            pfcp.sendCommand(new PfcpSessionDeletion(pgwu, cp.pfcpSeid(), List.of()));
        } catch (RuntimeException e) {
            LOG.warn("PgwControl Sxb Deletion send failed seid={}: {}", cp.pfcpSeid(), e.toString());
            pendingDeletions.remove(pd.seid());
            finaliseDelete(pd);
            return;
        }
        scheduleDeletionTimeout(pd.seid());
    }

    /**
     * Session Deletion Response (TS 29.244 §7.5.7): charge any Usage Report (Session
     * Deletion Response) IEs it carries, then close the session. A response for an
     * unknown SEID (duplicate, or deletion already timed out) is ignored.
     *
     * @return true when a pending deletion was completed by this response
     */
    public boolean onPfcpDeletionResponse(PfcpMessage msg) {
        if (msg == null || msg.type() != PfcpMessageType.SESSION_DELETION_RESPONSE) {
            return false;
        }
        PendingDelete pd = pendingDeletions.remove(msg.seid());
        if (pd == null) {
            LOG.debug("PgwControl unsolicited/duplicate Sxb Deletion Response seid={} seq={}",
                    msg.seid(), msg.sequence());
            return false;
        }
        cancel(deletionTimers.remove(msg.seid()));
        int cause = pfcpCause(msg);
        if (!pfcpAccepted(cause)) {
            LOG.warn("PgwControl Sxb Deletion Response seid={} seq={} pfcpCause={}",
                    msg.seid(), msg.sequence(), cause);
        }
        List<PfcpUsageReport> reports;
        try {
            reports = PfcpCodec.decodeUsageReports(msg.payload());
        } catch (RuntimeException e) {
            LOG.warn("PgwControl Sxb Deletion Response usage undecodable seid={}: {}",
                    msg.seid(), e.toString());
            reports = List.of();
        }
        if (!reports.isEmpty()) {
            applyUsage(pd.imsi(), pd.apn(), new ChargingId(pd.chargingId()), reports);
        }
        finaliseDelete(pd);
        return true;
    }

    /** Deletion response timer expired: close the session without final UP usage. */
    public boolean onDeletionTimeout(long seid) {
        deletionTimers.remove(seid);
        PendingDelete pd = pendingDeletions.remove(seid);
        if (pd == null) {
            return false;
        }
        LOG.warn("PgwControl Sxb Deletion timeout seid={} after {}ms; final usage not received",
                seid, pfcpTimeoutMs);
        finaliseDelete(pd);
        return true;
    }

    private void finaliseDelete(PendingDelete pd) {
        teids.release(pd.pgwS5cTeid());
        teids.release(pd.pgwS5uTeid());
        try {
            pcef.close(new ChargingId(pd.chargingId()));
        } catch (RuntimeException e) {
            LOG.warn("PgwControl close charging {} failed seid={}: {}",
                    pd.chargingId(), pd.seid(), e.toString());
        }
        // The PDN connection is gone: close the Gx session (CCR-T) if nothing already did, then forget it.
        Optional<GxSession> gxSession = pcef.gxSessionByChargingId(pd.chargingId());
        if (gxSession.isPresent()) {
            long requestNumber = gxSession.get().nextRequestNumber();
            if (pcef.endGxSession(pd.chargingId())) {
                GxPort gx = gx();
                if (gx != null && gx.canSend()) {
                    gx.sendCcrTermination(pd.imsi(), pd.apn(), pd.chargingId(), requestNumber);
                } else {
                    LOG.warn("Gx CCR-T for charging={} not sent: PCRF not reachable", pd.chargingId());
                }
            }
        }
        if (!hasActiveSession(pd.imsi(), pd.ebi())) {
            ipam.release(pd.imsi(), pd.ebi());
        }
    }

    private boolean hasActiveSession(Imsi imsi, int ebi) {
        if (sessions.get(SessionCheckpoint.pgwId(new SessionKeys(imsi, new BearerId(ebi)))).isPresent()) {
            return true;
        }
        for (PendingEstablish p : pendingEstablishments.values()) {
            if (p.alloc().imsi().equals(imsi) && p.alloc().ebi() == ebi) {
                return true;
            }
        }
        return false;
    }

    /** Release a still-unestablished session for [IMSI, EBI] (re-attach / delete before Sxb answered). */
    private boolean cancelPendingEstablishment(Imsi imsi, int ebi) {
        boolean cancelled = false;
        for (PendingEstablish p : pendingEstablishments.values()) {
            Allocation a = p.alloc();
            if (a.imsi().equals(imsi) && a.ebi() == ebi) {
                if (pendingEstablishments.remove(a.seid()) == null) {
                    continue;
                }
                cancel(establishTimers.remove(a.seid()));
                pfcp.sendCommand(new PfcpSessionDeletion(pgwu, a.seid(), List.of()));
                teids.release(a.pgwS5c().teid());
                teids.release(a.pgwS5u().teid());
                // Charging closes now; the UE-IP mapping is kept (a re-allocate for
                // the same PDN connection reuses it) and released by the caller's lifecycle.
                try {
                    pcef.close(a.charging());
                } catch (RuntimeException e) {
                    LOG.warn("PgwControl close superseded charging {} failed: {}",
                            a.charging().value(), e.toString());
                }
                EstablishOutcome outcome = new EstablishOutcome(a.seid(), null, -1);
                notifyEstablishListeners(outcome);
                cancelled = true;
            }
        }
        return cancelled;
    }

    /**
     * TS 29.274 §7.2.1 at the PGW: a new Create Session colliding with an
     * existing PDN connection context ([IMSI, EBI, interface type] = S5/S8 here)
     * is a request for a new session, so the old one is deleted first. The PGW
     * then allocates a new S5/S8-C F-TEID for the new PDN connection (the
     * allocator never reissues a live or quarantined TEID).
     */
    private void releaseExisting(Imsi imsi, int ebi) {
        cancelPendingEstablishment(imsi, ebi);
        if (sessions.get(SessionCheckpoint.pgwId(new SessionKeys(imsi, new BearerId(ebi)))).isPresent()) {
            // Re-attach without Delete Session: delete the old PFCP session (its
            // final usage still lands via the pending-deletion state).
            deleteSession(imsi, ebi);
        }
    }

    /** The SGW-C end of an S5-C session: who to answer, and with which header TEID. */
    public record S5cPeer(Imsi imsi, String apn, int ebi, Fteid sgwS5c) {}

    /** Remember the SGW-C's S5-C F-TEID under our PGW S5-C TEID (header TEID of its later requests). */
    public void registerS5c(int pgwS5cTeid, S5cPeer peer) {
        s5cPeers.put(pgwS5cTeid, peer);
        String id = SessionCheckpoint.pgwId(new SessionKeys(peer.imsi(), new BearerId(peer.ebi())));
        sessions.get(id).ifPresent(cp -> sessions.put(
                cp.withControlPeers(null, peer.sgwS5c(), null, null, pgwS5cTeid)));
    }

    /** The SGW-C end of an S5-C session by our S5-C TEID: local cache, else the shared store. */
    public S5cPeer s5cPeer(int pgwS5cTeid) {
        S5cPeer local = s5cPeers.get(pgwS5cTeid);
        if (local != null) {
            return local;
        }
        return sessions.findByS5cTeid(pgwS5cTeid)
                .filter(cp -> cp.sgwS5cKey() != null)
                .map(cp -> new S5cPeer(cp.imsi(), cp.apn(), cp.ebi(), cp.sgwS5c()))
                .orElse(null);
    }

    /** S5-C Delete Session (TS 29.274 §7.2.9) of the LBI's PDN connection; null if unknown. */
    public S5cPeer deleteByS5cTeid(int pgwS5cTeid) {
        S5cPeer peer = s5cPeer(pgwS5cTeid);
        s5cPeers.remove(pgwS5cTeid);
        if (peer != null) {
            deleteSession(peer.imsi(), peer.ebi());
        }
        return peer;
    }

    /**
     * Applies PGW-U Usage Reports from an inbound PFCP Session Report Request to
     * the PCEF charging session correlated by Sxb SEID, then checks the Gy
     * overrun guard (log-only; no OCS wire here).
     *
     * @return false when the SEID has no known PGW session (caller answers
     *         Cause "Session context not found"); never throws.
     */
    public boolean reportUsage(long seid, List<PfcpUsageReport> reports) {
        String sessionId = bySeid.get(seid);
        Optional<SessionCheckpoint> found =
                sessionId == null ? Optional.empty() : sessions.get(sessionId);
        if (found.isEmpty()) {
            // After a failover the local SEID cache is cold: the checkpoint holds the SEID.
            found = sessions.findByPfcpSeid(seid, "pgw");
            found.ifPresent(cp -> bySeid.put(seid, cp.sessionId()));
        }
        if (found.isPresent()) {
            SessionCheckpoint cp = found.get();
            ChargingId charging = new ChargingId(cp.chargingId());
            for (PfcpUsageReport report : reports == null ? List.<PfcpUsageReport>of() : reports) {
                try {
                    pcef.reportUsage(new UsageRecord(cp.imsi(), cp.apn(), charging,
                            report.uplinkVolume(), report.downlinkVolume()));
                } catch (RuntimeException e) {
                    LOG.warn("PgwControl usage report dropped seid={} charging={} urr={}: {}",
                            seid, cp.chargingId(), report.urrId(), e.toString());
                    return false;
                }
            }
            Long granted = pcef.grantedOctets(charging);
            if (pcef.isOverGrantedQuota(charging, granted == null ? 0L : granted)) {
                LOG.debug("PgwControl over granted Gy quota seid={} charging={} granted={}",
                        seid, cp.chargingId(), granted);
            }
            return true;
        }
        PendingDelete pd = pendingDeletions.get(seid);
        if (pd != null) {
            // Final-usage window: the Deletion Response has not landed yet, but a
            // late Session Report for this SEID still belongs to the closing session.
            applyUsage(pd.imsi(), pd.apn(), new ChargingId(pd.chargingId()), reports);
            return true;
        }
        bySeid.remove(seid);
        return false;
    }

    /**
     * PFCP Session Report Request (TS 29.244 §7.5.5) at the PGW-C: charge the
     * Usage Reports and answer the Session Report Response (Cause 1, or 65 when
     * the SEID has no session). The answer goes to the reporting peer.
     *
     * @return true when the reports were applied to a known session
     */
    /** True when this PFCP SEID belongs to one of this node's Sxb sessions. */
    public boolean ownsSession(long seid) {
        return bySeid.containsKey(seid);
    }

    public boolean onSessionReport(PfcpMessage msg, InetSocketAddress peer) {        boolean applied = false;
        try {
            List<PfcpUsageReport> reports = PfcpCodec.decodeUsageReports(msg.payload());
            applied = reportUsage(msg.seid(), reports);
        } catch (RuntimeException e) {
            LOG.warn("PgwControl SESSION_REPORT_REQUEST seid={} failed: {}", msg.seid(), e.toString());
        }
        if (!applied) {
            LOG.warn("PgwControl SESSION_REPORT_REQUEST unknown seid={} seq={}",
                    msg.seid(), msg.sequence());
        }
        int cause = applied ? PfcpIe.CAUSE_REQUEST_ACCEPTED : PFCP_CAUSE_SESSION_CONTEXT_NOT_FOUND;
        try {
            pfcp.sendCommand(new SendPfcpMessage(PfcpMessage.sessionReportResponse(msg.seid(), msg.sequence(),
                    List.of(PfcpIes.cause(cause))), peer));
        } catch (RuntimeException e) {
            LOG.warn("PgwControl Session Report Response send failed seid={}: {}",
                    msg.seid(), e.toString());
        }
        return applied;
    }

    private void applyUsage(Imsi imsi, String apn, ChargingId charging, List<PfcpUsageReport> reports) {
        if (reports == null) {
            return;
        }
        for (PfcpUsageReport report : reports) {
            try {
                pcef.reportUsage(new UsageRecord(imsi, apn, charging,
                        report.uplinkVolume(), report.downlinkVolume()));
            } catch (RuntimeException e) {
                LOG.warn("PgwControl final usage report dropped charging={} urr={}: {}",
                        charging.value(), report.urrId(), e.toString());
            }
        }
    }

    private void notifyEstablishListeners(EstablishOutcome outcome) {
        for (Consumer<EstablishOutcome> listener : establishListeners) {
            try {
                listener.accept(outcome);
            } catch (RuntimeException e) {
                LOG.warn("PgwControl establish listener failed seid={}: {}", outcome.seid(), e.toString());
            }
        }
    }

    /**
     * PGW-C-initiated dedicated-bearer activation (TS 23.401 §5.4.1 step 2 / TS 29.274 §7.2.3):
     * allocate the dedicated bearer's S5-U PGW F-TEID and Charging Id, and send the S5/S8 Create
     * Bearer Request to the SGW-C. The SGW-C's Create Bearer Response completes it
     * ({@link #onCreateBearerResponse}) and programs the Sxb PDR/FAR pair.
     *
     * @return false when there is no GTP-C port, no PDN connection for [IMSI, LBI], or no S5-C peer
     */
    public boolean beginCreateBearer(Imsi imsi, int lbi, QosProfile qos, byte[] tft) {
        return beginCreateBearer(imsi, lbi, qos, tft, null);
    }

    /**
     * As {@link #beginCreateBearer(Imsi, int, QosProfile, byte[])}, with the PCC rule that
     * requested the bearer: its MBR/GBR fill the Bearer QoS (§8.15) and its gate/rates/flow
     * program the dedicated bearer's own QER and downlink SDF at the PGW-U.
     */
    public boolean beginCreateBearer(Imsi imsi, int lbi, QosProfile qos, byte[] tft, PccRule rule) {
        if (gtp == null) {
            LOG.warn("PgwControl beginCreateBearer without gtpv2c-ra — S5-C Create Bearer not sent");
            return false;
        }
        Optional<SessionCheckpoint> found =
                sessions.get(SessionCheckpoint.pgwId(new SessionKeys(imsi, new BearerId(lbi))));
        if (found.isEmpty()) {
            LOG.warn("PgwControl beginCreateBearer unknown PDN connection imsi={} lbi={}",
                    imsi.digits(), lbi);
            return false;
        }
        SessionCheckpoint cp = found.get();
        Fteid sgwS5c = cp.sgwS5c();
        if (sgwS5c == null) {
            LOG.warn("PgwControl beginCreateBearer no S5-C peer imsi={} lbi={}", imsi.digits(), lbi);
            return false;
        }
        Fteid pgwS5u = teids.allocate(localS5u, PgwBearerShapes.IF_S5U_PGW);
        long chargingId = chargingIds.getAndIncrement();
        int seq = nextS5cSequence();
        pendingCreateBearers.put(seq, new PendingCreateBearer(imsi, lbi, pgwS5u, chargingId,
                sgwS5c.teid(), rule));
        Gtpv2Message req = PgwBearerShapes.buildCreateBearerRequest(lbi, tft, pgwS5u,
                PgwBearerShapes.bearerQos(qos, rule), chargingId, sgwS5c.teid(), seq, (byte) 1);
        gtp.sendCommand(new SendGtpv2Message(req, new InetSocketAddress(sgwS5c.address(), 2123)));
        return true;
    }

    /**
     * S5 Create Bearer Response (TS 29.274 §7.2.4) from the SGW-C: read the assigned EBI and the
     * S5/8-U SGW F-TEID (Table 7.2.4-2) and program the dedicated bearer's Sxb PDR/FAR pair by a
     * Session Modification (TS 29.244 §7.5.4.17).
     *
     * @return true when this response completed one of our Create Bearer Requests
     */
    public boolean onCreateBearerResponse(Gtpv2Message rsp) {
        PendingCreateBearer p = pendingCreateBearers.remove(rsp.sequence());
        if (p == null) {
            return false;
        }
        List<Gtpv2Ie> bearer = PgwBearerShapes.firstBearer(rsp);
        int ebi = PgwBearerShapes.ebiOf(bearer);
        int cause = PgwBearerShapes.causeOf(bearer);
        if (ebi < 5 || ebi > 15 || cause != PgwBearerShapes.CAUSE_ACCEPTED) {
            teids.release(p.pgwS5u().teid());
            LOG.warn("PgwControl Create Bearer rejected ebi={} cause={}", ebi, cause);
            return true;
        }
        Fteid sgwS5u = PgwBearerShapes.s5uSgw(bearer);
        Optional<SessionCheckpoint> cp =
                sessions.get(SessionCheckpoint.pgwId(new SessionKeys(p.imsi(), new BearerId(p.lbi()))));
        if (sgwS5u == null || cp.isEmpty()) {
            teids.release(p.pgwS5u().teid());
            LOG.warn("PgwControl Create Bearer Response missing S5/8-U SGW F-TEID / session gone");
            return true;
        }
        long seid = cp.get().pfcpSeid();
        PendingDedicatedCreate d = new PendingDedicatedCreate(p.imsi(), p.pgwS5u(), sgwS5u, seid,
                ebi, p.chargingId(), p.rule() == null ? null : p.rule().name());
        pendingDedicatedCreates.put(seid, d);
        try {
            pfcp.sendCommand(new PfcpSessionModification(pgwu, seid,
                    SxbRules.createDedicated(ebi, pf(p.pgwS5u()), pf(sgwS5u), cp.get().ue().ipv4(),
                            SxbRules.ruleMbr(p.rule()), SxbRules.ruleGbr(p.rule()),
                            SxbRules.ruleGate(p.rule()), SxbRules.ruleFlow(p.rule()))));
        } catch (RuntimeException e) {
            pendingDedicatedCreates.remove(seid);
            LOG.warn("PgwControl Sxb dedicated create send failed seid={}: {}", seid, e.toString());
            completeDedicatedCreate(d, false);
            return true;
        }
        scheduleDedicatedCreateTimeout(seid);
        return true;
    }

    /**
     * PFCP Session Modification Response (TS 29.244 §7.5.4) at the PGW-C: complete a dedicated-bearer
     * create/delete Sxb modification (correlated on the CP SEID). Not a Modify Bearer (SGW-C Sxa)
     * completion.
     */
    public boolean onPfcpModificationResponse(PfcpMessage msg) {
        if (msg == null || msg.type() != PfcpMessageType.SESSION_MODIFICATION_RESPONSE) {
            return false;
        }
        PendingDedicatedCreate d = pendingDedicatedCreates.remove(msg.seid());
        if (d != null) {
            cancel(dedicatedCreateTimers.remove(msg.seid()));
            completeDedicatedCreate(d, pfcpAccepted(pfcpCause(msg)));
            return true;
        }
        PendingDeleteBearer db = pendingDedicatedDeletes.remove(msg.seid());
        if (db != null) {
            cancel(dedicatedDeleteTimers.remove(msg.seid()));
            completeDedicatedDelete(db, pfcpAccepted(pfcpCause(msg)));
            return true;
        }
        String gxSession = pendingGxQerUpdates.remove(msg.seid());
        if (gxSession != null) {
            cancel(gxQerTimers.remove(msg.seid()));
            int cause = pfcpCause(msg);
            if (!pfcpAccepted(cause)) {
                LOG.warn("PgwControl Sxb default-bearer QER update rejected seid={} session={} cause={}",
                        msg.seid(), gxSession, cause);
            }
            return true;
        }
        return false;
    }

    /** The Sxb modification for a dedicated-bearer create answered (or timed out). */
    private void completeDedicatedCreate(PendingDedicatedCreate d, boolean accepted) {
        if (accepted) {
            dedicated.put(dedicatedKey(d.imsi(), d.ebi()),
                    new DedicatedBearer(d.ebi(), d.pgwS5u(), d.sgwS5u(), d.chargingId(), d.ruleName()));
        } else {
            teids.release(d.pgwS5u().teid());
            LOG.warn("PgwControl Sxb dedicated create rejected — dedicated bearer not provisioned");
        }
    }

    /** Sxb dedicated-create modification response timer expired. */
    public void onDedicatedCreateTimeout(long seid) {
        dedicatedCreateTimers.remove(seid);
        PendingDedicatedCreate d = pendingDedicatedCreates.remove(seid);
        if (d == null) {
            return;
        }
        LOG.warn("PgwControl Sxb dedicated create timeout seid={} after {}ms", seid, pfcpTimeoutMs);
        completeDedicatedCreate(d, false);
    }

    /**
     * PGW-C-initiated dedicated-bearer deactivation (TS 23.401 §5.4.4.1 step 2 / TS 29.274
     * §7.2.9.2): send the S5/S8 Delete Bearer Request naming the dedicated EPS Bearer IDs. The
     * SGW-C's Delete Bearer Response completes it ({@link #onDeleteBearerResponse}) and removes the
     * Sxb PDR/FAR pair.
     */
    public boolean beginDeleteBearer(Imsi imsi, int lbi, List<Integer> ebis) {
        if (gtp == null || ebis == null || ebis.isEmpty()) {
            return false;
        }
        Optional<SessionCheckpoint> found =
                sessions.get(SessionCheckpoint.pgwId(new SessionKeys(imsi, new BearerId(lbi))));
        if (found.isEmpty()) {
            LOG.warn("PgwControl beginDeleteBearer unknown PDN connection imsi={} lbi={}",
                    imsi.digits(), lbi);
            return false;
        }
        Fteid sgwS5c = found.get().sgwS5c();
        if (sgwS5c == null) {
            return false;
        }
        int seq = nextS5cSequence();
        BearerKey key = new BearerKey(found.get().s5cTeid(), seq);
        pendingDeleteBearers.put(key, new PendingDeleteBearer(imsi, found.get().pfcpSeid(), ebis, sgwS5c.teid(), false));
        scheduleBearerDeleteTimeout(key);
        gtp.sendCommand(new SendGtpv2Message(
                PgwBearerShapes.buildDeleteBearerRequest(ebis, sgwS5c.teid(), seq, (byte) 1),
                new InetSocketAddress(sgwS5c.address(), 2123)));
        return true;
    }

    /**
     * Delete Bearer Command (TS 29.274 §7.2.17.1) at the PGW-C. The PDN connection is the one of the
     * header TEID (our S5-C TEID, §5.5.2). Every named Bearer Context EBI that is a usable dedicated
     * bearer is deleted by a Delete Bearer Request (§7.2.9.2, the "Request message as reply to a
     * Command" of §4.2.5); the others go into its Failed Bearer Contexts. When none is left the answer
     * is the Delete Bearer Failure Indication (§7.2.17.2 :2420-2424), and when the PDN connection
     * itself is unknown that answer carries TEID 0 and Cause "Context not found" (:2422).
     *
     * <p>The Sender F-TEID for Control Plane, when present, must match the last one received on this
     * interface (Table 7.2.17.1-1 :2389); otherwise the message is not handled.</p>
     *
     * @return false when the message is not a Delete Bearer Command
     */
    public boolean onDeleteBearerCommand(Gtpv2Message req) {
        if (req == null || req.type() != Gtpv2MessageType.DELETE_BEARER_COMMAND) {
            return false;
        }
        S5cPeer peer = s5cPeer(req.teid());
        List<Integer> named = PgwBearerShapes.bearerContextEbis(req);
        if (named.isEmpty()) {
            // Table 7.2.17.1-1: Bearer Contexts is M. §7.7.6: a Request with a missing mandatory IE
            // gets its error reply, which for a Command is the Failure Indication (§4.2.5 :309).
            LOG.warn("PgwControl Delete Bearer Command without Bearer Contexts teid=0x{} seq={}",
                    Integer.toHexString(req.teid()), req.sequence());
            sendFailureIndication(peer == null ? PgwBearerShapes.senderFteid(req) : peer.sgwS5c(),
                    req, peer == null || peer.sgwS5c() == null ? 0 : peer.sgwS5c().teid(),
                    PgwBearerShapes.CAUSE_MANDATORY_IE_MISSING, List.of());
            return true;
        }
        Fteid sender = PgwBearerShapes.senderFteid(req);
        if (peer != null && peer.sgwS5c() != null && sender != null
                && (sender.teid() != peer.sgwS5c().teid()
                        || !sender.address().equals(peer.sgwS5c().address()))) {
            LOG.warn("PgwControl Delete Bearer Command from a stale Sender F-TEID teid=0x{} (known 0x{})"
                            + " seq={}: not handled (Table 7.2.17.1-1)",
                    Integer.toHexString(sender.teid()), Integer.toHexString(peer.sgwS5c().teid()),
                    req.sequence());
            return true;
        }
        List<Integer> distinct = named.stream().distinct().toList();
        if (peer == null) {
            // No PDN connection for this TEID: every named bearer failed, TEID 0 + Context not found
            // (§5.5.2 unknown TEID-C; §7.2.17.2 :2422).
            List<PgwBearerShapes.BearerCause> failed = distinct.stream()
                    .map(ebi -> new PgwBearerShapes.BearerCause(ebi, PgwBearerShapes.CAUSE_CONTEXT_NOT_FOUND))
                    .toList();
            sendFailureIndication(PgwBearerShapes.senderFteid(req), req, 0,
                    PgwBearerShapes.CAUSE_CONTEXT_NOT_FOUND, failed);
            return true;
        }
        int lbi = peer.ebi();
        List<Integer> deletable = distinct.stream()
                .filter(ebi -> ebi >= 5 && ebi <= 15 && ebi != lbi)
                .toList();
        List<PgwBearerShapes.BearerCause> failed = distinct.stream()
                .filter(ebi -> !deletable.contains(ebi))
                .map(ebi -> new PgwBearerShapes.BearerCause(ebi, PgwBearerShapes.CAUSE_CONTEXT_NOT_FOUND))
                .toList();
        Fteid sgwS5c = peer.sgwS5c();
        if (deletable.isEmpty()) {
            sendFailureIndication(sgwS5c, req, sgwS5c == null ? 0 : sgwS5c.teid(),
                    PgwBearerShapes.CAUSE_CONTEXT_NOT_FOUND, failed);
            return true;
        }
        if (gtp == null || sgwS5c == null) {
            LOG.warn("PgwControl Delete Bearer Command cannot be answered: gtp peer unknown"
                    + " imsi={} lbi={}", peer.imsi().digits(), lbi);
            return true;
        }
        Optional<SessionCheckpoint> cp =
                sessions.get(SessionCheckpoint.pgwId(new SessionKeys(peer.imsi(), new BearerId(lbi))));
        if (cp.isEmpty()) {
            LOG.warn("PgwControl Delete Bearer Command: PDN connection vanished imsi={} lbi={}",
                    peer.imsi().digits(), lbi);
            sendFailureIndication(sgwS5c, req, sgwS5c.teid(),
                    PgwBearerShapes.CAUSE_CONTEXT_NOT_FOUND, failed);
            return true;
        }
        // §7.6 :3641: the Request triggered by a Command copies its sequence (MSB set). A
        // retransmission repeats the Command unchanged: keep the one pending procedure.
        // §7.6 :3638: the sequence is unique per peer endpoint only, so the key is
        // (our S5-C TEID of the PDN connection, sequence) - a second SGW-C's Command with the same
        // number is a different procedure and runs beside the first, not instead of it.
        int seq = req.sequence();
        BearerKey key = new BearerKey(req.teid(), seq);
        if (pendingDeleteBearers.containsKey(key)) {
            LOG.debug("PgwControl Delete Bearer Command retransmission teid=0x{} seq={}: pending procedure kept",
                    Integer.toHexString(req.teid()), seq);
            return true;
        }
        pendingDeleteBearers.put(key,
                new PendingDeleteBearer(peer.imsi(), cp.get().pfcpSeid(), deletable, sgwS5c.teid(), true));
        scheduleBearerDeleteTimeout(key);
        // TS 23.401 §5.4.4.2 step 4: tell the PCRF about the lost resources before the
        // Delete Bearer Request of step 5. Asynchronous: the CCR-U answer never holds this answer,
        // and no Gx fault may escape into the S5 procedure.
        try {
            notifyPcrfOfBearerLoss(peer, cp.get(), deletable, req);
        } catch (RuntimeException e) {
            gxUpdatesFailed.incrementAndGet();
            LOG.warn("PgwControl Gx bearer-loss notification failed imsi={} charging={}: {}",
                    peer.imsi().digits(), cp.get().chargingId(), e.toString());
        }
        gtp.sendCommand(new SendGtpv2Message(
                PgwBearerShapes.buildDeleteBearerRequest(deletable, failed, sgwS5c.teid(), seq,
                        req.recovery()),
                new InetSocketAddress(sgwS5c.address(), 2123)));
        return true;
    }

    /**
     * Send the Delete Bearer Failure Indication of §7.2.17.2 to the SGW-C ({@code to}). When the PDN
     * connection is unknown the peer comes from the Command's Sender F-TEID and the header TEID is 0;
     * a missing {@code to} is logged, never silently dropped.
     */
    private void sendFailureIndication(Fteid to, Gtpv2Message req, int headerTeid, int cause,
                                       List<PgwBearerShapes.BearerCause> failed) {
        if (gtp == null) {
            LOG.warn("PgwControl Delete Bearer Failure Indication not sent: gtpv2c-ra not wired");
            return;
        }
        if (to == null) {
            LOG.warn("PgwControl Delete Bearer Failure Indication not sent: no SGW-C F-TEID known"
                    + " teid=0x{} seq={}", Integer.toHexString(req.teid()), req.sequence());
            return;
        }
        gtp.sendCommand(new SendGtpv2Message(
                PgwBearerShapes.buildDeleteBearerFailureIndication(headerTeid, req.sequence(),
                        req.recovery(), cause, failed),
                new InetSocketAddress(to.address(), 2123)));
    }

    /**
     * Wire the Gx seam (the host binds it when the Diameter RA and the PGW-C procedure exist).
     * A supplier because the wire client is built after the SBBs (Diameter RA bootstrap).
     */
    public void setGxPort(Supplier<? extends GxPort> gx) {
        this.gxPort = gx;
    }

    private GxPort gx() {
        Supplier<? extends GxPort> supplier = gxPort;
        return supplier == null ? null : supplier.get();
    }

    /** Register the Gx IP-CAN session of a PDN connection before its CCR-I leaves (TS 29.212 §5.6.2). */
    public GxSession registerGxSession(String sessionId, Imsi imsi, String apn, String ueIpv4,
                                       long chargingId, int lbi) {
        return pcef.startGxSession(sessionId, imsi, apn, ueIpv4, chargingId, lbi);
    }

    /** Forget the Gx session of a PDN connection that was never established or is gone. */
    public boolean endGxSession(long chargingId) {
        return pcef.endGxSession(chargingId);
    }
    /** The Gx session of a PDN connection by its charging id (status view and tests). */
    public Optional<GxSession> gxSessionByChargingId(long chargingId) {
        return pcef.gxSessionByChargingId(chargingId);
    }

    /**
     * The CCR-I was answered: keep the PCRF's Event-Trigger subscription (§4.5.3), its installed
     * rule names and the default bearer QoS on the Gx session. The S5-C answer itself is still the
     * Sxb establishment's.
     *
     * @return true when the answer was a Gx answer of a known session
     */
    public boolean onGxInitialAnswer(String sessionId, String apn, DiameterAnswerEvent cca) {
        GxPort gx = gx();
        if (gx == null || sessionId == null || cca == null) {
            return false;
        }
        GxPolicy policy = gx.policy(apn, cca);
        if (policy == null) {
            return false;
        }
        pcef.gxInitialPolicy(sessionId, policy);
        return true;
    }

    /**
     * The PCEF-initiated IP-CAN Session Modification of a bearer loss (TS 23.401 §5.4.4.2 step 4,
     * TS 29.212 §4.5.6): build the CCR-U from the PCRF's subscription set and send it without
     * waiting. The S5/S8 Delete Bearer Request that follows never depends on its answer: a
     * missing Gx session, a down PCRF or a send failure is logged and counted, and a CCA-U that
     * never comes is a Tx timeout, not a fake success.
     */
    private void notifyPcrfOfBearerLoss(S5cPeer peer, SessionCheckpoint cp, List<Integer> ebis,
                                        Gtpv2Message command) {
        GxPort gx = gx();
        Optional<GxSession> found = pcef.gxSessionByChargingId(cp.chargingId());
        if (found.isEmpty()) {
            gxUpdatesRefused.incrementAndGet();
            LOG.warn("PgwControl Delete Bearer Command imsi={} charging={}: no Gx session on this node —"
                    + " CCR-U not sent (S5 procedure continues)", peer.imsi().digits(), cp.chargingId());
            return;
        }
        GxSession session = found.get();
        if (gx == null || !gx.canSend()) {
            pcef.gxFailed(session.sessionId(), "PCRF not reachable on bearer loss");
            gxUpdatesRefused.incrementAndGet();
            LOG.warn("PgwControl Delete Bearer Command imsi={} sid={}: PCRF not reachable — CCR-U not sent"
                    + " (S5 procedure continues)", peer.imsi().digits(), session.sessionId());
            return;
        }
        byte[] uli = firstIe(command, IE_USER_LOCATION_INFO);
        byte[] timeZone = firstIe(command, IE_UE_TIME_ZONE);
        List<byte[]> ranNasCauses = allIes(command, IE_RAN_NAS_CAUSE);
        List<String> affectedRules = ebis.stream()
                .map(ebi -> dedicated.get(dedicatedKey(peer.imsi(), ebi)))
                .filter(Objects::nonNull)
                .map(DedicatedBearer::ruleName)
                .filter(Objects::nonNull)
                .distinct().toList();
        List<Long> reported = reportedTriggers(session, uli, timeZone, ranNasCauses);
        GxUpdate update = new GxUpdate(peer.imsi(), peer.apn(), cp.ueIpv4(), cp.chargingId(),
                session.nextRequestNumber(), reported,
                uli != null && reported.stream().anyMatch(PgwControl::isLocationTrigger) ? uli : null,
                timeZone != null && (reported.contains(TRIGGER_UE_TIME_ZONE_CHANGE)
                        || reported.contains(TRIGGER_ACCESS_NETWORK_INFO_REPORT)) ? timeZone : null,
                ranNasCauses, affectedRules);
        ConcurrentLinkedQueue<PendingGxUpdate> queue =
                pendingGxUpdates.computeIfAbsent(session.sessionId(), id -> new ConcurrentLinkedQueue<>());
        PendingGxUpdate pending = new PendingGxUpdate(session.sessionId(), update.requestNumber(),
                peer.imsi(), peer.ebi(), peer.apn());
        queue.add(pending);
        Optional<String> sent;
        try {
            sent = gx.sendCcrUpdate(update);
        } catch (RuntimeException e) {
            LOG.warn("PgwControl CCR-U send threw sid={}: {}", session.sessionId(), e.toString());
            sent = Optional.empty();
        }
        if (sent.isEmpty()) {
            queue.remove(pending);
            if (queue.isEmpty()) {
                pendingGxUpdates.remove(session.sessionId(), queue);
            }
            pcef.gxFailed(session.sessionId(), "CCR-U could not be sent");
            gxUpdatesFailed.incrementAndGet();
            LOG.warn("PgwControl CCR-U send failed sid={}: S5 procedure continues",
                    session.sessionId());
            return;
        }
        gxUpdatesSent.incrementAndGet();
        LOG.info("PgwControl Gx CCR-U sent sid={} n={} triggers={} affected-rules={}",
                session.sessionId(), update.requestNumber(), update.reportedEventTriggers(),
                affectedRules);
    }

    /**
     * The access-network information to report, limited to what the PCRF subscribed to
     * (§4.5.6 :2640 "if requested by the PCRF"): location triggers for the ULI, the time-zone
     * trigger for 3GPP-MS-TimeZone and RESOURCE_RELEASE/ACCESS_NETWORK_INFO_REPORT for the
     * RAN/NAS cause.
     */
    static List<Long> reportedTriggers(GxSession session, byte[] uli, byte[] timeZone,
                                       List<byte[]> ranNasCauses) {
        List<Long> out = new java.util.ArrayList<>();
        if (uli != null) {
            for (long trigger : new long[] {TRIGGER_USER_LOCATION_CHANGE, TRIGGER_TAI_CHANGE,
                    TRIGGER_ECGI_CHANGE, TRIGGER_ENODEB_CHANGE, TRIGGER_ACCESS_NETWORK_INFO_REPORT}) {
                if (session.isSubscribed(trigger)) {
                    out.add(trigger);
                }
            }
        }
        if (timeZone != null) {
            for (long trigger : new long[] {TRIGGER_UE_TIME_ZONE_CHANGE, TRIGGER_ACCESS_NETWORK_INFO_REPORT}) {
                if (session.isSubscribed(trigger) && !out.contains(trigger)) {
                    out.add(trigger);
                }
            }
        }
        if (ranNasCauses != null && !ranNasCauses.isEmpty()) {
            for (long trigger : new long[] {TRIGGER_RESOURCE_RELEASE, TRIGGER_ACCESS_NETWORK_INFO_REPORT}) {
                if (session.isSubscribed(trigger) && !out.contains(trigger)) {
                    out.add(trigger);
                }
            }
        }
        return List.copyOf(out);
    }

    private static boolean isLocationTrigger(long trigger) {
        return trigger == TRIGGER_USER_LOCATION_CHANGE || trigger == TRIGGER_TAI_CHANGE
                || trigger == TRIGGER_ECGI_CHANGE || trigger == TRIGGER_ENODEB_CHANGE
                || trigger == TRIGGER_ACCESS_NETWORK_INFO_REPORT;
    }

    private static byte[] firstIe(Gtpv2Message msg, int type) {
        Gtpv2Ie ie = msg == null ? null : msg.first(type);
        return ie == null ? null : ie.value();
    }

    private static List<byte[]> allIes(Gtpv2Message msg, int type) {
        if (msg == null) {
            return List.of();
        }
        List<byte[]> out = new java.util.ArrayList<>();
        for (Gtpv2Ie ie : msg.ies()) {
            if (ie.type() == type) {
                out.add(ie.value());
            }
        }
        return List.copyOf(out);
    }

    /**
     * CCA-U for one of our CCR-U (TS 29.212 §5.6.3): a success re-authorises the remaining
     * policies from the decision it carries; a failure marks the Gx session failed and is logged,
     * never applied as if it were a decision.
     *
     * @return false when this is not a Gx CCA or no CCR-U is pending for it
     */
    public boolean onGxAnswer(DiameterAnswerEvent cca) {
        if (cca == null || cca.applicationId() != GX_APPLICATION_ID || cca.commandCode() != GX_CCR_CMD) {
            return false;
        }
        PendingGxUpdate pending = takePending(cca.sessionId(), requestNumberOf(cca));
        if (pending == null) {
            LOG.warn("PgwControl Gx CCA without a pending CCR-U sid={} rc={} (late, duplicate or unknown"
                    + " session)", cca.sessionId(), cca.resultCode());
            return false;
        }
        GxPort gx = gx();
        GxPolicy policy = gx == null ? null : gx.policy(pending.apn(), cca);
        if (policy == null) {
            pcef.gxFailed(pending.sessionId(), "unusable Gx CCA-U");
            gxUpdatesFailed.incrementAndGet();
            LOG.warn("PgwControl Gx CCA-U unusable sid={} rc={}: kept as failed, no PCC change",
                    pending.sessionId(), cca.resultCode());
            return true;
        }
        if (pcef.gxPolicy(pending.sessionId(), policy).isEmpty()) {
            gxUpdatesFailed.incrementAndGet();
            LOG.warn("PgwControl Gx CCA-U for an unregistered session sid={}", pending.sessionId());
            return true;
        }
        if (policy.accepted()) {
            LOG.info("PgwControl Gx CCA-U sid={} n={}: install={} remove={} triggers={}",
                    pending.sessionId(), policy.requestNumber(), policy.installRuleNames(),
                    policy.removeRuleNames(), policy.eventTriggers());
        } else {
            gxUpdatesFailed.incrementAndGet();
            LOG.warn("PgwControl Gx CCA-U refused sid={} rc={}: S5/S11 answer unaffected, no PCC"
                    + " re-authorisation", pending.sessionId(), policy.resultCode());
        }
        return true;
    }

    /**
     * The Tx timer expired for a CCR-U (no CCA-U): mark the Gx session failed with that reason.
     * The S5/S11 procedure already answered or will answer on its own GTP timer.
     *
     * @return false when the timeout is not a Gx CCR-U of this node
     */
    public boolean onGxTimeout(DiameterTimeoutEvent t) {
        if (t == null || t.applicationId() != GX_APPLICATION_ID || t.commandCode() != GX_CCR_CMD) {
            return false;
        }
        PendingGxUpdate pending = takePending(t.sessionId(), -1L);
        if (pending == null) {
            return false;
        }
        pcef.gxFailed(pending.sessionId(), "no CCA-U before the Diameter Tx timer");
        gxUpdatesTimedOut.incrementAndGet();
        LOG.warn("PgwControl Gx CCR-U timeout sid={} n={}: no CCA-U, Gx session marked failed",
                pending.sessionId(), pending.requestNumber());
        return true;
    }

    /** Remove the matching pending CCR-U (by request number when known, else the oldest). */
    private PendingGxUpdate takePending(String sessionId, long requestNumber) {
        ConcurrentLinkedQueue<PendingGxUpdate> queue = pendingGxUpdates.get(sessionId);
        if (queue == null) {
            return null;
        }
        PendingGxUpdate taken = null;
        if (requestNumber >= 0) {
            for (PendingGxUpdate p : queue) {
                if (p.requestNumber() == requestNumber && queue.remove(p)) {
                    taken = p;
                    break;
                }
            }
        }
        if (taken == null) {
            taken = queue.poll();
        }
        if (queue.isEmpty()) {
            pendingGxUpdates.remove(sessionId, queue);
        }
        return taken;
    }

    /** CC-Request-Number(415) of a CCA, or -1 when absent (§5.6.2). */
    static long requestNumberOf(DiameterAnswerEvent cca) {
        Map<Integer, String> flat = cca.avps();
        String value = flat == null ? null : flat.get(415);
        if (value != null && !value.isBlank()) {
            try {
                return Long.parseLong(value.trim());
            } catch (NumberFormatException ignored) {
                // fall through to the typed view
            }
        }
        List<DiameterAvp> typed = cca.avpsStructured();
        if (typed != null) {
            for (DiameterAvp a : typed) {
                if (a != null && a.code() == 415) {
                    return a.asUnsigned32();
                }
            }
        }
        return -1L;
    }

    /**
     * Bearer-plane application of a CCA-U or RAR: a PCC rule the PCRF removed from a remaining
     * dedicated bearer terminates that bearer (TS 29.212 §4.5.8), and a Session-Release-Cause
     * starts the IP-CAN session release (§4.5.9). Called for failed answers too, which change
     * nothing (the failure is already recorded by {@link PcefService}).
     */
    private void onGxPolicy(GxSession session, GxPolicy policy) {
        if (!policy.accepted()) {
            return;
        }
        for (String removed : policy.removeRuleNames()) {
            for (DedicatedBearer bearer : dedicatedBearers(session.imsi())) {
                if (!removed.equals(bearer.ruleName()) || isBearerDeleting(bearer.ebi())) {
                    continue;
                }
                if (!beginDeleteBearer(session.imsi(), session.defaultEbi(), List.of(bearer.ebi()))) {
                    LOG.warn("PgwControl removed PCC rule {} of EBI {} could not terminate its bearer"
                            + " imsi={}", removed, bearer.ebi(), session.imsi().digits());
                } else {
                    LOG.info("PgwControl PCC rule {} removed: S5 Delete Bearer Request for EBI {} sent",
                            removed, bearer.ebi());
                }
            }
        }
        if (policy.asksSessionRelease()) {
            DisconnectOutcome outcome = beginPdnDisconnect(session.imsi(), session.defaultEbi());
            if (!outcome.sent()) {
                LOG.warn("PgwControl Gx Session-Release-Cause {} for imsi={} not run: {}",
                        policy.sessionReleaseCause(), session.imsi().digits(), outcome.reason());
            } else {
                LOG.info("PgwControl Gx Session-Release-Cause {}: PDN disconnect seq={} sent",
                        policy.sessionReleaseCause(), outcome.sequence());
            }
        }
        applyDefaultBearerQos(session, policy);
    }

    /**
     * Re-authorise the default bearer's QER from the decision's Default-EPS-Bearer-QoS / APN-AMBR
     * (TS 29.212 §5.3.48, §5.3.15) with a PFCP Session Modification (TS 29.244 §7.5.4.5 Update QER).
     * Only when no dedicated-bearer modification is in flight for the same SEID (one pending
     * modification per SEID, as elsewhere in this class); a timeout or rejection is logged.
     */
    private void applyDefaultBearerQos(GxSession session, GxPolicy policy) {
        QosProfile qos = policy.defaultBearerQos();
        if (qos == null) {
            return;
        }
        Optional<SessionCheckpoint> cp = sessions.get(SessionCheckpoint.pgwId(
                new SessionKeys(session.imsi(), new BearerId(session.defaultEbi()))));
        if (cp.isEmpty()) {
            LOG.debug("Gx decision for {} has no PDN connection checkpoint: QER not updated",
                    session.sessionId());
            return;
        }
        long seid = cp.get().pfcpSeid();
        PfcpBitrate mbr = bitrate(qos.apnAmbrUlBps(), qos.apnAmbrDlBps());
        if (mbr == null) {
            return;
        }
        if (pendingDedicatedCreates.containsKey(seid) || pendingDedicatedDeletes.containsKey(seid)) {
            LOG.warn("Gx default-bearer QoS for seid={} not applied: a dedicated-bearer modification"
                    + " is in flight", seid);
            return;
        }
        if (pendingGxQerUpdates.putIfAbsent(seid, session.sessionId()) != null) {
            LOG.debug("Gx default-bearer QoS for seid={} already in flight", seid);
            return;
        }
        try {
            pfcp.sendCommand(new PfcpSessionModification(pgwu, seid,
                    List.of(PfcpIes.updateQer(SxbRules.QER, null, mbr, null))));
        } catch (RuntimeException e) {
            pendingGxQerUpdates.remove(seid);
            LOG.warn("PgwControl Sxb default-bearer QER update send failed seid={}: {}", seid, e.toString());
            return;
        }
        gxQerUpdates.incrementAndGet();
        gxQerTimers.put(seid, pfcpTimers.schedule(() -> onGxQerTimeout(seid),
                pfcpTimeoutMs, TimeUnit.MILLISECONDS));
    }

    private static PfcpBitrate bitrate(long ulBps, long dlBps) {
        if (ulBps <= 0 && dlBps <= 0) {
            return null;
        }
        return new PfcpBitrate(kbps(ulBps), kbps(dlBps));
    }

    private static long kbps(long bps) {
        return bps <= 0 ? 0 : bps / 1_000L + (bps % 1_000L == 0 ? 0 : 1);
    }

    /** Update-QER response timer expired: the QoS re-authorisation did not complete. */
    public void onGxQerTimeout(long seid) {
        gxQerTimers.remove(seid);
        String sessionId = pendingGxQerUpdates.remove(seid);
        if (sessionId != null) {
            LOG.warn("PgwControl Sxb default-bearer QER update timeout seid={} session={} after {}ms",
                    seid, sessionId, pfcpTimeoutMs);
        }
    }

    /** True while this EBI is already in a Delete Bearer or Sxb-removal procedure. */
    public boolean isBearerDeleting(int ebi) {
        for (PendingDeleteBearer p : pendingDeleteBearers.values()) {
            if (p.ebis().contains(ebi)) {
                return true;
            }
        }
        for (PendingDeleteBearer p : pendingDedicatedDeletes.values()) {
            if (p.ebis().contains(ebi)) {
                return true;
            }
        }
        return false;
    }

    public int pendingGxUpdateCount() {
        return pendingGxUpdates.values().stream().mapToInt(ConcurrentLinkedQueue::size).sum();
    }

    /** Counters of the CCR-U path: sent / refused / failed / timed out (never a silent success). */
    public record GxUpdateCounters(long sent, long refused, long failed, long timedOut) {}

    public GxUpdateCounters gxUpdateCounters() {
        return new GxUpdateCounters(gxUpdatesSent.get(), gxUpdatesRefused.get(),
                gxUpdatesFailed.get(), gxUpdatesTimedOut.get());
    }

    /** Default-bearer QER re-authorisations sent from Gx decisions. */
    public long gxQerUpdateCount() {
        return gxQerUpdates.get();
    }


    /**
     * Operator-requested disconnect of one PDN connection: the PGW-initiated bearer deactivation of
     * TS 23.401 §5.4.4.1 step 2, a Delete Bearer Request naming the LBI (Table 7.2.9.2-1 :1733).
     * The checkpoint is removed only when the SGW-C answers ({@link #onPdnDeleteBearerResponse}) or
     * the response timer gives up, so the session list never shows a half-deleted record.
     *
     * @return the sequence sent, or a refusal with the reason (no PGW-C context, no S5-C peer,
     *         already in progress, no GTP-C port)
     */
    public DisconnectOutcome beginPdnDisconnect(Imsi imsi, int lbi) {
        if (gtp == null) {
            return DisconnectOutcome.refused("gtpv2c-ra not wired on this node");
        }
        Optional<SessionCheckpoint> found =
                sessions.get(SessionCheckpoint.pgwId(new SessionKeys(imsi, new BearerId(lbi))));
        if (found.isEmpty()) {
            return DisconnectOutcome.refused("no PGW-C session for IMSI " + imsi.digits()
                    + " EBI " + lbi);
        }
        Fteid sgwS5c = found.get().sgwS5c();
        if (sgwS5c == null) {
            return DisconnectOutcome.refused("no S5-C peer recorded for IMSI " + imsi.digits()
                    + " EBI " + lbi);
        }
        if (isDisconnecting(imsi, lbi)) {
            return DisconnectOutcome.refused("a Delete Bearer procedure is already in progress");
        }
        int seq = nextS5cSequence();
        pendingPdnDisconnects.put(seq, new PendingPdnDisconnect(imsi, lbi, sgwS5c.teid()));
        schedulePdnDisconnectTimeout(seq);
        gtp.sendCommand(new SendGtpv2Message(
                PgwBearerShapes.buildPdnDisconnectRequest(lbi, sgwS5c.teid(), seq, (byte) 1),
                new InetSocketAddress(sgwS5c.address(), 2123)));
        return new DisconnectOutcome(true, seq, null);
    }

    /**
     * S5 Delete Bearer Response for an operator disconnect (Table 7.2.10.2-1): accepted (or "Context
     * not found", the MME/SGW having lost it) closes the PDN connection through the Sxb Session
     * Deletion of {@link #deleteSession}; any other Cause keeps the session and is logged.
     *
     * @return true when this response completed one of our disconnects
     */
    public boolean onPdnDeleteBearerResponse(Gtpv2Message rsp) {
        PendingPdnDisconnect p = pendingPdnDisconnects.remove(rsp.sequence());
        if (p == null) {
            return false;
        }
        cancel(pdnDisconnectTimers.remove(rsp.sequence()));
        int cause = PgwBearerShapes.topCause(rsp);
        if (cause == PgwBearerShapes.CAUSE_ACCEPTED
                || cause == PgwBearerShapes.CAUSE_CONTEXT_NOT_FOUND) {
            deleteSession(p.imsi(), p.lbi());
        } else {
            LOG.warn("PgwControl PDN disconnect rejected imsi={} lbi={} cause={} seq={} — session kept",
                    p.imsi().digits(), p.lbi(), cause, rsp.sequence());
        }
        return true;
    }

    /** Delete Bearer Response timer expired: keep the session (no half-deleted record) and log. */
    public void onPdnDisconnectTimeout(int sequence) {
        pdnDisconnectTimers.remove(sequence);
        PendingPdnDisconnect p = pendingPdnDisconnects.remove(sequence);
        if (p == null) {
            return;
        }
        LOG.warn("PgwControl PDN disconnect timeout imsi={} lbi={} seq={} after {}ms; session kept",
                p.imsi().digits(), p.lbi(), sequence, pfcpTimeoutMs);
    }

    /** Delete Bearer Response timer expired for a dedicated-bearer delete: log and drop the pending. */
    private void onBearerDeleteTimeout(BearerKey key) {
        bearerDeleteTimers.remove(key);
        PendingDeleteBearer p = pendingDeleteBearers.remove(key);
        if (p != null) {
            LOG.warn("PgwControl Delete Bearer timeout imsi={} ebis={} teid=0x{} seq={} after {}ms",
                    p.imsi().digits(), p.ebis(), Integer.toHexString(key.localTeid()),
                    key.sequence(), pfcpTimeoutMs);
        }
    }

    private void scheduleBearerDeleteTimeout(BearerKey key) {
        // §7.6: one procedure per (peer endpoint, sequence) - a re-arm (retransmission) never
        // leaves the old timer running, or its expiry would remove the live pending entry of the
        // new one.
        cancel(bearerDeleteTimers.remove(key));
        bearerDeleteTimers.put(key, pfcpTimers.schedule(
                () -> onBearerDeleteTimeout(key), pfcpTimeoutMs, TimeUnit.MILLISECONDS));
    }

    private void schedulePdnDisconnectTimeout(int sequence) {
        pdnDisconnectTimers.put(sequence, pfcpTimers.schedule(
                () -> onPdnDisconnectTimeout(sequence), pfcpTimeoutMs, TimeUnit.MILLISECONDS));
    }

    /** True while an operator disconnect of this PDN connection awaits its Delete Bearer Response. */
    public boolean isDisconnecting(Imsi imsi, int lbi) {
        for (PendingPdnDisconnect p : pendingPdnDisconnects.values()) {
            if (p.imsi().equals(imsi) && p.lbi() == lbi) {
                return true;
            }
        }
        return false;
    }

    /** PDN disconnects awaiting their Delete Bearer Response. */
    public int pendingPdnDisconnectCount() {
        return pendingPdnDisconnects.size();
    }

    /** True while the Sxb deletion of this PDN connection (final usage awaited) is in flight. */
    public boolean isReleasing(long seid) {
        return pendingDeletions.containsKey(seid);
    }

    /** The node-local dedicated bearers of one IMSI, by EBI (admin session view). */
    public List<DedicatedBearer> dedicatedBearers(Imsi imsi) {
        List<DedicatedBearer> out = new java.util.ArrayList<>();
        for (Map.Entry<String, DedicatedBearer> e : dedicated.entrySet()) {
            if (e.getKey().startsWith(imsi.digits() + '|')) {
                out.add(e.getValue());
            }
        }
        out.sort(java.util.Comparator.comparingInt(DedicatedBearer::ebi));
        return List.copyOf(out);
    }

    /** S5 Delete Bearer Response (TS 29.274 §7.2.10.2): remove the Sxb PDR/FAR pair by modification. */
    public boolean onDeleteBearerResponse(Gtpv2Message rsp) {
        // §4.2 :390-391: a triggered message's header TEID is the one the receiving entity
        // provided, i.e. ours for this PDN connection (§5.5.2 :409-410 only for TEID 0 rejections) -
        // with the sequence (unique per peer endpoint, §7.6 :3638) it names the one procedure.
        BearerKey key = new BearerKey(rsp.teid(), rsp.sequence());
        PendingDeleteBearer p = pendingDeleteBearers.remove(key);
        if (p == null) {
            return false;
        }
        cancel(bearerDeleteTimers.remove(key));
        if (p.fromCommand()) {
            // Table 7.2.10.2-2: the MME answers one Bearer Context per requested EBI with its
            // Cause; only the accepted ones lose their Sxb rules. A rejected bearer stays.
            List<PgwBearerShapes.BearerCause> causes = PgwBearerShapes.bearerCauses(rsp);
            if (!causes.isEmpty()) {
                List<Integer> accepted = new java.util.ArrayList<>();
                List<PgwBearerShapes.BearerCause> rejected = new java.util.ArrayList<>();
                for (PgwBearerShapes.BearerCause c : causes) {
                    if (c.cause() == PgwBearerShapes.CAUSE_ACCEPTED && p.ebis().contains(c.ebi())) {
                        accepted.add(c.ebi());
                    } else if (p.ebis().contains(c.ebi())) {
                        rejected.add(c);
                    }
                }
                if (!rejected.isEmpty()) {
                    LOG.warn("PgwControl Delete Bearer partially rejected imsi={} rejected={}",
                            p.imsi().digits(), rejected);
                }
                p = new PendingDeleteBearer(p.imsi(), p.seid(), accepted, p.sgwS5cTeid(), true);
            }
        }
        if (p.ebis().isEmpty()) {
            LOG.warn("PgwControl Delete Bearer: the MME accepted no bearer imsi={} seq={}",
                    p.imsi().digits(), rsp.sequence());
            return true;
        }
        pendingDedicatedDeletes.put(p.seid(), p);
        try {
            pfcp.sendCommand(new PfcpSessionModification(pgwu, p.seid(),
                    SxbRules.removeDedicated(p.ebis())));
        } catch (RuntimeException e) {
            pendingDedicatedDeletes.remove(p.seid());
            LOG.warn("PgwControl Sxb dedicated delete send failed seid={}: {}", p.seid(), e.toString());
            completeDedicatedDelete(p, false);
            return true;
        }
        scheduleDedicatedDeleteTimeout(p.seid());
        return true;
    }

    /** The Sxb removal for a dedicated-bearer delete answered (or timed out). */
    private void completeDedicatedDelete(PendingDeleteBearer p, boolean accepted) {
        for (int ebi : p.ebis()) {
            DedicatedBearer removed = dedicated.remove(dedicatedKey(p.imsi(), ebi));
            if (removed != null) {
                teids.release(removed.pgwS5u().teid());
            }
        }
        if (!accepted) {
            LOG.warn("PgwControl Sxb dedicated delete rejected — Sxb PDR/FAR not removed");
        }
    }

    /** Sxb dedicated-delete modification response timer expired. */
    public void onDedicatedDeleteTimeout(long seid) {
        dedicatedDeleteTimers.remove(seid);
        PendingDeleteBearer p = pendingDedicatedDeletes.remove(seid);
        if (p == null) {
            return;
        }
        LOG.warn("PgwControl Sxb dedicated delete timeout seid={} after {}ms", seid, pfcpTimeoutMs);
        completeDedicatedDelete(p, false);
    }

    /** The node-local dedicated-bearer record of one EBI on a PDN connection, or null. */
    public DedicatedBearer dedicated(Imsi imsi, int ebi) {
        return dedicated.get(dedicatedKey(imsi, ebi));
    }

    public int pendingCreateBearerCount() {
        return pendingCreateBearers.size() + pendingDedicatedCreates.size();
    }

    private static String dedicatedKey(Imsi imsi, int ebi) {
        return imsi.digits() + '|' + ebi;
    }

    private int nextS5cSequence() {
        return s5cSequence.getAndIncrement() & 0x7f_ffff;
    }

    private void scheduleDedicatedCreateTimeout(long seid) {
        ScheduledFuture<?> f = pfcpTimers.schedule(() -> onDedicatedCreateTimeout(seid),
                pfcpTimeoutMs, TimeUnit.MILLISECONDS);
        dedicatedCreateTimers.put(seid, f);
    }

    private void scheduleDedicatedDeleteTimeout(long seid) {
        ScheduledFuture<?> f = pfcpTimers.schedule(() -> onDedicatedDeleteTimeout(seid),
                pfcpTimeoutMs, TimeUnit.MILLISECONDS);
        dedicatedDeleteTimers.put(seid, f);
    }

    private void scheduleEstablishTimeout(long seid) {
        ScheduledFuture<?> f = pfcpTimers.schedule(() -> onEstablishmentTimeout(seid),
                pfcpTimeoutMs, TimeUnit.MILLISECONDS);
        establishTimers.put(seid, f);
    }

    private void scheduleDeletionTimeout(long seid) {
        ScheduledFuture<?> f = pfcpTimers.schedule(() -> onDeletionTimeout(seid),
                pfcpTimeoutMs, TimeUnit.MILLISECONDS);
        deletionTimers.put(seid, f);
    }

    private static void cancel(ScheduledFuture<?> f) {
        if (f != null) {
            f.cancel(false);
        }
    }

    /**
     * TS 29.244 Table 8.2.1-1: values 1 to 63 in a response are acceptances (1 accepted, 2 more usage
     * reports to send, 3-63 to be treated as 1, NOTE 1); 64 and above are rejections.
     */
    public static boolean pfcpAccepted(int cause) {
        return cause >= 1 && cause <= 63;
    }

    /** TS 29.244 §8.2.1 Cause IE of a response, or -1 when absent. */
    public static int pfcpCause(PfcpMessage msg) {
        PfcpIe cause = msg.first(PfcpIe.CAUSE);
        return cause == null || cause.value().length == 0 ? -1 : cause.value()[0] & 0xff;
    }

    private static PfcpFteid pf(Fteid f) {
        return new PfcpFteid(f.teid(), f.address(), f.interfaceType());
    }
}
