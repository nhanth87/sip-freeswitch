package et.epc.pcrf;

import et.epc.api.QosProfile;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/** PCRF policy core and the repository seam shared by Gx and Rx procedures. */
public final class PcrfService {

    public static final String MONITORING_KEY = "pilot-volume";

    /**
     * Event-Trigger subscription set provisioned to the PCEF in every CCA/RAR (TS 29.212 §4.5.3):
     * USER_LOCATION_CHANGE (13), UE_TIME_ZONE_CHANGE (25) and RESOURCE_RELEASE (53) - the PCRF
     * needs the user location, the UE time zone and the RAN/NAS release cause of a bearer loss
     * (TS 23.401 §5.4.4.2 step 4). Operator policy: {@link #withEventTriggers(Long...)} replaces it.
     */
    public static final List<Long> DEFAULT_EVENT_TRIGGERS = List.of(13L, 25L, 53L);

    private final PccCache cache;
    private final PolicyRepository repo;
    private volatile long usageMonitorThreshold = 1_000_000_000L;
    private volatile List<Long> eventTriggers = DEFAULT_EVENT_TRIGGERS;

    public PcrfService(PccCache cache) {
        this(cache, null);
    }

    public PcrfService(PccCache cache, PolicyRepository repo) {
        this.cache = Objects.requireNonNull(cache);
        this.repo = repo;
    }

    /** Standalone mode has a real heap store, including Rx session/RAR state. */
    public static PcrfService withHeapPolicy() {
        HeapPolicyRepository repo = new HeapPolicyRepository();
        return new PcrfService(new HeapPccCache(repo), repo);
    }

    /** Host wiring seam for a repository shared by more than one PCRF instance. */
    public static PcrfService withRepository(PolicyRepository repo) {
        Objects.requireNonNull(repo);
        return new PcrfService(new HeapPccCache(repo), repo);
    }

    public Optional<PolicyRepository> policyRepository() {
        return Optional.ofNullable(repo);
    }

    public PccDecision decide(String imsi, String apn) {
        Objects.requireNonNull(imsi);
        Objects.requireNonNull(apn);
        return new PccDecision(cache.rulesFor(imsi, apn),
                usageMonitorThreshold, defaultBearQos(apn));
    }

    public PcrfService withUsageMonitorThreshold(long thresholdBytes) {
        if (thresholdBytes < 0) {
            throw new IllegalArgumentException("threshold must be >= 0");
        }
        this.usageMonitorThreshold = thresholdBytes;
        return this;
    }

    public long usageMonitorThreshold() {
        return usageMonitorThreshold;
    }

    /** Replace the Event-Trigger set provisioned to the PCEF (an empty list provisions none). */
    public PcrfService withEventTriggers(Long... triggers) {
        List<Long> next = new java.util.ArrayList<>();
        if (triggers != null) {
            for (Long t : triggers) {
                if (t != null && !next.contains(t)) {
                    next.add(t);
                }
            }
        }
        this.eventTriggers = List.copyOf(next);
        return this;
    }

    /** The complete Event-Trigger set the PCRF provisions in CCA/RAR (§4.5.3). */
    public List<Long> eventTriggers() {
        return eventTriggers;
    }

    /** Legacy decision-only snapshot retained for existing callers. */
    public void persistDecision(String sessionId, String imsi, String apn,
                                String ueIpv4, long chargingId, PccDecision decision) {
        if (repo != null) {
            repo.upsertIpCanSession(sessionId, imsi, apn, ueIpv4, chargingId,
                    GxHandler.toDecisionJson(decision));
        }
    }

    /** Full CCR persistence used by the live Gx path (TS 29.212 §5.6.2). */
    public void persistDecision(GxHandler.GxCcr ccr, PccDecision decision) {
        if (repo == null) {
            throw new IllegalStateException("PCRF has no policy repository");
        }
        repo.upsertIpCanSession(new IpCanSession(ccr.sessionId(), ccr.imsi(), ccr.apn(),
                emptyToNull(ccr.framedIp()), emptyToNull(ccr.framedIpv6Prefix()),
                ccr.chargingId(), GxHandler.toDecisionJson(decision),
                emptyToNull(ccr.originHost()), emptyToNull(ccr.originRealm()),
                ccr.ipCanType(), ccr.ratType(), ccr.anChargingIdentifier()));
    }

    public Optional<IpCanSession> ipCanByIpv4(String ueIpv4) {
        return repo == null ? Optional.empty() : repo.findIpCanSessionByUeIpv4(ueIpv4);
    }

    public Optional<IpCanSession> ipCanByIpv6(String ueIpv6) {
        return repo == null ? Optional.empty() : repo.findIpCanSessionByUeIpv6(ueIpv6);
    }

    public Optional<IpCanSession> ipCanSession(String sessionId) {
        return repo == null ? Optional.empty() : repo.findIpCanSession(sessionId);
    }

    public boolean rxStoreAvailable() {
        return repo != null && repo.supportsRxSessions();
    }

    public Optional<RxAfSession> afSession(String afSessionId) {
        return repo == null ? Optional.empty() : repo.findAfSession(afSessionId);
    }

    public void saveAfSession(RxAfSession session) {
        requireRxStore();
        repo.saveAfSession(session);
    }

    public boolean tryStartGxRar(GxRarOperation operation) {
        requireRxStore();
        return repo.tryStartGxRar(operation);
    }

    public Optional<GxRarOperation> gxRar(String ipCanSessionId) {
        return repo == null ? Optional.empty() : repo.findGxRar(ipCanSessionId);
    }

    public boolean completeGxRar(GxRarOperation operation, RxAfSession.State outcome,
                                 long aaaResult) {
        requireRxStore();
        return repo.completeGxRar(operation, outcome, aaaResult);
    }

    public boolean completeRxRar(String afSessionId, String operationId) {
        requireRxStore();
        return repo.completeRxRar(afSessionId, operationId);
    }

    public boolean tryStartRxRar(String afSessionId, String operationId) {
        requireRxStore();
        return repo.tryStartRxRar(afSessionId, operationId);
    }

    public Optional<String> rxRar(String afSessionId) {
        return repo == null ? Optional.empty() : repo.findRxRar(afSessionId);
    }

    public Optional<RxAfSession> nextGxRarCandidate(String ipCanSessionId) {
        return repo == null ? Optional.empty() : repo.findNextGxRarCandidate(ipCanSessionId);
    }

    /** AF sessions that must be aborted when their IP-CAN session ends (TS 29.214 §4.4.6.1). */
    public List<RxAfSession> afSessionsForIpCan(String ipCanSessionId) {
        return repo == null ? List.of() : repo.afSessionsForIpCanSession(ipCanSessionId);
    }

    private void requireRxStore() {
        if (!rxStoreAvailable()) {
            throw new IllegalStateException("PCRF Rx repository is not wired");
        }
    }

    /** CCR-T: forget the IP-CAN session and dependent Rx procedures (TS 29.212 §4.5.7). */
    public void terminate(String sessionId) {
        if (repo != null && sessionId != null) {
            repo.deleteIpCanSession(sessionId);
        }
    }

    public List<String> activeGxSessionIds(String imsi, String apn) {
        Objects.requireNonNull(imsi);
        Objects.requireNonNull(apn);
        if (repo == null) {
            return List.of();
        }
        List<String> ids = repo.ipCanSessionIds(imsi, apn);
        return ids == null ? List.of() : List.copyOf(ids);
    }

    public List<String> updateRule(String apn, PccRule rule) {
        Objects.requireNonNull(apn);
        Objects.requireNonNull(rule);
        if (repo == null) {
            throw new IllegalStateException("no durable policy repository wired");
        }
        repo.upsertRule(apn, rule);
        return repo.imsisWithSessions(apn);
    }

    public PccDecision policyChanged(String imsi, String apn) {
        Objects.requireNonNull(imsi);
        Objects.requireNonNull(apn);
        cache.invalidate(imsi, apn);
        return decide(imsi, apn);
    }

    static QosProfile defaultBearQos(String apn) {
        if ("ims".equalsIgnoreCase(apn)) {
            long g = 1_000_000_000L;
            return new QosProfile(5, 1, true, false, g, g, g, g);
        }
        return QosProfile.pilotDefault();
    }

    public boolean isEmpty(String imsi, String apn) {
        return cache.rulesFor(imsi, apn).isEmpty();
    }

    private static String emptyToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }
}
