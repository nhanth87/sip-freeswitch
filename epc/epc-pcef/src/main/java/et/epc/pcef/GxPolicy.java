package et.epc.pcef;

import et.epc.api.QosProfile;
import java.util.List;

/**
 * What the PCRF sent in a Gx CCA or RAR for one IP-CAN session (TS 29.212 §5.6.3 CCA, §5.6.4 RAR):
 * the Result-Code, the complete Event-Trigger subscription list (§4.5.3), the PCC rules to install
 * and to remove, the default bearer QoS and, for a CCA-U/RAR asking for it, the Session-Release-Cause
 * (§4.5.9).
 *
 * <p>Rule lists are names only: the bearer impact (which Sxb PDR/FAR pair belongs to a rule) is what
 * the PGW-C needs; the rule details for a new bearer are already carried by
 * {@link PolicyDecision} on the initial request.</p>
 */
public record GxPolicy(
        long resultCode,
        long requestType,
        long requestNumber,
        List<Long> eventTriggers,
        List<String> installRuleNames,
        List<String> removeRuleNames,
        QosProfile defaultBearerQos,
        Integer sessionReleaseCause) {

    /** TS 29.212 §5.5.2: DIAMETER_SUCCESS. */
    public static final long RESULT_SUCCESS = 2001L;

    public GxPolicy {
        eventTriggers = eventTriggers == null ? List.of() : List.copyOf(eventTriggers);
        installRuleNames = installRuleNames == null ? List.of() : List.copyOf(installRuleNames);
        removeRuleNames = removeRuleNames == null ? List.of() : List.copyOf(removeRuleNames);
    }

    public boolean accepted() {
        return resultCode == RESULT_SUCCESS;
    }

    public boolean asksSessionRelease() {
        return sessionReleaseCause != null;
    }

    /** A successful answer with no policy content (only the Result-Code). */
    public static GxPolicy success(long requestType, long requestNumber) {
        return new GxPolicy(RESULT_SUCCESS, requestType, requestNumber, List.of(), List.of(),
                List.of(), null, null);
    }

    @Override
    public String toString() {
        return "GxPolicy[rc=" + resultCode + ", type=" + requestType + ", n=" + requestNumber
                + ", triggers=" + eventTriggers + ", install=" + installRuleNames
                + ", remove=" + removeRuleNames + ", release=" + sessionReleaseCause + "]";
    }
}
