package et.epc.pcrf;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/** Functional standalone store; unlike a null repository it preserves Rx state. */
public final class HeapPolicyRepository implements PolicyRepository {

    private final Map<String, List<PccRule>> rules = new ConcurrentHashMap<>();
    private final Map<String, IpCanSession> ipCanSessions = new ConcurrentHashMap<>();
    private final Map<String, RxAfSession> afSessions = new ConcurrentHashMap<>();
    private final Map<String, GxRarOperation> gxRars = new ConcurrentHashMap<>();
    private final Map<String, String> rxRars = new ConcurrentHashMap<>();

    @Override
    public List<PccRule> loadRules(String imsi, String apn) {
        return List.copyOf(rules.getOrDefault(apn, List.of()));
    }

    @Override
    public void upsertIpCanSession(String sessionId, String imsi, String apn,
                                   String ueIpv4, long chargingId, String decisionJson) {
        upsertIpCanSession(new IpCanSession(sessionId, imsi, apn, ueIpv4, chargingId,
                decisionJson, null, null, null, null));
    }

    @Override
    public void upsertIpCanSession(IpCanSession session) {
        ipCanSessions.merge(session.sessionId(), session, (old, incoming) -> new IpCanSession(
                incoming.sessionId(), incoming.imsi(), incoming.apn(), incoming.ueIpv4(),
                incoming.ueIpv6Prefix() != null ? incoming.ueIpv6Prefix() : old.ueIpv6Prefix(),
                incoming.chargingId() != 0 ? incoming.chargingId() : old.chargingId(),
                incoming.decisionJson(),
                incoming.originHost() != null ? incoming.originHost() : old.originHost(),
                incoming.originRealm() != null ? incoming.originRealm() : old.originRealm(),
                incoming.ipCanType() != null ? incoming.ipCanType() : old.ipCanType(),
                incoming.ratType() != null ? incoming.ratType() : old.ratType(),
                incoming.anChargingIdentifier() != null
                        ? incoming.anChargingIdentifier() : old.anChargingIdentifier()));
    }

    @Override
    public Optional<IpCanSession> findIpCanSessionByUeIpv4(String ueIpv4) {
        List<IpCanSession> matches = ipCanSessions.values().stream()
                .filter(s -> s.ueIpv4() != null && s.ueIpv4().equals(ueIpv4))
                .toList();
        return matches.size() == 1 ? Optional.of(matches.getFirst()) : Optional.empty();
    }

    @Override
    public Optional<IpCanSession> findIpCanSessionByUeIpv6(String ueIpv6) {
        List<IpCanSession> matches = ipCanSessions.values().stream()
                .filter(s -> s.ueIpv6Prefix() != null && Ipv6Prefix.contains(s.ueIpv6Prefix(), ueIpv6))
                .toList();
        return matches.size() == 1 ? Optional.of(matches.getFirst()) : Optional.empty();
    }

    @Override
    public Optional<IpCanSession> findIpCanSession(String sessionId) {
        return Optional.ofNullable(ipCanSessions.get(sessionId));
    }

    @Override
    public List<String> ipCanSessionIds(String imsi, String apn) {
        return ipCanSessions.values().stream()
                .filter(s -> s.imsi().equals(imsi) && s.apn().equals(apn))
                .map(IpCanSession::sessionId)
                .sorted()
                .toList();
    }

    @Override
    public synchronized void deleteIpCanSession(String sessionId) {
        ipCanSessions.remove(sessionId);
        gxRars.remove(sessionId);
        afSessions.values().stream().filter(s -> s.ipCanSessionId().equals(sessionId))
                .map(RxAfSession::afSessionId).forEach(rxRars::remove);
        afSessions.values().removeIf(s -> s.ipCanSessionId().equals(sessionId));
    }

    @Override
    public void upsertRule(String apn, PccRule rule) {
        List<PccRule> updated = new ArrayList<>(rules.getOrDefault(apn, List.of()));
        updated.removeIf(r -> r.name().equals(rule.name()));
        updated.add(rule);
        rules.put(apn, List.copyOf(updated));
    }

    @Override
    public List<String> imsisWithSessions(String apn) {
        return ipCanSessions.values().stream().filter(s -> s.apn().equals(apn))
                .map(IpCanSession::imsi).distinct().sorted().toList();
    }

    @Override
    public boolean supportsRxSessions() {
        return true;
    }

    @Override
    public Optional<RxAfSession> findAfSession(String afSessionId) {
        return Optional.ofNullable(afSessions.get(afSessionId));
    }

    @Override
    public void saveAfSession(RxAfSession session) {
        afSessions.put(session.afSessionId(), session);
    }

    @Override
    public synchronized boolean tryStartGxRar(GxRarOperation operation) {
        return gxRars.putIfAbsent(operation.ipCanSessionId(), operation) == null;
    }

    @Override
    public Optional<GxRarOperation> findGxRar(String ipCanSessionId) {
        return Optional.ofNullable(gxRars.get(ipCanSessionId));
    }

    @Override
    public synchronized boolean completeGxRar(GxRarOperation operation,
                                               RxAfSession.State outcome, long aaaResult) {
        if (!gxRars.remove(operation.ipCanSessionId(), operation)) {
            return false;
        }
        RxAfSession af = afSessions.get(operation.afSessionId());
        if (af == null || !operation.operationId().equals(af.operationId())) {
            throw new IllegalStateException("durable AF procedure disappeared during RAR completion");
        }
        afSessions.put(af.afSessionId(), af.withState(outcome, aaaResult));
        return true;
    }

    @Override
    public synchronized boolean completeRxRar(String afSessionId, String operationId) {
        if (!rxRars.remove(afSessionId, operationId)) {
            return false;
        }
        RxAfSession af = afSessions.get(afSessionId);
        if (af == null || !operationId.equals(af.operationId())) {
            throw new IllegalStateException("durable AF notification disappeared during RAA completion");
        }
        afSessions.put(afSessionId, af.withState(RxAfSession.State.FAILED,
                af.aaaResult() == null ? 0L : af.aaaResult()));
        return true;
    }

    @Override
    public synchronized boolean tryStartRxRar(String afSessionId, String operationId) {
        return rxRars.putIfAbsent(afSessionId, operationId) == null;
    }

    @Override
    public Optional<String> findRxRar(String afSessionId) {
        return Optional.ofNullable(rxRars.get(afSessionId));
    }

    @Override
    public Optional<RxAfSession> findNextGxRarCandidate(String ipCanSessionId) {
        return afSessions.values().stream()
                .filter(s -> s.ipCanSessionId().equals(ipCanSessionId))
                .filter(s -> s.state() == RxAfSession.State.PENDING_INSTALL
                        || s.state() == RxAfSession.State.PENDING_REMOVE)
                .min(Comparator.comparing(RxAfSession::afSessionId));
    }

    @Override
    public List<RxAfSession> afSessionsForIpCanSession(String ipCanSessionId) {
        return afSessions.values().stream()
                .filter(s -> s.ipCanSessionId().equals(ipCanSessionId))
                .filter(s -> s.state() != RxAfSession.State.TERMINATED)
                .sorted(Comparator.comparing(RxAfSession::afSessionId))
                .toList();
    }
}
