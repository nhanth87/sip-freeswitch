package et.elisa.sbbs;

import com.microjainslee.core.MicroSleeContainer;
import com.microjainslee.core.VirtualThreadSbbEntityPool;
import com.microjainslee.core.ies.InitialEventSelectorDispatcher;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * Periodic SBB entity counts of one Elisa node, written as one log line.
 *
 * <p>Why a log line and not the admin page: the admin routes are another work package's files.
 * The soak tool samples this line from the node log instead of touching them.
 *
 * <p>Surfaces (refs/VirtualThreadSbbEntityPool.java, refs/SbbLifecycleManager.java):
 * {@code size()} = live SBB entities, {@code idleSlotCount()} = recycled entity slots,
 * {@code trackedCount()} = SBB objects in the lifecycle state machine,
 * {@code activeConvergenceCount()} = entries of the IES convergence index
 * (refs/IES/InitialEventSelectorDispatcher.java:397).
 *
 * <p>Line format (parsed by {@code tools/p1_stats.py}, keep it stable):
 * <pre>SBB_ENTITIES node=&lt;id&gt; entities=&lt;n&gt; idle_slots=&lt;n&gt; tracked=&lt;n&gt; convergence=&lt;n&gt;</pre>
 */
public final class SbbEntityCountReporter implements AutoCloseable {

    private static final Logger LOG = LogManager.getLogger(SbbEntityCountReporter.class);

    /** Prefix the soak tool greps for. */
    public static final String PREFIX = "SBB_ENTITIES";

    /** One sample; {@code -1} means the surface was not available. */
    public record Counts(String node, int entities, int idleSlots, int tracked, int convergence) {

        /** The exact log line (no timestamp: log4j adds it). */
        public String line() {
            return PREFIX + " node=" + node
                    + " entities=" + entities
                    + " idle_slots=" + idleSlots
                    + " tracked=" + tracked
                    + " convergence=" + convergence;
        }
    }

    private final MicroSleeContainer container;
    private final InitialEventSelectorDispatcher iesDispatcher;
    private final String nodeId;
    private final long intervalSeconds;
    private volatile ScheduledExecutorService scheduler;

    public SbbEntityCountReporter(MicroSleeContainer container,
                                  InitialEventSelectorDispatcher iesDispatcher,
                                  String nodeId, long intervalSeconds) {
        this.container = container;
        this.iesDispatcher = iesDispatcher;
        this.nodeId = nodeId == null || nodeId.isBlank() ? "elisa" : nodeId;
        this.intervalSeconds = intervalSeconds;
    }

    /** Read every surface once; a missing surface is {@code -1}, never a made-up zero. */
    public Counts sample() {
        int entities = -1;
        int idle = -1;
        int tracked = -1;
        if (container != null) {
            VirtualThreadSbbEntityPool pool = container.getSbbEntityPool();
            if (pool != null) {
                entities = pool.size();
                idle = pool.idleSlotCount();
            }
            if (container.getSbbLifecycleManager() != null) {
                tracked = container.getSbbLifecycleManager().trackedCount();
            }
        }
        int convergence = iesDispatcher == null ? -1 : iesDispatcher.activeConvergenceCount();
        return new Counts(nodeId, entities, idle, tracked, convergence);
    }

    /** Log one sample; never called on an SBB event thread. */
    public void logSample() {
        LOG.info("{}", sample().line());
    }

    /** Start the daemon sampler ({@code intervalSeconds <= 0} disables it). */
    public synchronized void start() {
        if (intervalSeconds <= 0 || scheduler != null) {
            return;
        }
        ScheduledExecutorService s = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "sbb-entity-counts");
            t.setDaemon(true);
            return t;
        });
        s.scheduleAtFixedRate(this::logSample, intervalSeconds, intervalSeconds, TimeUnit.SECONDS);
        scheduler = s;
        LOG.info("SBB entity count sampling every {} s", intervalSeconds);
    }

    @Override
    public synchronized void close() {
        ScheduledExecutorService s = scheduler;
        scheduler = null;
        if (s != null) {
            s.shutdownNow();
        }
    }
}
