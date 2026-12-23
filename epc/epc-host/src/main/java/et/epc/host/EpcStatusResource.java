package et.epc.host;

import et.epc.api.link.PeerLink;
import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The one unauthenticated EPC path: it reveals only up/down state.
 *
 * <p>No node id, cluster, roles, peer hosts or configuration values are
 * exposed here - those live behind the admin key on {@code /epc/config}.
 * {@code live} is peer evidence only (CEA / GTP Echo / PFCP Association);
 * a listening socket is not UP. {@code ready} is false while a required
 * Diameter peer has not completed CER/CEA (docs/agents/p1-cold-start.md):
 * {@code status} stays {@code UP} (the node serves) but a caller that needs
 * the peer must read {@code ready}, not the HTTP code.</p>
 */
@Path("/epc")
public class EpcStatusResource {

    @Inject
    EpcRuntime runtime;

    @GET
    @Path("/status")
    @Produces(MediaType.APPLICATION_JSON)
    public Map<String, Object> status() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", "UP");
        Map<String, Object> links = new LinkedHashMap<>();
        LinkStatusBoard board = runtime == null ? null : runtime.board();
        if (board != null) {
            for (Map.Entry<String, PeerLink> e : board.snapshot().entrySet()) {
                Map<String, Object> link = new LinkedHashMap<>();
                link.put("live", e.getValue().live());
                links.put(e.getKey(), link);
            }
        }
        out.put("links", links);
        ReadinessGate gate = runtime == null || runtime.bootstrap() == null
                ? null : runtime.bootstrap().readiness();
        String waiting = gate == null ? null : gate.waitingOn();
        out.put("ready", waiting == null);
        if (waiting != null) {
            out.put("waiting", waiting);
        }
        return out;
    }
}
