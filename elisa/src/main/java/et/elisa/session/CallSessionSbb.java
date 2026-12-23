package et.elisa.session;

import com.microjainslee.api.ActivityContextInterface;
import com.microjainslee.api.RaCommandPort;
import com.microjainslee.api.SbbContext;
import com.microjainslee.api.SleeEvent;
import com.microjainslee.api.SleeEventHandler;
import com.microjainslee.api.annotations.CmpField;
import com.microjainslee.api.annotations.InitialEventSelect;
import com.microjainslee.api.annotations.InjectRa;
import com.microjainslee.api.annotations.SbbAnnotation;
import com.microjainslee.core.CmpBackedSbb;
import com.microjainslee.core.ies.InitialEventSelectCondition;
import com.microjainslee.core.ies.InitialEventSelectResult;
import et.elisa.logging.SleeEventTrace;
import et.elisa.sbbs.SbbConvergence;
import et.elisa.sbbs.SbbEntityLifecycle;
import com.microjainslee.ra.freeswitch.command.FsBgapi;
import com.microjainslee.ra.freeswitch.events.FsApiResponseEvent;
import com.microjainslee.ra.freeswitch.events.FsChannelEvent;
import com.microjainslee.ra.freeswitch.events.FsHeartbeatEvent;
import java.lang.reflect.Method;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * ESL channel lifecycle → CallSession dual-write (no body dumps).
 * CMP fields hold the live FS↔SIP correlate so a recreated SBB entity can
 * continue CHANNEL_* / hangup handling after restore from ISPN/PG via
 * {@link CallSessionService}.
 */
@SbbAnnotation(name = "CallSessionSbb", vendor = "et.elisa", version = "1.0")
public abstract class CallSessionSbb extends CmpBackedSbb implements SleeEventHandler {

    private static final Logger LOG = LogManager.getLogger(CallSessionSbb.class);

    private final CallSessionService sessions;
    private final FsCallControl fsControl;
    private final String defaultFsNodeId;
    private final AtomicLong requestSeq = new AtomicLong();

    /** Frees the channel entity on CHANNEL_HANGUP/DESTROY (§6.3). */
    private final SbbEntityLifecycle lifecycle = new SbbEntityLifecycle();

    @InjectRa(name = "freeswitch-ra")
    private volatile RaCommandPort fsRa;

    public CallSessionSbb() {
        this(null, null, "fallback");
    }

    public CallSessionSbb(CallSessionService sessions, String fsNodeId) {
        this(sessions, null, fsNodeId);
    }

    public CallSessionSbb(CallSessionService sessions, FsCallControl fsControl, String fsNodeId) {
        this.sessions = sessions;
        this.fsControl = fsControl;
        this.defaultFsNodeId = fsNodeId == null ? "fallback" : fsNodeId;
    }

    /**
     * Local mirror of the CMP fields, used when the entity has no container store bound
     * (unit tests) and by the IES temporary instance, which is never a pooled entity.
     * The class is concrete because {@code InitialEventSelectorDispatcher} creates the
     * selector's temporary instance reflectively from the registered SBB class
     * (refs/IES/InitialEventSelectorDispatcher.java:409); an abstract registered class
     * would make every event of this type fail IES and be dropped.
     */
    @CmpField("fsUuid")
    public abstract String getFsUuid();

    @CmpField("fsUuid")
    public abstract void setFsUuid(String fsUuid);

    @CmpField("sipCallId")
    public abstract String getSipCallId();

    @CmpField("sipCallId")
    public abstract void setSipCallId(String sipCallId);

    @CmpField("msisdn")
    public abstract String getMsisdn();

    @CmpField("msisdn")
    public abstract void setMsisdn(String msisdn);

    @CmpField("fromUri")
    public abstract String getFromUri();

    @CmpField("fromUri")
    public abstract void setFromUri(String fromUri);

    @CmpField("toUri")
    public abstract String getToUri();

    @CmpField("toUri")
    public abstract void setToUri(String toUri);

    @CmpField("fsNodeId")
    public abstract String getFsNodeId();

    @CmpField("fsNodeId")
    public abstract void setFsNodeId(String fsNodeId);

    @CmpField("elisaNodeId")
    public abstract String getElisaNodeId();

    @CmpField("elisaNodeId")
    public abstract void setElisaNodeId(String elisaNodeId);

    @CmpField("dialogState")
    public abstract String getDialogState();

    @CmpField("dialogState")
    public abstract void setDialogState(String dialogState);

    @CmpField("direction")
    public abstract String getDirection();

    @CmpField("direction")
    public abstract void setDirection(String direction);

    @CmpField("startedAtEpochMs")
    public abstract Long getStartedAtEpochMs();

    @CmpField("startedAtEpochMs")
    public abstract void setStartedAtEpochMs(Long startedAtEpochMs);

    @CmpField("updatedAtEpochMs")
    public abstract Long getUpdatedAtEpochMs();

    @CmpField("updatedAtEpochMs")
    public abstract void setUpdatedAtEpochMs(Long updatedAtEpochMs);

    @Override public void sbbCreate() {}

    @Override
    public void setSbbContext(SbbContext ctx) {
        lifecycle.bind(ctx);
    }

    @Override
    public void unsetSbbContext() {
        lifecycle.unbind();
    }

    /**
     * One entity per FreeSWITCH channel (the Unique-ID is the CMP primary key of this SBB),
     * one per FreeSWITCH node for HEARTBEAT. A channel event may be the first one seen for a
     * channel after a restore, so it is initial; an ESL API response only continues the
     * channel that issued the command (a response with no channel entity has nothing to do).
     */
    @InitialEventSelect(name = "call-session")
    public InitialEventSelectResult selectInitialEvent(InitialEventSelectCondition c) {
        String sbb = "CallSessionSbb";
        return switch (c.getEvent()) {
            case FsChannelEvent e -> SbbConvergence.initial(
                    SbbConvergence.key(sbb, SbbConvergence.FS_CHANNEL, e.uuid()));
            case FsHeartbeatEvent e -> SbbConvergence.initial(
                    SbbConvergence.key(sbb, SbbConvergence.FS_NODE,
                            SbbConvergence.fsNode(e.headers())));
            case FsApiResponseEvent e -> {
                String uuid = FsCallControl.channelOfRequest(e.requestId());
                yield uuid == null ? SbbConvergence.drop()
                        : SbbConvergence.continuing(
                                SbbConvergence.key(sbb, SbbConvergence.FS_CHANNEL, uuid));
            }
            default -> SbbConvergence.drop();
        };
    }

    @Override
    public void sbbActivate() {
        String uuid = getFsUuid();
        if (uuid != null && !uuid.isBlank() && sessions != null) {
            sessions.findByFsUuid(uuid).ifPresent(this::applySession);
        }
    }

    @Override public void sbbPassivate() {}
    @Override public void sbbRemove() {}

    @Override
    public void onEvent(SleeEvent event, ActivityContextInterface aci) {
        SleeEventTrace.inSbb("CallSessionSbb", event);
        try {
            switch (event) {
                case FsChannelEvent e -> onChannel(e);
                case FsHeartbeatEvent e ->
                        LOG.debug("[FS] HEARTBEAT uptime={}", e.headers().getOrDefault("Up-Time", "?"));
                case FsApiResponseEvent e -> onApiResponse(e);
                default -> {}
            }
            SleeEventTrace.outSbb("CallSessionSbb", event, null);
        } catch (Throwable t) {
            LOG.error("[CallSessionSbb] onEvent failed: {}", t.toString(), t);
            SleeEventTrace.outSbb("CallSessionSbb", event, "error=" + t.getClass().getSimpleName());
        }
        if (event instanceof FsChannelEvent e && isChannelEnd(e)) {
            lifecycle.remove();
        }
    }

    /** CHANNEL_HANGUP / CHANNEL_DESTROY: this channel has no further events to serve. */
    static boolean isChannelEnd(FsChannelEvent e) {
        String name = e.eventName() == null ? "" : e.eventName();
        return name.contains("HANGUP") || name.contains("DESTROY");
    }

    void onChannel(FsChannelEvent e) {
        String name = e.eventName() == null ? "" : e.eventName();
        String uuid = e.uuid();
        Map<String, String> h = e.headers();
        String sipCallId = first(h,
                "variable_sip_call_id",
                "variable_sip_h_Call-ID",
                "variable_elisa_sip_call_id",
                "Caller-Unique-ID");
        if ("CHANNEL_PARK".equals(name)) {
            onPark(uuid, sipCallId, first(h,
                    "Caller-Destination-Number", "variable_destination_number", "variable_sip_to_user"), h);
            return;
        }
        if (name.contains("HANGUP") || name.contains("DESTROY")) {
            if (sessions != null) {
                ensureCmpFromStore(uuid);
            }
            // End of the call: the original dialog identifier record goes too. The event
            // normally carries the SIP Call-ID; after a recovery the CMP copy is the source.
            String endedCallId = sipCallId != null ? sipCallId : getSipCallId();
            if (fsControl != null && endedCallId != null) {
                fsControl.onHangup(endedCallId);
            }
            if (sessions == null) {
                return;
            }
            sessions.endByFsUuid(uuid, "HANGUP");
            setDialogState("HANGUP");
            setUpdatedAtEpochMs(System.currentTimeMillis());
            LOG.debug("[FS] {} uuid={}", name, uuid);
            return;
        }
        if (sessions == null) {
            return;
        }
        if (name.contains("CREATE") || name.contains("ANSWER") || name.contains("BRIDGE")
                || name.contains("PROGRESS")) {
            String caller = first(h,
                    "variable_sip_from_uri",
                    "Caller-Caller-ID-Number",
                    "Caller-Username",
                    "variable_sip_from_user",
                    "Caller-ANI");
            String callee = first(h,
                    "Caller-Destination-Number",
                    "Caller-Callee-ID-Number",
                    "variable_sip_to_user");
            String direction = first(h, "Call-Direction", "Caller-Direction");
            String state = name.contains("ANSWER") ? "ANSWERED"
                    : name.contains("BRIDGE") ? "BRIDGED"
                    : name.contains("PROGRESS") ? "PROGRESS" : "CREATED";
            var session = sessions.upsertFromFs(uuid, sipCallId, caller, callee, direction, state, defaultFsNodeId);
            if (session != null) {
                applySession(session);
            } else {
                setFsUuid(uuid);
                setSipCallId(sipCallId);
                setFromUri(caller);
                setToUri(callee);
                setDirection(direction);
                setDialogState(state);
                setFsNodeId(defaultFsNodeId);
                setUpdatedAtEpochMs(System.currentTimeMillis());
            }
            LOG.debug("[FS] {} uuid={} sip={}", name, uuid, sipCallId);
        }
    }

    /** The core, not FreeSWITCH, decides what a parked channel does (TS 24.229 §5.7.5.1). */
    void onPark(String uuid, String sipCallId, String destination, Map<String, String> headers) {
        FsCallControl control = fsControl;
        if (control == null) {
            LOG.debug("[FS] CHANNEL_PARK without call control uuid={}", uuid);
            return;
        }
        FsCallControl.Plan plan = control.plan(uuid, sipCallId, destination,
                headers == null ? Map.of() : headers);
        if (plan.error() != null) {
            LOG.error("[FS] CHANNEL_PARK rejected uuid={} reason={}", uuid, plan.error());
        }
        if (plan.uuid() == null) {
            return;
        }
        for (String command : plan.commands()) {
            sendBgapi(plan.uuid(), command);
        }
    }

    /** An ESL command of ours failed: log ERROR and end the call. */
    void onApiResponse(FsApiResponseEvent e) {
        String uuid = FsCallControl.channelOfRequest(e.requestId());
        if (uuid == null) {
            LOG.debug("[FS] api response requestId={} ok={} live={}", e.requestId(), e.ok(), e.live());
            return;
        }
        String body = e.body() == null ? "" : e.body();
        if (e.ok() && !body.startsWith("-ERR")) {
            LOG.debug("[FS] api ok requestId={}", e.requestId());
            return;
        }
        LOG.error("[FS] ESL command failed requestId={} ok={} live={} body={}",
                e.requestId(), e.ok(), e.live(), body);
        if ("uuid_kill".equals(FsCallControl.commandName(e.command()))) {
            // The kill itself failed (e.g. the channel is already gone): killing again
            // would loop forever, one failure response per kill. Kill once only.
            LOG.error("[FS] uuid_kill failed for uuid={}; not retrying", uuid);
            return;
        }
        sendBgapi(uuid, "uuid_kill " + uuid + " NORMAL_TEMPORARY_FAILURE");
    }

    private void sendBgapi(String uuid, String command) {
        RaCommandPort port = fsRa;
        if (port == null) {
            LOG.warn("[FS] freeswitch-ra not injected — dropped {}", FsCallControl.commandName(command));
            return;
        }
        port.sendCommand(new FsBgapi(
                FsCallControl.requestId(uuid, requestSeq.incrementAndGet()), command));
    }

    /**
     * Simulate entity death: clear CMP and reload from CallSessionService (ISPN→PG).
     * @return true when a live session was restored
     */
    public boolean recoverAfterFailure(String fsUuid) {
        clearLocalCmp();
        if (sessions == null || fsUuid == null) {
            return false;
        }
        return sessions.findByFsUuid(fsUuid).map(s -> {
            applySession(s);
            return true;
        }).orElse(false);
    }

    private void ensureCmpFromStore(String fsUuid) {
        if (fsUuid == null) {
            return;
        }
        String current = getFsUuid();
        if (current == null || current.isBlank() || !fsUuid.equals(current)) {
            sessions.findByFsUuid(fsUuid).ifPresent(this::applySession);
        }
    }

    private void applySession(et.elisa.cluster.CallSession s) {
        setFsUuid(s.fsUuid());
        setSipCallId(s.sipCallId());
        setMsisdn(s.msisdn());
        setFsNodeId(s.fsNodeId());
        setElisaNodeId(s.elisaNodeId());
        setDirection(s.direction());
        setDialogState(s.state());
        if (s.startedAt() != null) {
            setStartedAtEpochMs(s.startedAt().toEpochMilli());
        }
        if (s.updatedAt() != null) {
            setUpdatedAtEpochMs(s.updatedAt().toEpochMilli());
        }
    }

    private void clearLocalCmp() {
        setFsUuid(null);
        setSipCallId(null);
        setMsisdn(null);
        setFromUri(null);
        setToUri(null);
        setFsNodeId(null);
        setElisaNodeId(null);
        setDialogState(null);
        setDirection(null);
        setStartedAtEpochMs(null);
        setUpdatedAtEpochMs(null);
    }

    private static String first(Map<String, String> h, String... keys) {
        if (h == null) {
            return null;
        }
        for (String k : keys) {
            String v = h.get(k);
            if (v != null && !v.isBlank()) {
                return v.trim();
            }
        }
        return null;
    }

    /**
     * The concrete SBB class of this SBB component: the role the SLEE-generated class plays in JAIN SLEE, here
     * written by hand. It implements the CMP accessors and is the type ElisaBootstrap registers, so the container
     * instantiates it for real entities and for the temporary instance of the initial event selector. The abstract
     * class above stays out of reach of the container's auto-deploy (it cannot be instantiated).
     */
    public static final class $Concrete extends CallSessionSbb {


        private final Map<String, Object> local = new ConcurrentHashMap<>();

        private String str(String key) {
            Object v = local.get(key);
            if (v instanceof String s) {
                return s;
            }
            try {
                Object fromStore = cmpRead(method("get" + cap(key)));
                return fromStore instanceof String s ? s : null;
            } catch (IllegalStateException unbound) {
                return null;
            }
        }

        private Long lng(String key) {
            Object v = local.get(key);
            if (v instanceof Long l) {
                return l;
            }
            try {
                Object fromStore = cmpRead(method("get" + cap(key)));
                return fromStore instanceof Long l ? l : null;
            } catch (IllegalStateException unbound) {
                return null;
            }
        }

        private void put(String key, Object value) {
            if (value == null) {
                local.remove(key);
            } else {
                local.put(key, value);
            }
        }

        private void write(String setter, Class<?> type, Object value) {
            try {
                cmpWrite(method(setter, type), value);
            } catch (IllegalStateException unbound) {
                // local map only when the container store is unbound
            }
        }

        private static String cap(String field) {
            return Character.toUpperCase(field.charAt(0)) + field.substring(1);
        }

        private static Method method(String name, Class<?>... params) {
            try {
                return CallSessionSbb.class.getMethod(name, params);
            } catch (NoSuchMethodException e) {
                throw new IllegalStateException(e);
            }
        }


        public $Concrete() {
            super();
        }

        public $Concrete(CallSessionService sessions, String fsNodeId) {
            super(sessions, fsNodeId);
        }

        public $Concrete(CallSessionService sessions, FsCallControl fsControl, String fsNodeId) {
            super(sessions, fsControl, fsNodeId);
        }

        /** Declared here: the IES dispatcher looks only at the declared methods of the registered type. */
        @Override
        @InitialEventSelect(name = "call-session")
        public InitialEventSelectResult selectInitialEvent(InitialEventSelectCondition c) {
            return super.selectInitialEvent(c);
        }

        @Override public String getFsUuid() { return str("fsUuid"); }
        @Override public void setFsUuid(String fsUuid) { put("fsUuid", fsUuid); write("setFsUuid", String.class, fsUuid); }
        @Override public String getSipCallId() { return str("sipCallId"); }
        @Override public void setSipCallId(String sipCallId) { put("sipCallId", sipCallId); write("setSipCallId", String.class, sipCallId); }
        @Override public String getMsisdn() { return str("msisdn"); }
        @Override public void setMsisdn(String msisdn) { put("msisdn", msisdn); write("setMsisdn", String.class, msisdn); }
        @Override public String getFromUri() { return str("fromUri"); }
        @Override public void setFromUri(String fromUri) { put("fromUri", fromUri); write("setFromUri", String.class, fromUri); }
        @Override public String getToUri() { return str("toUri"); }
        @Override public void setToUri(String toUri) { put("toUri", toUri); write("setToUri", String.class, toUri); }
        @Override public String getFsNodeId() { return str("fsNodeId"); }
        @Override public void setFsNodeId(String fsNodeId) { put("fsNodeId", fsNodeId); write("setFsNodeId", String.class, fsNodeId); }
        @Override public String getElisaNodeId() { return str("elisaNodeId"); }
        @Override public void setElisaNodeId(String elisaNodeId) { put("elisaNodeId", elisaNodeId); write("setElisaNodeId", String.class, elisaNodeId); }
        @Override public String getDialogState() { return str("dialogState"); }
        @Override public void setDialogState(String dialogState) { put("dialogState", dialogState); write("setDialogState", String.class, dialogState); }
        @Override public String getDirection() { return str("direction"); }
        @Override public void setDirection(String direction) { put("direction", direction); write("setDirection", String.class, direction); }
        @Override public Long getStartedAtEpochMs() { return lng("startedAtEpochMs"); }
        @Override public void setStartedAtEpochMs(Long startedAtEpochMs) { put("startedAtEpochMs", startedAtEpochMs); write("setStartedAtEpochMs", Long.class, startedAtEpochMs); }
        @Override public Long getUpdatedAtEpochMs() { return lng("updatedAtEpochMs"); }
        @Override public void setUpdatedAtEpochMs(Long updatedAtEpochMs) { put("updatedAtEpochMs", updatedAtEpochMs); write("setUpdatedAtEpochMs", Long.class, updatedAtEpochMs); }
    }
}
