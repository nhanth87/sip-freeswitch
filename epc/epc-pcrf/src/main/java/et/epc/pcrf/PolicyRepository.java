package et.epc.pcrf;

import java.util.List;
import java.util.Optional;

/**
 * PCRF session/policy store. Production is {@link JdbcPolicyRepository}; the
 * standalone implementation is {@link HeapPolicyRepository}. Rx procedures use
 * this interface for every piece of state needed by a surviving PCRF instance.
 */
public interface PolicyRepository {

    List<PccRule> loadRules(String imsi, String apn);

    /** Legacy decision-only write retained for existing admin/test callers. */
    void upsertIpCanSession(String sessionId, String imsi, String apn,
                            String ueIpv4, long chargingId, String decisionJson);

    /** Full CCR snapshot including PCEF route and access information. */
    default void upsertIpCanSession(IpCanSession session) {
        upsertIpCanSession(session.sessionId(), session.imsi(), session.apn(),
                session.ueIpv4(), session.chargingId(), session.decisionJson());
    }

    /** Exactly one canonical IPv4 binding; ambiguous or absent bindings are empty. */
    default Optional<IpCanSession> findIpCanSessionByUeIpv4(String ueIpv4) {
        return Optional.empty();
    }

    /** Exactly one IP-CAN prefix containing the UE's full IPv6 address. */
    default Optional<IpCanSession> findIpCanSessionByUeIpv6(String ueIpv6) {
        return Optional.empty();
    }

    default Optional<IpCanSession> findIpCanSession(String sessionId) {
        return Optional.empty();
    }

    default List<String> ipCanSessionIds(String imsi, String apn) {
        return List.of();
    }

    default void deleteIpCanSession(String sessionId) {
    }

    default void upsertRule(String apn, PccRule rule) {
        throw new UnsupportedOperationException("read-only policy repository");
    }

    default List<String> imsisWithSessions(String apn) {
        return List.of();
    }

    /** False prevents the Rx path from pretending to work without a store. */
    default boolean supportsRxSessions() {
        return false;
    }

    default Optional<RxAfSession> findAfSession(String afSessionId) {
        return Optional.empty();
    }

    default void saveAfSession(RxAfSession session) {
        throw new UnsupportedOperationException("Rx session store is not wired");
    }

    /** Atomically claims the one RAR slot for the IP-CAN session. */
    default boolean tryStartGxRar(GxRarOperation operation) {
        return false;
    }

    default Optional<GxRarOperation> findGxRar(String ipCanSessionId) {
        return Optional.empty();
    }

    /**
     * Atomically consumes the matching RAR slot and records its AF outcome.
     * A false result means a duplicate/late answer or a newer procedure owns it.
     */
    default boolean completeGxRar(GxRarOperation operation, RxAfSession.State outcome,
                                  long aaaResult) {
        return false;
    }

    /** Atomically claims one outstanding Rx failure-notification RAR per AF session. */
    default boolean tryStartRxRar(String afSessionId, String operationId) {
        return false;
    }

    default Optional<String> findRxRar(String afSessionId) {
        return Optional.empty();
    }

    /** Atomically consumes the matching Rx RAA/timeout; duplicates return false. */
    default boolean completeRxRar(String afSessionId, String operationId) {
        return false;
    }

    /** Oldest queued install/removal for the same IP-CAN session. */
    default Optional<RxAfSession> findNextGxRarCandidate(String ipCanSessionId) {
        return Optional.empty();
    }

    /** AF sessions bound to one IP-CAN session; used for ASR on IP-CAN termination. */
    default List<RxAfSession> afSessionsForIpCanSession(String ipCanSessionId) {
        return List.of();
    }
}
