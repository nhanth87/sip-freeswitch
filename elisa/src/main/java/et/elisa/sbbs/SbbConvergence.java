package et.elisa.sbbs;

import com.microjainslee.core.ies.InitialEventSelectResult;
import com.microjainslee.ra.sipservlet.events.SipEvent;

/**
 * Convergence keys and IES result shapes shared by the Elisa SBBs.
 *
 * <p>{@code InitialEventSelectorDispatcher} keeps <b>one</b> convergence index for the whole
 * container ({@code convergenceIndex}, refs/IES/InitialEventSelectorDispatcher.java:95), so a key
 * must name its SBB: two SBBs keyed by the same bare Call-ID would route to each other's
 * entities. Every key therefore starts with the SBB simple name.
 *
 * <p>The semantics are the ones of the copied dispatcher (refs/IES/InitialEventSelectorDispatcher.java):
 * a matching live entity wins, {@code initial=true} allocates one when there is none,
 * {@code initial=false} without an entity is dropped (§7.5.5, lines 196-210).
 */
public final class SbbConvergence {

    /** Key kind: a SIP dialog/transaction identity (Call-ID). */
    public static final String SIP = "sip";
    /** Key kind: a registration identity (address-of-record). */
    public static final String REGISTRATION = "registration";
    /** Key kind: a Diameter session id. */
    public static final String DIAMETER = "diameter";
    /** Key kind: one FreeSWITCH channel (its Unique-ID). */
    public static final String FS_CHANNEL = "fs-channel";
    /** Key kind: one FreeSWITCH node. */
    public static final String FS_NODE = "fs-node";

    private SbbConvergence() {
    }

    /** {@code SbbName:kind:identity} - the identity is trimmed, never invented. */
    public static String key(String sbbName, String kind, String identity) {
        return sbbName + ":" + kind + ":" + (identity == null ? "" : identity.trim());
    }

    /** Converged event that may allocate the entity. */
    public static InitialEventSelectResult initial(String key) {
        return InitialEventSelectResult.forSession(key, true);
    }

    /** Converged event that must find an existing entity. */
    public static InitialEventSelectResult continuing(String key) {
        return InitialEventSelectResult.forSession(key, false);
    }

    /** No convergence and not initial: the dispatcher drops the event (§7.5.5). */
    public static InitialEventSelectResult drop() {
        return InitialEventSelectResult.builder().initialEvent(false).build();
    }

    /** Call-ID of a SIP event, or {@code null} when the event is not a SIP event. */
    public static String callId(Object event) {
        return event instanceof SipEvent sip ? sip.callId() : null;
    }

    /** FreeSWITCH node identity of an ESL header map; {@code fs} when the RA sends none. */
    public static String fsNode(java.util.Map<String, String> headers) {
        String host = headers == null ? null : headers.get("FreeSWITCH-Hostname");
        return host == null || host.isBlank() ? "fs" : host.trim();
    }
}
