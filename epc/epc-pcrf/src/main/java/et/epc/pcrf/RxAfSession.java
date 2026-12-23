package et.epc.pcrf;

import java.util.List;
import java.util.Objects;

/** Repository-persisted Rx session, routes, dynamic rules and deferred AAA state. */
public record RxAfSession(
        String afSessionId,
        String ipCanSessionId,
        String ueIpv4,
        String ueIpv6Prefix,
        String afOriginHost,
        String afOriginRealm,
        String pcefOriginHost,
        String pcefOriginRealm,
        Long ipCanType,
        Long ratType,
        List<Long> specificActions,
        List<RxPccRule> rules,
        List<String> removeRuleNames,
        State state,
        String operationId,
        Long pendingHopByHopId,
        Long pendingEndToEndId,
        Long aaaResult) {

    public RxAfSession(String afSessionId, String ipCanSessionId, String ueIpv4,
                       String afOriginHost, String afOriginRealm,
                       String pcefOriginHost, String pcefOriginRealm,
                       Long ipCanType, Long ratType, List<Long> specificActions,
                       List<RxPccRule> rules, List<String> removeRuleNames, State state,
                       String operationId, Long pendingHopByHopId, Long pendingEndToEndId,
                       Long aaaResult) {
        this(afSessionId, ipCanSessionId, ueIpv4, null, afOriginHost, afOriginRealm,
                pcefOriginHost, pcefOriginRealm, ipCanType, ratType, specificActions,
                rules, removeRuleNames, state, operationId, pendingHopByHopId,
                pendingEndToEndId, aaaResult);
    }

    public enum State {
        PENDING_INSTALL,
        BOUND,
        PENDING_REMOVE,
        /** Failure RAR sent to the AF; the final AAA waits for its RAA or timeout. */
        PENDING_NOTIFICATION,
        FAILED,
        TERMINATED
    }

    public RxAfSession {
        Objects.requireNonNull(afSessionId);
        Objects.requireNonNull(ipCanSessionId);
        if (ueIpv4 == null && ueIpv6Prefix == null) {
            throw new IllegalArgumentException("AF session needs an IPv4 address or IPv6 prefix");
        }
        Objects.requireNonNull(state);
        specificActions = specificActions == null ? List.of() : List.copyOf(specificActions);
        rules = rules == null ? List.of() : List.copyOf(rules);
        removeRuleNames = removeRuleNames == null ? List.of() : List.copyOf(removeRuleNames);
    }

    public RxAfSession withProcedure(State nextState, String nextOperationId,
                                     List<RxPccRule> nextRules, List<String> nextRemovals,
                                     List<Long> nextActions, long hopByHop, long endToEnd) {
        return new RxAfSession(afSessionId, ipCanSessionId, ueIpv4,
                ueIpv6Prefix,
                afOriginHost, afOriginRealm, pcefOriginHost, pcefOriginRealm,
                ipCanType, ratType, nextActions, nextRules, nextRemovals,
                nextState, nextOperationId, hopByHop, endToEnd, null);
    }

    public RxAfSession withState(State nextState, long result) {
        return new RxAfSession(afSessionId, ipCanSessionId, ueIpv4,
                ueIpv6Prefix,
                afOriginHost, afOriginRealm, pcefOriginHost, pcefOriginRealm,
                ipCanType, ratType, specificActions, rules, removeRuleNames,
                nextState, operationId, pendingHopByHopId, pendingEndToEndId, result);
    }

    /** The AAA was already sent, so a later RAA completion must not send it again. */
    public RxAfSession withoutPendingAnswer() {
        return new RxAfSession(afSessionId, ipCanSessionId, ueIpv4,
                ueIpv6Prefix,
                afOriginHost, afOriginRealm, pcefOriginHost, pcefOriginRealm,
                ipCanType, ratType, specificActions, rules, removeRuleNames,
                state, operationId, null, null, aaaResult);
    }
}
