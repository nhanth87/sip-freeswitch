package et.epc.pcrf.sbbs;

import com.microjainslee.api.ActivityContextInterface;
import com.microjainslee.api.RaCommandPort;
import com.microjainslee.api.SleeEvent;
import com.microjainslee.api.SleeEventHandler;
import com.microjainslee.api.annotations.CmpField;
import com.microjainslee.api.annotations.InjectRa;
import com.microjainslee.api.annotations.SbbAnnotation;
import com.microjainslee.core.CmpBackedSbb;
import com.microjainslee.ra.diameter.avp.DiameterAvp;
import com.microjainslee.ra.diameter.command.SendDiameterAnswer;
import com.microjainslee.ra.diameter.command.SendDiameterRequest;
import com.microjainslee.ra.diameter.events.DiameterAnswerEvent;
import com.microjainslee.ra.diameter.events.DiameterRequestEvent;
import et.epc.pcrf.GxHandler;
import et.epc.pcrf.PccDecision;
import et.epc.pcrf.PccRule;
import et.epc.pcrf.PcrfService;
import et.epc.pcrf.RxAfSession;
import et.epc.pcrf.RxHandler;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * PCRF Gx/Rx application SBB. Owns Gx (CCR→CCA) and Rx (AAR→AAA, STR→STA,
 * RAR→RAA) control plane; transport, DER/DEA peer liveness and the Diameter
 * socket stay on {@code diameter-ra}.
 *
 * <p>Exposes {@link #handle(DiameterRequestEvent)} so {@code epc-host}'s
 * DiameterGatewaySbb can delegate Gx/Rx here through {@code PcrfPort} without
 * opening a second Diameter socket.</p>
 */
@SbbAnnotation(name = "PcrfSbb", vendor = "et.epc", version = "1.0")
public abstract class PcrfSbb extends CmpBackedSbb implements SleeEventHandler {

    public static final long GX = 16_777_238L;
    public static final long RX = 16_777_236L;

    /** Gx PCRF→PCEF Re-Auth-Request/Answer command code (TS 29.212). */
    public static final int GX_RAR_CMD = 258;
    /** Rx PCRF→AF Re-Auth-Request (258) and Abort-Session-Request (274) (TS 29.214). */
    public static final int RX_RAR_CMD = 258;
    public static final int ASR_CMD = 274;

    private static final Logger LOG = LogManager.getLogger(PcrfSbb.class);
    /** RFC 4006 §9.1 DIAMETER_USER_UNKNOWN. */
    static final long RESULT_USER_UNKNOWN = 5030L;

    private final PcrfService pcrf;
    private final GxHandler gx;
    private final RxHandler rx;

    /** Config {@code epc.pcrf.server-init.enabled} (default true): gates RAR/ASR push. */
    private volatile boolean serverInitEnabled;

    @InjectRa(name = "diameter-ra")
    private volatile RaCommandPort diameterRa;

    public PcrfSbb() {
        this(null);
    }

    public PcrfSbb(PcrfService pcrf) {
        this.pcrf = pcrf != null ? pcrf : PcrfService.withHeapPolicy();
        this.gx = new GxHandler(this.pcrf);
        this.rx = new RxHandler(this.pcrf);
        this.serverInitEnabled = serverInitDefault();
    }

    @CmpField("sessionId")
    public abstract String getSessionId();

    @CmpField("sessionId")
    public abstract void setSessionId(String sessionId);

    @CmpField("applicationId")
    public abstract Long getApplicationId();

    @CmpField("applicationId")
    public abstract void setApplicationId(Long applicationId);

    @Override public void sbbCreate() {}
    @Override public void sbbActivate() {}
    @Override public void sbbPassivate() {}
    @Override public void sbbRemove() {}

    @Override
    public void onEvent(SleeEvent event, ActivityContextInterface aci) {
        if (event instanceof DiameterAnswerEvent answer) {
            onAnswer(answer);
            return;
        }
        if (event instanceof com.microjainslee.ra.diameter.events.DiameterTimeoutEvent timeout) {
            onTimeout(timeout);
            return;
        }
        if (!(event instanceof DiameterRequestEvent req)) {
            return;
        }
        SendDiameterAnswer answer = handle(req);
        RaCommandPort port = diameterRa;
        if (port != null && answer != null) {
            port.sendCommand(answer);
        }
    }

    /**
     * Gx RAA (or its Tx timeout) completing an Rx-initiated PCC push
     * (TS 29.212 §5.6.5). Returns true when the event belonged to this PCRF.
     */
    public boolean onAnswer(DiameterAnswerEvent answer) {
        if (answer != null && answer.applicationId() == RX
                && answer.commandCode() == RX_RAR_CMD) {
            RxHandler.RxPlan plan = rx.onRxRaa(answer);
            if (plan != null && answer.resultCode() != SendDiameterAnswer.SUCCESS) {
                LOG.warn("Rx failure-notification RAA result={} session={}",
                        answer.resultCode(), answer.sessionId());
            }
            return emit(plan);
        }
        RxHandler.RxPlan plan = rx.onGxAnswer(answer);
        return emit(plan);
    }

    public boolean onTimeout(com.microjainslee.ra.diameter.events.DiameterTimeoutEvent timeout) {
        if (timeout != null && timeout.applicationId() == RX
                && timeout.commandCode() == RX_RAR_CMD) {
            RxHandler.RxPlan plan = rx.onRxRaaTimeout(timeout);
            if (plan != null) {
                LOG.warn("Rx failure-notification RAA timed out session={}", timeout.sessionId());
            }
            return emit(plan);
        }
        RxHandler.RxPlan plan = rx.onGxTimeout(timeout);
        return emit(plan);
    }

    /** Sends the planned Gx RAR(s) and the deferred Rx answer, in that order. */
    private boolean emit(RxHandler.RxPlan plan) {
        if (plan == null) {
            return false;
        }
        RaCommandPort port = diameterRa;
        for (SendDiameterRequest request : plan.requests()) {
            if (port != null) {
                port.sendCommand(request);
            } else {
                LOG.warn("PcrfSbb dropped Gx RAR: diameter-ra not bound");
            }
        }
        SendDiameterAnswer answer = plan.answer();
        if (answer != null) {
            if (port != null) {
                port.sendCommand(answer);
            } else {
                LOG.warn("PcrfSbb dropped deferred Rx answer: diameter-ra not bound");
            }
        }
        return true;
    }

    /**
     * Demux by Diameter {@code applicationId} + {@code commandCode} and return
     * the answer to send. The {@code epc-host} gateway binds this method as a
     * {@code PcrfPort} for Gx/Rx delegation.
     */
    public SendDiameterAnswer handle(DiameterRequestEvent req) {
        if (req == null) {
            return null;
        }
        setSessionId(req.sessionId());
        setApplicationId(req.applicationId());
        return switch ((int) req.applicationId()) {
            case (int) GX -> gx(req);
            case (int) RX -> rx(req);
            default -> SendDiameterAnswer.error(
                    req.sessionId(), req.applicationId(), req.commandCode(),
                    req.hopByHopId(), req.endToEndId(), 3007L);
        };
    }

    /**
     * Gx CCR → CCA (TS 29.212 §4.5): typed AVPs both ways. CCR-I/U decide and persist the
     * IP-CAN session; CCR-T forgets it. No IMSI → DIAMETER_USER_UNKNOWN (RFC 4006 §9.1, 5030).
     */
    private SendDiameterAnswer gx(DiameterRequestEvent req) {
        if (req.commandCode() != GxHandler.CCR_CMD) {
            return unsupported(req, GX);
        }
        GxHandler.GxCcr ccr;
        try {
            ccr = GxHandler.GxCcr.parse(enrichedAvps(req), req.avpsStructured(),
                    req.sessionId(), req.originHost(), req.originRealm());
        } catch (RuntimeException ex) {
            // RFC 6733 §7 bullets (:4946-4948) + §7.1.5 (:5176-5180): a received AVP value the node cannot process is answered
            // with DIAMETER_INVALID_AVP_VALUE; never leave the CCR unanswered.
            LOG.warn("Gx CCR refused session={}: {}", req.sessionId(), ex.toString());
            return SendDiameterAnswer.error(req.sessionId(), GX, req.commandCode(),
                    req.hopByHopId(), req.endToEndId(), RxHandler.INVALID_AVP_VALUE);
        }
        // §4.5.6: a CCR-U reporting a bearer loss carries the affected PCC rules, the bearer and,
        // when subscribed, the ULI / UE time zone / RAN-NAS cause. Log the report, never drop it.
        GxHandler.GxReport report = GxHandler.GxReport.parse(enrichedAvps(req), req.avpsStructured());
        if (!report.isEmpty()) {
            LOG.info("Gx CCR session={} type={} triggers={} inactive-rules={} bearer={} operation={}"
                            + " uli={} timeZone={} ranNasCauses={}", req.sessionId(), ccr.requestType(),
                    report.eventTriggers(), report.inactiveRuleNames(), report.bearerIdentifier(),
                    report.bearerOperation(), report.userLocationInfo() != null,
                    report.ueTimeZone() != null, report.ranNasReleaseCauses().size());
        }
        List<DiameterAvp> body = new java.util.ArrayList<>(GxHandler.ccaHead(ccr));
        if (GxHandler.REQ_TYPE_TERMINATION.equals(ccr.requestType())) {
            // TS 29.214 §4.4.6.1: the IP-CAN session is gone, so abort every AF session on it.
            for (RxAfSession af : pcrf.afSessionsForIpCan(req.sessionId())) {
                fireAsr(af.afSessionId(), "0");
            }
            pcrf.terminate(req.sessionId());
            return new SendDiameterAnswer(req.sessionId(), GX, req.commandCode(), SendDiameterAnswer.SUCCESS,
                    req.hopByHopId(), req.endToEndId(), Map.of(), body);
        }
        if (ccr.imsi().isBlank()) {
            return new SendDiameterAnswer(req.sessionId(), GX, req.commandCode(), RESULT_USER_UNKNOWN,
                    req.hopByHopId(), req.endToEndId(), Map.of(), body);
        }
        PccDecision decision = pcrf.decide(ccr.imsi(), ccr.apn());
        pcrf.persistDecision(ccr, decision);
        body.addAll(gx.ccaStructured(ccr, decision));
        return new SendDiameterAnswer(req.sessionId(), GX, req.commandCode(), SendDiameterAnswer.SUCCESS,
                req.hopByHopId(), req.endToEndId(), Map.of(), body);
    }

    private SendDiameterAnswer rx(DiameterRequestEvent req) {
        RxHandler.RxPlan plan = switch (req.commandCode()) {
            case RxHandler.AA_CMD -> rx.handleAar(req);
            case RxHandler.ST_CMD -> rx.handleStr(req);
            default -> null;
        };
        if (plan == null) {
            return unsupported(req, RX);
        }
        RaCommandPort port = diameterRa;
        for (SendDiameterRequest request : plan.requests()) {
            if (port != null) {
                port.sendCommand(request);
            } else {
                LOG.warn("PcrfSbb dropped Gx RAR: diameter-ra not bound");
            }
        }
        return plan.answer();
    }

    private SendDiameterAnswer unsupported(DiameterRequestEvent req, long applicationId) {
        return SendDiameterAnswer.error(req.sessionId(), applicationId, req.commandCode(),
                req.hopByHopId(), req.endToEndId(), 3005L);
    }

    private static Map<Integer, String> safeAvps(DiameterRequestEvent req) {
        return req.avps() == null ? Map.of() : req.avps();
    }

    /**
     * Gx CCR may carry Subscription-Id-Data (444) inside a grouped Subscription-Id,
     * so the typed AVP layer rather than the flat map. Fall back to the structured
     * list for IMSI/APN when the flat map lacks them.
     */
    private static Map<Integer, String> enrichedAvps(DiameterRequestEvent req) {
        Map<Integer, String> a = new LinkedHashMap<>(safeAvps(req));
        putIfAbsent(a, req, GxHandler.SUBSCRIPTION_ID_DATA);
        putIfAbsent(a, req, GxHandler.CALLED_STATION_ID);
        return a;
    }

    private static void putIfAbsent(Map<Integer, String> a, DiameterRequestEvent req, int code) {
        if (a.containsKey(code) && a.get(code) != null && !a.get(code).isBlank()) {
            return;
        }
        String v = findAvp(req.avpsStructured(), code);
        if (v != null && !v.isBlank()) {
            a.put(code, v);
        }
    }

    /** Depth-first lookup across typed/grouped vendor AVPs. */
    private static String findAvp(List<DiameterAvp> avps, int code) {
        if (avps == null) {
            return null;
        }
        for (DiameterAvp avp : avps) {
            if (avp == null) {
                continue;
            }
            if (avp.code() == code) {
                String leaf = leafValue(avp);
                if (leaf != null) {
                    return leaf;
                }
            }
            String nested = findAvp(avp.children(), code);
            if (nested != null) {
                return nested;
            }
        }
        return null;
    }

    private static String leafValue(DiameterAvp avp) {
        Object v = avp.value();
        if (v == null) {
            return null;
        }
        if (v instanceof String s) {
            return s;
        }
        if (v instanceof byte[] b) {
            return new String(b, StandardCharsets.UTF_8);
        }
        return v.toString();
    }

    /** Server-initiated Gx RAR push action (install vs remove a PCC rule). */
    public enum GxRarAction { INSTALL, REMOVE }

    /**
     * Build a server-initiated Gx RAR to the PCEF carrying a structured
     * Charging-Rule-Install(1001)→Charging-Rule-Definition(1003) or
     * Charging-Rule-Remove(1002) AVP. {@code destinationHost}/{@code destinationRealm}
     * are left to the RA peer route (lab default); a caller with session context can
     * set them on the returned command before {@link RaCommandPort#sendCommand}.
     */
    public SendDiameterRequest buildGxRar(String sessionId, GxRarAction action, PccRule rule) {
        Objects.requireNonNull(action);
        Objects.requireNonNull(rule);
        List<DiameterAvp> structured = switch (action) {
            case INSTALL -> List.of(GxHandler.chargingRuleInstallStructured(rule));
            case REMOVE -> List.of(GxHandler.chargingRuleRemoveStructured(rule.name()));
        };
        return new SendDiameterRequest(sessionId, GX, GX_RAR_CMD,
                null, null, Map.of(), structured);
    }

    /** Fire the Gx RAR push out on {@code diameter-ra} when server-init is enabled. */
    public void fireRar(String sessionId, GxRarAction action, PccRule rule) {
        sendServerInit(buildGxRar(sessionId, action, rule));
    }

    /** Fire a Gx RAR push for the CMP-bound session (captured from the last inbound event). */
    public void fireRar(GxRarAction action, PccRule rule) {
        fireRar(getSessionId(), action, rule);
    }

    /**
     * Policy-change push path (Phase C3): after the admin write to
     * {@code epc_pcc_rule} lands, invalidate the cached rule set for
     * {@code (imsi, apn)} (ISPN when wired), re-decide, look up the active Gx
     * Session-Ids from {@code epc_ipcan_session} and push a Gx RAR
     * (Charging-Rule-Install per fresh rule) to each PCEF session over
     * {@code diameter-ra}. {@code adminSessionId} is the admin-write
     * correlation token (log-only; may be {@code null}).
     *
     * <p>Honest no-op semantics: returns 0 and sends nothing when there are no
     * active sessions, when the fresh decision has no rules, when server-init
     * is disabled, or when the RA port is unbound.</p>
     *
     * @return the number of Gx sessions a RAR fan-out was emitted for
     */
    /**
     * Bind {@code diameter-ra} for an instance the host built outside the container
     * (the in-process PCRF handler): {@code @InjectRa} only fires for container-made SBBs.
     */
    public void bindDiameter(RaCommandPort port) {
        if (port != null) {
            this.diameterRa = port;
        }
    }

    /** RAR fan-out for every IMSI holding a session on {@code apn} after a rule write. */
    public int pushRarOnRuleChange(String adminSessionId, String apn, List<String> imsis) {
        int pushed = 0;
        for (String imsi : imsis) {
            pushed += pushRarOnPolicyChange(adminSessionId, imsi, apn);
        }
        return pushed;
    }

    public int pushRarOnPolicyChange(String adminSessionId, String imsi, String apn) {
        Objects.requireNonNull(imsi);
        Objects.requireNonNull(apn);
        PccDecision decision = pcrf.policyChanged(imsi, apn);
        List<String> gxSessions = pcrf.activeGxSessionIds(imsi, apn);
        if (gxSessions.isEmpty()) {
            LOG.debug("PcrfSbb policy change admin={} imsi={} apn={}: no active Gx sessions",
                    adminSessionId, imsi, apn);
            return 0;
        }
        if (decision.rules().isEmpty()) {
            LOG.info("PcrfSbb policy change admin={} imsi={} apn={}: fresh decision has no"
                    + " rules — RAR fan-out skipped", adminSessionId, imsi, apn);
            return 0;
        }
        if (!serverInitEnabled || diameterRa == null) {
            LOG.warn("PcrfSbb policy change admin={} imsi={} apn={}: push disabled/unbound,"
                    + " dropped RAR for {} sessions", adminSessionId, imsi, apn, gxSessions.size());
            return 0;
        }
        for (String gxSessionId : gxSessions) {
            for (PccRule rule : decision.rules()) {
                fireRar(gxSessionId, GxRarAction.INSTALL, rule);
            }
        }
        LOG.info("PcrfSbb policy change admin={} imsi={} apn={}: RAR pushed to {} Gx sessions"
                + " ({} rules each)", adminSessionId, imsi, apn, gxSessions.size(),
                decision.rules().size());
        return gxSessions.size();
    }

    /** Build a server-initiated Rx RAR (258) to the AF for the given AF session. */
    public SendDiameterRequest buildRxRar(String afSessionId) {
        RxAfSession session = pcrf.afSession(afSessionId).orElse(null);
        return new SendDiameterRequest(afSessionId, RX, RX_RAR_CMD,
                session == null ? null : session.afOriginHost(),
                session == null ? null : session.afOriginRealm(),
                Map.of(), rx.rarStructured(session));
    }

    /** Fire the Rx RAR push to the AF when server-init is enabled. */
    public void fireRxRar(String afSessionId) {
        sendServerInit(buildRxRar(afSessionId));
    }

    /** Build a server-initiated Rx Abort-Session-Request (ASR, 274) to the AF. */
    public SendDiameterRequest buildAsr(String afSessionId) {
        return buildAsr(afSessionId, "1");
    }

    public SendDiameterRequest buildAsr(String afSessionId, String abortCause) {
        RxAfSession session = pcrf.afSession(afSessionId).orElse(null);
        long cause;
        try {
            cause = abortCause == null ? 0L : Long.parseLong(abortCause.trim());
        } catch (NumberFormatException e) {
            cause = 0L; // BEARER_RELEASED (TS 29.214 §5.3.1)
        }
        return new SendDiameterRequest(afSessionId, RX, ASR_CMD,
                session == null ? null : session.afOriginHost(),
                session == null ? null : session.afOriginRealm(),
                Map.of(), rx.asrStructured(cause));
    }

    /** Fire the Rx ASR push to the AF when server-init is enabled. */
    public void fireAsr(String afSessionId) {
        fireAsr(afSessionId, "1");
    }

    public void fireAsr(String afSessionId, String abortCause) {
        sendServerInit(buildAsr(afSessionId, abortCause));
    }

    /**
     * Outbound Diameter command-port seam (the request sibling of the existing
     * answer send path). Emits {@link SendDiameterRequest} on {@code diameter-ra};
     * no-ops when server-initiated push is disabled or the RA is not bound.
     */
    private void sendServerInit(SendDiameterRequest req) {
        if (!serverInitEnabled) {
            LOG.debug("PcrfSbb server-initiated push disabled; dropping cmd={}", req.commandCode());
            return;
        }
        RaCommandPort port = diameterRa;
        if (port == null) {
            LOG.warn("PcrfSbb server-initiated push dropped: diameter-ra not bound");
            return;
        }
        port.sendCommand(req);
    }

    public boolean serverInitEnabled() {
        return serverInitEnabled;
    }

    public void setServerInitEnabled(boolean on) {
        this.serverInitEnabled = on;
    }

    /** Resolve {@code epc.pcrf.server-init.enabled} (system property then env), default true. */
    static boolean serverInitDefault() {
        String v = System.getProperty("epc.pcrf.server-init.enabled");
        if (v == null || v.isBlank()) {
            v = System.getenv("EPC_PCRF_SERVER_INIT_ENABLED");
        }
        return v == null || v.isBlank() || Boolean.parseBoolean(v);
    }

    public static final class $Concrete extends PcrfSbb {
        private final Map<String, Object> local = new ConcurrentHashMap<>();

        public $Concrete() {
            super();
        }

        public $Concrete(PcrfService pcrf) {
            super(pcrf);
        }

        @Override public String getSessionId() { return str("sessionId"); }
        @Override public void setSessionId(String v) { put("sessionId", v); write("setSessionId", String.class, v); }
        @Override public Long getApplicationId() { return lng("applicationId"); }
        @Override public void setApplicationId(Long v) { put("applicationId", v); write("setApplicationId", Long.class, v); }

        private String str(String key) {
            Object v = local.get(key);
            return v instanceof String s ? s : null;
        }

        private Long lng(String key) {
            Object v = local.get(key);
            return v instanceof Long l ? l : null;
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
            } catch (IllegalStateException ignored) {
                // local map when container store unbound
            }
        }

        private static Method method(String name, Class<?>... params) {
            try {
                return PcrfSbb.class.getMethod(name, params);
            } catch (NoSuchMethodException e) {
                throw new IllegalStateException(e);
            }
        }
    }
}
