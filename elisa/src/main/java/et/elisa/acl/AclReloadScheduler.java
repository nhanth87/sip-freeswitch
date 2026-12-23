package et.elisa.acl;

import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * TTL refresh of the SIP-ingress ACL snapshot (S12).
 *
 * <p>The three admin POSTs reload the node that served them; without this tick a
 * second node kept an old snapshot until restart. Runs on the scheduler worker
 * thread, never on an SBB event thread, and does nothing while the snapshot is
 * fresh.</p>
 */
@ApplicationScoped
public class AclReloadScheduler {

    private static final Logger LOG = LogManager.getLogger(AclReloadScheduler.class);

    @Inject SipIngressAclService acl;

    @Scheduled(every = "${sf.sip.acl.reload-seconds:2}s")
    void tick() {
        try {
            acl.reloadIfStale(System.currentTimeMillis());
        } catch (RuntimeException ex) {
            // Keep the old snapshot and the scheduler alive; the next tick retries.
            LOG.warn("[sip-acl] scheduled reload failed: {}", ex.toString());
        }
    }
}
