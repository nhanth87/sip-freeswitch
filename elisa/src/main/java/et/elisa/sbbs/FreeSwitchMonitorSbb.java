package et.elisa.sbbs;

import com.microjainslee.api.ActivityContextInterface;
import com.microjainslee.api.Sbb;
import com.microjainslee.api.SbbContext;
import com.microjainslee.api.SleeEvent;
import com.microjainslee.api.SleeEventHandler;
import com.microjainslee.api.annotations.InitialEventSelect;
import com.microjainslee.core.ies.InitialEventSelectCondition;
import com.microjainslee.core.ies.InitialEventSelectResult;
import com.microjainslee.ra.freeswitch.events.FsApiResponseEvent;
import com.microjainslee.ra.freeswitch.events.FsChannelEvent;
import com.microjainslee.ra.freeswitch.events.FsHeartbeatEvent;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/** Consumes freeswitch-ra ESL events (DEBUG only — no body dumps). */
public final class FreeSwitchMonitorSbb implements Sbb, SleeEventHandler {

    private static final Logger LOG = LogManager.getLogger(FreeSwitchMonitorSbb.class);

    /** Frees the per-channel entity after the channel is gone (§6.3). */
    private final SbbEntityLifecycle lifecycle = new SbbEntityLifecycle();

    @Override
    public void setSbbContext(SbbContext ctx) {
        lifecycle.bind(ctx);
    }

    @Override
    public void unsetSbbContext() {
        lifecycle.unbind();
    }

    /**
     * HEARTBEAT and API responses converge on one local FreeSWITCH node entity (the RA of a
     * node connects to its FreeSWITCH), channel events on the channel Unique-ID the event
     * carries. The node key is a singleton: it cannot grow.
     */
    @InitialEventSelect(name = "fs-monitor")
    public InitialEventSelectResult selectInitialEvent(InitialEventSelectCondition c) {
        String sbb = "FreeSwitchMonitorSbb";
        return switch (c.getEvent()) {
            case FsHeartbeatEvent e -> SbbConvergence.initial(
                    SbbConvergence.key(sbb, SbbConvergence.FS_NODE, "local"));
            case FsApiResponseEvent e -> SbbConvergence.continuing(
                    SbbConvergence.key(sbb, SbbConvergence.FS_NODE, "local"));
            case FsChannelEvent e -> SbbConvergence.initial(
                    SbbConvergence.key(sbb, SbbConvergence.FS_CHANNEL, e.uuid()));
            default -> SbbConvergence.drop();
        };
    }

    @Override
    public void sbbCreate() {
    }

    @Override
    public void sbbActivate() {
    }

    @Override
    public void sbbPassivate() {
    }

    @Override
    public void sbbRemove() {
    }

    @Override
    public void onEvent(SleeEvent event, ActivityContextInterface aci) {
        switch (event) {
            case FsHeartbeatEvent e ->
                    LOG.debug("[FS] HEARTBEAT uptime={}", e.headers().getOrDefault("Up-Time", "?"));
            case FsChannelEvent e ->
                    LOG.debug("[FS] {} uuid={}", e.eventName(), e.uuid());
            case FsApiResponseEvent e ->
                    LOG.debug("[FS] api requestId={} ok={} live={} len={}",
                            e.requestId(), e.ok(), e.live(),
                            e.body() == null ? 0 : e.body().length());
            default -> {
            }
        }
        if (event instanceof FsChannelEvent e && isChannelEnd(e)) {
            lifecycle.remove();
        }
    }

    /** CHANNEL_HANGUP / CHANNEL_DESTROY: the channel is finished. */
    static boolean isChannelEnd(FsChannelEvent e) {
        String name = e.eventName() == null ? "" : e.eventName();
        return name.contains("HANGUP") || name.contains("DESTROY");
    }
}
