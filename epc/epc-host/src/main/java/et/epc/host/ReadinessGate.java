package et.epc.host;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * Startup readiness of the links this node needs before it may be given traffic.
 *
 * <p>Evidence: {@code /epc/status} answered {@code "status":"UP"} and the compose
 * healthcheck was green while the Gx association was still at "peer TCP
 * connected (awaiting CER/CEA)"; the first CCR then timed out after 2000 ms
 * (docs/agents/p1-cold-start.md). {@code live()} is {@code isPeerReady()} (CEA
 * accepted) - a listening socket is not a peer.</p>
 *
 * <p>A node with nothing required is ready. No timer or retry lives here; the
 * existing health budget decides how long the caller waits.</p>
 */
public final class ReadinessGate {

    private static final Logger LOG = LogManager.getLogger(ReadinessGate.class);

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
    public synchronized List<String> requiredLinks() {
        return List.copyOf(required.keySet());
    }
}
