package et.epc.pcef;

import et.epc.api.Imsi;
import et.epc.api.QosProfile;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;

/**
 * The PCEF's in-flight state of one Gx IP-CAN session (TS 29.212 §5.6.2): the Session-Id, the
 * charging id it is derived from, the subscriber/APN it belongs to, the last CC-Request-Number,
 * the Event-Trigger subscription set the PCRF last provisioned (§4.5.3) and the PCC rule names
 * currently installed by the PCRF.
 *
 * <p>One instance per IP-CAN session; every mutation is synchronized and every read returns an
 * immutable copy, so an SBB event thread and a GCCR answer thread never see a torn list.</p>
 */
public final class GxSession {

    /** The Gx session state as the PCEF keeps it; a failed session stays visible, never silently open. */
    public enum State { OPEN, FAILED, RELEASED }

    /** TS 29.212 §5.3.7: NO_EVENT_TRIGGERS (14) removes every provisioned trigger. */
    public static final long NO_EVENT_TRIGGERS = 14L;

    private final String sessionId;
    private final long chargingId;
    private final Imsi imsi;
    private final String apn;
    private final String ueIpv4;
    private final int defaultEbi;
    private long requestNumber;
    private List<Long> eventTriggers = List.of();
    private List<String> installedRules = List.of();
    private QosProfile defaultBearerQos;
    private State state = State.OPEN;
    private String failure;

    public GxSession(String sessionId, Imsi imsi, String apn, String ueIpv4,
                     long chargingId, int defaultEbi) {
        this.sessionId = Objects.requireNonNull(sessionId);
        this.imsi = Objects.requireNonNull(imsi);
        this.apn = Objects.requireNonNull(apn);
        this.ueIpv4 = ueIpv4;
        this.chargingId = chargingId;
        this.defaultEbi = defaultEbi;
    }

    public String sessionId() {
        return sessionId;
    }

    public long chargingId() {
        return chargingId;
    }

    public Imsi imsi() {
        return imsi;
    }

    public String apn() {
        return apn;
    }

    public String ueIpv4() {
        return ueIpv4;
    }

    public int defaultEbi() {
        return defaultEbi;
    }

    /** Next CC-Request-Number (§5.6.2): INITIAL used 0, every UPDATE takes the next one. */
    public synchronized long nextRequestNumber() {
        return ++requestNumber;
    }

    public synchronized long requestNumber() {
        return requestNumber;
    }

    public synchronized List<Long> eventTriggers() {
        return eventTriggers;
    }

    /**
     * Replace the provisioned trigger set with the complete list of a CCA/RAR (§4.5.3: the PCRF
     * sends the new complete list; no Event-Trigger AVP keeps the previous set, NO_EVENT_TRIGGERS
     * clears it). An empty list is "not provided" and changes nothing.
     */
    public synchronized void subscribe(List<Long> triggers) {
        if (triggers == null || triggers.isEmpty()) {
            return;
        }
        if (triggers.contains(NO_EVENT_TRIGGERS)) {
            eventTriggers = List.of();
            return;
        }
        eventTriggers = List.copyOf(new LinkedHashSet<>(triggers));
    }

    public synchronized boolean isSubscribed(long trigger) {
        return eventTriggers.contains(trigger);
    }

    public synchronized List<String> installedRules() {
        return installedRules;
    }

    /** Apply a PCC rule operation: installs add, removals drop, duplicates collapse. */
    public synchronized void applyRules(List<String> install, List<String> remove) {
        LinkedHashSet<String> rules = new LinkedHashSet<>(installedRules);
        if (remove != null) {
            rules.removeAll(remove);
        }
        if (install != null) {
            rules.addAll(install);
        }
        installedRules = List.copyOf(rules);
    }

    public synchronized QosProfile defaultBearerQos() {
        return defaultBearerQos;
    }

    public synchronized void defaultBearerQos(QosProfile qos) {
        if (qos != null) {
            this.defaultBearerQos = qos;
        }
    }

    public synchronized State state() {
        return state;
    }

    public synchronized String failure() {
        return failure;
    }

    /** Record a refused/unanswered Gx procedure: the session stays visible as failed with its reason. */
    public synchronized void fail(String reason) {
        if (state == State.RELEASED) {
            return;
        }
        state = State.FAILED;
        failure = reason == null ? "unknown Gx failure" : reason;
    }

    /** A later accepted decision clears the FAILED marker (the counters keep the history). */
    public synchronized void recover() {
        if (state == State.FAILED) {
            state = State.OPEN;
            failure = null;
        }
    }

    public synchronized void release() {
        state = State.RELEASED;
    }

    @Override
    public String toString() {
        return "GxSession[" + sessionId + " charging=" + chargingId + " apn=" + apn
                + " ebi=" + defaultEbi + " state=" + state() + "]";
    }
}
