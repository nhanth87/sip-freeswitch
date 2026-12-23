package et.epc.up.linux;

import com.microjainslee.ra.pfcp.PfcpSessionState;
import java.net.InetSocketAddress;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * PFCP sessions of this UP function (TS 29.244 §7.5), keyed by the CP SEID: rule state plus the
 * control-plane peer the Establishment came from (Session Reports and Usage Reports go back to
 * that peer, never to a fixed configured address). A plain service shared by every
 * {@code UpfPfcpSbb} entity, because Modification / Deletion of a session can be delivered to a
 * different pooled entity than its Establishment.
 */
public final class UpfSessionTable {

    private final Map<Long, PfcpSessionState> states = new ConcurrentHashMap<>();
    private final Map<Long, InetSocketAddress> peers = new ConcurrentHashMap<>();

    public PfcpSessionState get(long seid) {
        return states.get(seid);
    }

    /** CP peer that established the session, or {@code null} when unknown. */
    public InetSocketAddress peer(long seid) {
        return peers.get(seid);
    }

    public void put(long seid, PfcpSessionState state, InetSocketAddress peer) {
        if (state == null) {
            throw new IllegalArgumentException("state is required");
        }
        states.put(seid, state);
        if (peer != null) {
            peers.put(seid, peer);
        }
    }

    public PfcpSessionState remove(long seid) {
        peers.remove(seid);
        return states.remove(seid);
    }

    /** Immutable copy of the installed sessions, for daemon replay. */
    public Map<Long, PfcpSessionState> snapshot() {
        return Map.copyOf(states);
    }

    public int size() {
        return states.size();
    }
}
