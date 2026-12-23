package et.epc.up.linux;

import java.net.InetAddress;
import java.util.Objects;

/**
 * GTP-U Error Indication pushed by the daemon on a {@code WATCH} connection: the remote F-TEID
 * (TEID Data I + GTP-U Peer Address, TS 29.281 §7.3.1) that a peer reported as having no context.
 * The UP answers it with a PFCP Error Indication Report to the session's CP (TS 29.244 §5.10).
 */
public record UpdErrorIndication(long seid, int remoteTeid, InetAddress remoteAddress) {

    public UpdErrorIndication {
        Objects.requireNonNull(remoteAddress, "remoteAddress");
    }
}
