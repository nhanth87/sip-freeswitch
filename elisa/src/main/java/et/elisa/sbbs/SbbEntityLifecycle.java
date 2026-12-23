package et.elisa.sbbs;

import com.microjainslee.api.SbbContext;
import com.microjainslee.api.SbbLocalObject;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * Self-removal of an SBB entity when its protocol session is over.
 *
 * <p>JAIN SLEE 1.1 §6.3 removes an entity through its local object: the container runs
 * {@code sbbRemove}, unsets the context and publishes the removal on the entity removal bus,
 * where {@code VirtualThreadSbbEntityPool.IesCleanupAdapter} drops the convergence entry
 * (refs/VirtualThreadSbbEntityPool.java:753-775). This class is that call site for Elisa SBBs:
 * it keeps the {@link SbbContext} bound by the container and removes the entity at most once.
 *
 * <p>Removal is <b>not</b> a silent best effort: a missing context or a failed removal is logged
 * at WARN/ERROR, so a terminal event that could not free its entity is visible.
 */
public final class SbbEntityLifecycle {

    private static final Logger LOG = LogManager.getLogger(SbbEntityLifecycle.class);

    private volatile SbbContext context;
    private volatile boolean removed;

    /** Called from {@code setSbbContext} of the SBB. */
    public void bind(SbbContext ctx) {
        this.context = ctx;
        this.removed = false;
    }

    /** Called from {@code unsetSbbContext} of the SBB. */
    public void unbind() {
        this.context = null;
    }

    /** True once a removal was requested for the current entity. */
    public boolean isRemoved() {
        return removed;
    }

    /**
     * Remove the entity (idempotent). Returns {@code true} when the entity is removed or was
     * already removed.
     */
    public boolean remove() {
        if (removed) {
            return true;
        }
        SbbContext ctx = context;
        if (ctx == null) {
            LOG.warn("SBB entity removal requested before setSbbContext - entity not freed");
            return false;
        }
        try {
            SbbLocalObject local = ctx.getSbbLocalObject();
            if (local == null) {
                LOG.warn("SBB entity removal requested but the local object is null - entity not freed");
                return false;
            }
            if (!local.isRemoved()) {
                local.remove();
            }
            removed = true;
            return true;
        } catch (Exception e) {
            // Checked exceptions are part of SbbLocalObject.remove() (transaction/state);
            // a failed removal must be visible, never swallowed.
            LOG.error("SBB entity removal failed: {}", e.toString(), e);
            return false;
        }
    }
}
