package et.elisa.bootstrap;

import jakarta.enterprise.context.ApplicationScoped;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * Startup readiness of the links this node needs before it may be called ready.
 *
 * <p>Evidence: a node answered {@code /q/health} (and logged "Elisa Ready") while
 * its Diameter association was still at "peer TCP connected (awaiting CER/CEA)";
 * the first Cx/Gx request then waited on a cold association
 * (docs/agents/p1-cold-start.md). {@code isPeerReady()} is the RA's CER/CEA
 * truth - a listening socket is not a peer.</p>
 *
 * <p>A node with nothing required is ready: a local HSS-lite setup has no remote
 * Diameter peer to wait for. No timer or retry lives here; the caller's existing
 * health budget decides how long it waits.</p>
 */
@ApplicationScoped
public class PeerReadiness {

    private static final Logger LOG = LogManager.getLogger(PeerReadiness.class);

    private final Map<String, Supplier<Boolean>> required = new LinkedHashMap<>();

    /** Require {@code ready} to be true before this node reports ready (idempotent per name). */
    public synchronized void require(String name, Supplier<Boolean> ready) {
        if (name == null || name.isBlank() || ready == null) {
            throw new IllegalArgumentException("a readiness requirement needs a name and a supplier");
        }
        required.put(name, ready);
    }

    /** First required link that is not ready, or {@code null} when everything is ready. */
    public synchronized String waitingOn() {
        for (Map.Entry<String, Supplier<Boolean>> e : required.entrySet()) {
            boolean up;
            try {
                up = Boolean.TRUE.equals(e.getValue().get());
            } catch (RuntimeException ex) {
                LOG.debug("readiness probe {} failed: {}", e.getKey(), ex.toString());
                up = false;
            }
            if (!up) {
                return e.getKey();
            }
        }
        return null;
    }

    public boolean ready() {
        return waitingOn() == null;
    }

    /** Names of the required links, in requirement order (diagnostics and tests). */
    public synchronized java.util.List<String> requiredLinks() {
        return java.util.List.copyOf(required.keySet());
    }
}
