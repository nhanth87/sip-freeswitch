package et.epc.up.linux.app;

import com.microjainslee.core.MicroSleeContainer;
import com.microjainslee.ra.pfcp.event.PfcpMessageEvent;
import et.epc.up.linux.UpfN4Service;
import et.epc.up.linux.sbbs.UpfPfcpSbb;
import java.util.ArrayList;
import java.util.List;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * micro-jainslee application bootstrap for the epc-upd user plane: one SBB type owns N4 rule
 * programming and drives the daemon through {@link UpfN4Service}. {@link #wired()} records what
 * was bound so tests can assert install without reaching into container internals.
 */
public final class UpfApp {

    public static final String PFCP_SBB_NAME = "UpfPfcpSbb";

    private static final Logger LOG = LogManager.getLogger(UpfApp.class);

    private final List<String> wired = new ArrayList<>();

    public UpfApp() {}

    public void install(MicroSleeContainer container, UpfN4Service n4) {
        // One session table / daemon link for all pooled entities: Modification / Deletion may
        // land on another entity than its Establishment.
        container.registerSbbType(UpfPfcpSbb.class, () -> new UpfPfcpSbb.$Concrete(n4));
        record("SbbType:" + PFCP_SBB_NAME);

        container.mapEventToSbb(PfcpMessageEvent.class, PFCP_SBB_NAME);
        record("EventMapping:PfcpMessageEvent->" + PFCP_SBB_NAME);

        LOG.info("UpfApp installed sbb={} event=PfcpMessageEvent", PFCP_SBB_NAME);
    }

    public List<String> wired() {
        return List.copyOf(wired);
    }

    private void record(String entry) {
        if (!wired.contains(entry)) {
            wired.add(entry);
        }
    }
}
