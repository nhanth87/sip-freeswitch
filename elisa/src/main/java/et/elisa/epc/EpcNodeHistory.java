package et.elisa.epc;

import jakarta.enterprise.context.ApplicationScoped;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Last successful answer per EPC node, for the topology page.
 *
 * <p>Only a timestamp is remembered, never a payload: a node that is down now
 * must not show an old value as current. The page prints the time as
 * "last answer" with a STALE marker when the current call failed.</p>
 */
@ApplicationScoped
public class EpcNodeHistory {

    private final Map<String, Instant> lastAnswer = new ConcurrentHashMap<>();

    public void recordAnswer(String node, Instant at) {
        if (node != null && !node.isBlank() && at != null) {
            lastAnswer.put(node, at);
        }
    }

    /** Last successful answer, or {@code null} when the node never answered. */
    public Instant lastAnswer(String node) {
        return node == null ? null : lastAnswer.get(node);
    }

    public void clear() {
        lastAnswer.clear();
    }
}
