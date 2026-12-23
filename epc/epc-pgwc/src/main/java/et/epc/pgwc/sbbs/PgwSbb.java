package et.epc.pgwc.sbbs;

import com.microjainslee.api.ActivityContextInterface;
import com.microjainslee.api.RaCommandPort;
import com.microjainslee.api.SleeEvent;
import com.microjainslee.api.SleeEventHandler;
import com.microjainslee.api.annotations.CmpField;
import com.microjainslee.api.annotations.InjectRa;
import com.microjainslee.api.annotations.SbbAnnotation;
import com.microjainslee.core.CmpBackedSbb;
import com.microjainslee.ra.gtpv2c.GtpFteid;
import com.microjainslee.ra.gtpv2c.Gtpv2Ie;
import com.microjainslee.ra.gtpv2c.Gtpv2Ies;
import com.microjainslee.ra.gtpv2c.Gtpv2Message;
import com.microjainslee.ra.gtpv2c.Gtpv2MessageType;
import com.microjainslee.ra.gtpv2c.command.SendGtpv2Message;
import com.microjainslee.ra.gtpv2c.event.Gtpv2MessageEvent;
import com.microjainslee.ra.pfcp.PfcpMessage;
import com.microjainslee.ra.pfcp.PfcpMessageType;
import com.microjainslee.ra.pfcp.event.PfcpMessageEvent;
import et.epc.api.ApnConfig;
import et.epc.api.Fteid;
import et.epc.api.Imsi;
import et.epc.pgwc.CreateSessionResult;
import et.epc.pgwc.PgwControl;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * PGW-C SBB owning the S5 (GTPv2-C) and Sxb (PFCP) procedures plus PCEF
 * charging/authorization through {@link PgwControl}. Socket/codec work stays on
 * {@code gtpv2c-ra} / {@code pfcp-ra}; CMP keeps the live TEID/SEID correlate.
 */
@SbbAnnotation(name = "PgwSbb", vendor = "et.epc", version = "1.0")
public abstract class PgwSbb extends CmpBackedSbb implements SleeEventHandler {

    private static final Logger LOG = LogManager.getLogger(PgwSbb.class);

    /** TS 29.244 cause 65 — no PFCP session context for the SEID in the request. */
    private static final int CAUSE_SESSION_CONTEXT_NOT_FOUND = 65;

    /** TS 29.274 §8.4 GTP-C cause values used on S5/S8. */
    private static final int CAUSE_ACCEPTED = 16, CAUSE_CONTEXT_NOT_FOUND = 64,
            CAUSE_SERVICE_NOT_SUPPORTED = 68, CAUSE_MANDATORY_IE_INCORRECT = 69,
            CAUSE_MANDATORY_IE_MISSING = 70, CAUSE_SYSTEM_FAILURE = 72,
            CAUSE_CONDITIONAL_IE_MISSING = 103;
    /** TS 29.274 §8.4 Cause IE flags: Bearer Context IE error (bit 2), PDN Connection IE error (bit 3). */
    private static final int CAUSE_FLAG_BCE = 0x02, CAUSE_FLAG_PCE = 0x04;
    /** TS 29.274 §8.15 Bearer QoS IE type. */
    private static final int IE_BEARER_QOS = 80;

    private final PgwControl pgw;

    @InjectRa(name = "gtpv2c-ra")
    private volatile RaCommandPort gtpRa;

    @InjectRa(name = "pfcp-ra")
    private volatile RaCommandPort pfcpRa;

    public PgwSbb() {
        this(null);
    }

    public PgwSbb(PgwControl pgw) {
        this.pgw = pgw;
        // Sxb completions are pushed by PgwControl; register once per control
        // object (entities are pooled, the control is a singleton).
        if (pgw != null && WIRED_CONTROLS.add(pgw)) {
            pgw.addEstablishListener(this::deliverEstablishOutcome);
        }
    }

    private static final java.util.Set<Object> WIRED_CONTROLS =
            java.util.Collections.synchronizedSet(java.util.Collections.newSetFromMap(new java.util.WeakHashMap<>()));

    private record PendingCreate(Imsi imsi, String apn, int ebi, Gtpv2Message req, InetSocketAddress peer,
                                 Fteid sgwS5c) {}

    private final Map<Long, PendingCreate> pendingCreates = new ConcurrentHashMap<>();

    @CmpField("imsi")
    public abstract String getImsi();

    @CmpField("imsi")
    public abstract void setImsi(String imsi);

    @CmpField("apn")
    public abstract String getApn();

    @CmpField("apn")
    public abstract void setApn(String apn);

    @CmpField("s5cTeid")
    public abstract Integer getS5cTeid();

    @CmpField("s5cTeid")
    public abstract void setS5cTeid(Integer teid);

    @CmpField("pfcpSeid")
    public abstract Long getPfcpSeid();

    @CmpField("pfcpSeid")
    public abstract void setPfcpSeid(Long seid);

    @Override public void sbbCreate() {}
    @Override public void sbbActivate() {}
    @Override public void sbbPassivate() {}
    @Override public void sbbRemove() {}

    @Override
    public void onEvent(SleeEvent event, ActivityContextInterface aci) {
        switch (event) {
            case Gtpv2MessageEvent gtp -> onGtp(gtp);
            case PfcpMessageEvent pfcp -> onPfcp(pfcp);
            default -> {}
        }
    }

    private void onGtp(Gtpv2MessageEvent ev) {
        Gtpv2Message msg = ev.message();
        try {
            switch (msg.type()) {
                case CREATE_SESSION_REQUEST -> createSession(ev);
                case DELETE_SESSION_REQUEST -> deleteSession(ev);
                case MODIFY_BEARER_REQUEST -> modifyBearer(ev);
                default -> LOG.debug("PgwSbb ignore {}", msg.type());
            }
        } catch (RuntimeException e) {
            LOG.warn("PgwSbb {} failed: {}", msg.type(), e.toString());
            // TS 29.274 §8.4 (:4216): a generic error condition is "System failure" (72).
            send(error(msg, peerTeid(msg), CAUSE_SYSTEM_FAILURE), ev.peer());
        }
    }

    private void onPfcp(PfcpMessageEvent ev) {
        PfcpMessage msg = ev.message();
        switch (msg.type()) {
            case ASSOCIATION_SETUP_REQUEST, ASSOCIATION_SETUP_RESPONSE ->
                    LOG.info("PgwSbb PFCP association seq={} type={}", msg.sequence(), msg.type());
            case HEARTBEAT_REQUEST, HEARTBEAT_RESPONSE ->
                    LOG.debug("PgwSbb PFCP heartbeat seq={} type={}", msg.sequence(), msg.type());
            case SESSION_ESTABLISHMENT_RESPONSE -> {
                if (pgw != null) {
                    pgw.onPfcpEstablishmentResponse(msg);
                }
            }
            case SESSION_DELETION_RESPONSE -> {
                if (pgw != null) {
                    pgw.onPfcpDeletionResponse(msg);
                }
            }
            case SESSION_MODIFICATION_RESPONSE ->
                    LOG.debug("PgwSbb Sxb Modification Response seid={} seq={} cause={}",
                            msg.seid(), msg.sequence(), PgwControl.pfcpCause(msg));
            case SESSION_REPORT_REQUEST -> sessionReport(ev);
            default -> {
                if (msg.seid() != 0L) {
                    setPfcpSeid(msg.seid());
                }
            }
        }
    }

    /** Sxb: PGW-U usage reports -> PCEF charging; PgwControl answers the report. */
    private void sessionReport(PfcpMessageEvent ev) {
        if (pgw != null) {
            pgw.onSessionReport(ev.message(), ev.peer());
            return;
        }
        LOG.warn("PgwSbb SESSION_REPORT_REQUEST seid={} seq={} no PgwControl",
                ev.message().seid(), ev.message().sequence());
    }

    /** Sxb establishment completion → S5-C answer (accepted only on PFCP Cause 1). */
    private void deliverEstablishOutcome(PgwControl.EstablishOutcome outcome) {
        PendingCreate p = pendingCreates.remove(outcome.seid());
        if (p == null) {
            return;
        }
        if (outcome.accepted()) {
            CreateSessionResult r = outcome.result();
            pgw.registerS5c(r.pgwS5c().teid(),
                    new PgwControl.S5cPeer(p.imsi(), p.apn(), p.ebi(), p.sgwS5c()));
            setS5cTeid(r.pgwS5c().teid());
            setPfcpSeid(r.pfcpSeid());
            send(createSessionResponse(p.req(), p.sgwS5c(), p.ebi(), r), p.peer());
        } else {
            LOG.warn("PgwSbb Sxb establishment failed seid={} pfcpCause={} — S5-C rejected",
                    outcome.seid(), outcome.pfcpCause());
            send(new Gtpv2Message(Gtpv2MessageType.CREATE_SESSION_RESPONSE, p.sgwS5c().teid(),
                    p.req().sequence(), p.req().recovery(), List.of(Gtpv2Ies.cause(73))), p.peer());
        }
    }

private void createSession(Gtpv2MessageEvent ev) {
        if (pgw == null) {
            // TS 29.274 §8.4 (:4214): no PGW-C role/control → "Service not supported" (68);
            // §5.5.2: no context can be looked up, so the header TEID is zero.
            send(error(ev.message(), 0, CAUSE_SERVICE_NOT_SUPPORTED), ev.peer());
            return;
        }
        String imsiDigits = imsiDigitsOf(ev.message());
        String apnName = apnNameOf(ev.message());
        // Null-safe: Gtpv2Ies.senderFteid throws on a missing F-TEID, but a missing Sender
        // F-TEID must be answered "Mandatory IE missing", not fall into the catch-all.
        GtpFteid senderG = senderFteidOrNull(ev.message());
        // §5.5.2: use the requester's Sender F-TEID when the request carries it, else zero;
        // cause 70 is not "Context not found".
        int peerTeid = senderG == null ? 0 : senderG.teid();
        if (senderG == null) {
            // §7.7.6 (:3682) + §8.4 (:4206): mandatory IE missing names the offending F-TEID.
            send(causeResponse(ev.message(), peerTeid,
                    causeOffending(CAUSE_MANDATORY_IE_MISSING, Gtpv2Ie.FTEID, 0, 0)), ev.peer());
            return;
        }
        if (imsiDigits == null) {
            send(causeResponse(ev.message(), peerTeid,
                    causeOffending(CAUSE_MANDATORY_IE_MISSING, Gtpv2Ie.IMSI, 0, 0)), ev.peer());
            return;
        }
        if (apnName == null || apnName.isBlank()) {
            send(causeResponse(ev.message(), peerTeid,
                    causeOffending(CAUSE_MANDATORY_IE_MISSING, Gtpv2Ie.APN, 0, 0)), ev.peer());
            return;
        }
        Imsi imsi = new Imsi(imsiDigits);
        Fteid sgwS5c = api(senderG);
        // The SGW S5-U F-TEID rides in the Bearer Context (TS 29.274 Table 7.2.1-1),
        // not in the Sender F-TEID (that is the SGW S5-C control F-TEID).
        Fteid sgwS5u = sgwS5uOf(ev.message());
        if (sgwS5u == null) {
            // TS 29.274 §7.7.6 (:3685) + Table 7.2.1-2 (:839): the S5/S8-U SGW F-TEID is a
            // conditional IE (instance 2, inside the Bearer Context); its absence is "Conditional
            // IE missing" naming the offending F-TEID, not "Mandatory IE missing".
            send(causeResponse(ev.message(), sgwS5c.teid(),
                    causeOffending(CAUSE_CONDITIONAL_IE_MISSING, Gtpv2Ie.FTEID, 2, CAUSE_FLAG_BCE)),
                    ev.peer());
            return;
        }
        int ebi = ebiOf(ev.message());
        if (ebi < 0) {
            // Table 7.2.1-2: EPS Bearer ID is mandatory in the Bearer Context to be created.
            send(causeResponse(ev.message(), sgwS5c.teid(),
                    causeOffending(CAUSE_MANDATORY_IE_MISSING, Gtpv2Ie.EBI, 0, CAUSE_FLAG_BCE)),
                    ev.peer());
            return;
        }
        if (bearerQosOf(ev.message()) == null) {
            // Table 7.2.1-2: Bearer Level QoS is mandatory in the Bearer Context to be created.
            send(causeResponse(ev.message(), sgwS5c.teid(),
                    causeOffending(CAUSE_MANDATORY_IE_MISSING, IE_BEARER_QOS, 0, CAUSE_FLAG_BCE)),
                    ev.peer());
            return;
        }
        if (ebi < 5 || ebi > 15) {
            // §7.7.8: a reserved EBI value (0-4) is a semantically invalid mandatory IE.
            send(causeResponse(ev.message(), sgwS5c.teid(),
                    causeOffending(CAUSE_MANDATORY_IE_INCORRECT, Gtpv2Ie.EBI, 0, CAUSE_FLAG_BCE)),
                    ev.peer());
            return;
        }
        ApnConfig apn = apnOf(apnName);
        setImsi(imsi.digits());
        setApn(apnName);
        // Two-phase on Sxb: answered by deliverEstablishOutcome on PFCP Cause 1.
        // The correlation is registered before the request leaves.
        try {
            pgw.beginCreate(imsi, apn, ebi, sgwS5u,
                    alloc -> pendingCreates.put(alloc.seid(), new PendingCreate(imsi, apnName, ebi,
                            ev.message(), ev.peer(), sgwS5c)));
        } catch (RuntimeException e) {
            LOG.warn("PgwSbb PGW-C beginCreate failed: {}", e.toString());
            send(new Gtpv2Message(Gtpv2MessageType.CREATE_SESSION_RESPONSE, sgwS5c.teid(),
                    ev.message().sequence(), ev.message().recovery(), List.of(Gtpv2Ies.cause(73))), ev.peer());
        }
    }

    /** SGW S5-U PGW F-TEID (interface type 4) from the first Bearer Context, or null. */
    private static Fteid sgwS5uOf(Gtpv2Message msg) {
        Gtpv2Ie bc = msg.first(Gtpv2Ie.BEARER_CONTEXT);
        if (bc == null) {
            return null;
        }
        for (Gtpv2Ie ie : Gtpv2Ies.decodeGrouped(bc.value())) {
            if (ie.type() == Gtpv2Ie.FTEID) {
                GtpFteid f = Gtpv2Ies.decodeFteid(ie.value());
                if (f.interfaceType() == 4) {
                    return api(f);
                }
            }
        }
        return null;
    }

    private static int ebiOf(Gtpv2Message msg) {
        Gtpv2Ie bc = msg.first(Gtpv2Ie.BEARER_CONTEXT);
        if (bc != null) {
            for (Gtpv2Ie ie : Gtpv2Ies.decodeGrouped(bc.value())) {
                if (ie.type() == Gtpv2Ie.EBI && ie.value().length > 0) {
                    return ie.value()[0] & 0x0f;
                }
            }
        }
        return -1;
    }

    /** Bearer Level QoS (type 80) of the first Bearer Context, or null (Table 7.2.1-2: M). */
    private static byte[] bearerQosOf(Gtpv2Message msg) {
        Gtpv2Ie bc = msg.first(Gtpv2Ie.BEARER_CONTEXT);
        if (bc == null) {
            return null;
        }
        for (Gtpv2Ie ie : Gtpv2Ies.decodeGrouped(bc.value())) {
            if (ie.type() == IE_BEARER_QOS) {
                return ie.value();
            }
        }
        return null;
    }

    /** Linked EPS Bearer ID at the top level (Table 7.2.9.1-1), or -1. */
    private static int lbiOf(Gtpv2Message msg) {
        for (Gtpv2Ie ie : msg.ies()) {
            if (ie.type() == Gtpv2Ie.EBI && ie.instance() == 0 && ie.value().length > 0) {
                return ie.value()[0] & 0x0f;
            }
        }
        return -1;
    }

    private void deleteSession(Gtpv2MessageEvent ev) {
        Gtpv2Message msg = ev.message();
        if (pgw == null) {
            // TS 29.274 §5.5.2: unknown TEID-C -> "Context not found", response header TEID zero.
            send(error(msg, 0, CAUSE_CONTEXT_NOT_FOUND), ev.peer());
            return;
        }
        // The S5-C TEID already names one PDN connection; a present LBI must agree with it.
        PgwControl.S5cPeer known = pgw.s5cPeer(msg.teid());
        int lbi = lbiOf(msg);
        if (lbi >= 0 && (lbi < 5 || lbi > 15)) {
            // §7.7.8: reserved LBI value (0-4) is a semantically invalid conditional IE.
            send(causeResponse(msg, peerTeid(msg), causeOffending(CAUSE_MANDATORY_IE_INCORRECT,
                    Gtpv2Ie.EBI, 0, CAUSE_FLAG_PCE)), ev.peer());
            return;
        }
        if (known != null && lbi >= 0 && lbi != known.ebi()) {
            LOG.warn("PgwSbb Delete Session LBI {} does not match the S5-C context EBI {} teid=0x{}",
                    lbi, known.ebi(), Integer.toHexString(msg.teid()));
            send(new Gtpv2Message(Gtpv2MessageType.DELETE_SESSION_RESPONSE, known.sgwS5c().teid(),
                    msg.sequence(), msg.recovery(),
                    List.of(Gtpv2Ies.cause(CAUSE_CONTEXT_NOT_FOUND))), ev.peer());
            return;
        }
        PgwControl.S5cPeer peer = pgw.deleteByS5cTeid(msg.teid());
        int cause = peer == null ? CAUSE_CONTEXT_NOT_FOUND : CAUSE_ACCEPTED;
        send(new Gtpv2Message(Gtpv2MessageType.DELETE_SESSION_RESPONSE,
                peer == null ? 0 : peer.sgwS5c().teid(), msg.sequence(), msg.recovery(),
                List.of(Gtpv2Ies.cause(cause))), ev.peer());
    }

    /** S5 side: PGW-C does not touch S1-U; acknowledge the bearer modify of the named PDN connection. */
    private void modifyBearer(Gtpv2MessageEvent ev) {
        Gtpv2Message msg = ev.message();
        int cause = CAUSE_CONTEXT_NOT_FOUND;
        if (pgw != null) {
            PgwControl.S5cPeer peer = pgw.s5cPeer(msg.teid());
            int ebi = ebiOf(msg);
            if (peer != null && (ebi < 0 || ebi == peer.ebi())) {
                cause = CAUSE_ACCEPTED;
            }
        }
        // Header TEID = the receiving entity's TEID (TS 29.274 §5.5: TEID set to the value
        // provided by the receiving entity; §5.5.2: unknown TEID-C -> "Context not found" with
        // header TEID zero). msg.teid() is our own PGW S5-C TEID, not the SGW's.
        PgwControl.S5cPeer peer = pgw == null ? null : pgw.s5cPeer(msg.teid());
        send(new Gtpv2Message(Gtpv2MessageType.MODIFY_BEARER_RESPONSE,
                peer == null ? 0 : peer.sgwS5c().teid(), msg.sequence(), msg.recovery(),
                List.of(Gtpv2Ies.cause(cause))), ev.peer());
    }

    /** IMSI digits, or null when the IE is absent (Table 7.2.1-1: C). */
    private static String imsiDigitsOf(Gtpv2Message msg) {
        Gtpv2Ie ie = msg.first(Gtpv2Ie.IMSI);
        return ie == null ? null : Gtpv2Ies.tbcdToDigits(ie.value());
    }

    /** APN name, or null when the IE is absent (Table 7.2.1-1: M): never a default APN. */
    private static String apnNameOf(Gtpv2Message msg) {
        Gtpv2Ie ie = msg.first(Gtpv2Ie.APN);
        return ie == null ? null : Gtpv2Ies.decodeApn(ie.value());
    }

    /** The Sender F-TEID (instance 0), or null when absent (Table 7.2.1-1) — never throws. */
    private static GtpFteid senderFteidOrNull(Gtpv2Message msg) {
        Gtpv2Ie ie = msg.first(Gtpv2Ie.FTEID);
        return ie == null ? null : Gtpv2Ies.decodeFteid(ie.value());
    }

    private static ApnConfig apnOf(String name) {
        return et.epc.api.PcoDefaults.named(name);
    }

    /**
     * TS 29.274 §5.5.2: the response header TEID is the requester's control TEID, looked up from
     * the live S5-C session by our own header TEID; zero when it is not known (never the request
     * header TEID, which is ours). A Create Session Request has no session yet and carries the
     * requester's TEID in its Sender F-TEID (handled at those call sites).
     */
    private int peerTeid(Gtpv2Message req) {
        if (pgw == null) {
            return 0;
        }
        PgwControl.S5cPeer peer = pgw.s5cPeer(req.teid());
        return peer == null ? 0 : peer.sgwS5c().teid();
    }

    /**
     * Rejection response header: TS 29.274 §5.5.2 (:409 unknown TEID-C -> zero + "Context not
     * found"; :410 protocol error -> peer TEID, or zero with a cause that is not 64).
     */
    private static Gtpv2Message error(Gtpv2Message req, int peerTeid, int cause) {
        Gtpv2MessageType rsp = switch (req.type()) {
            case DELETE_SESSION_REQUEST -> Gtpv2MessageType.DELETE_SESSION_RESPONSE;
            case MODIFY_BEARER_REQUEST -> Gtpv2MessageType.MODIFY_BEARER_RESPONSE;
            default -> Gtpv2MessageType.CREATE_SESSION_RESPONSE;
        };
        return new Gtpv2Message(rsp, peerTeid, req.sequence(), req.recovery(),
                List.of(Gtpv2Ies.cause(cause)));
    }

    /** Rejection whose Cause IE names the offending IE (TS 29.274 §8.4 Figure 8.4-1, n = 6). */
    private static Gtpv2Ie causeOffending(int cause, int ieType, int instance, int flags) {
        return new Gtpv2Ie(Gtpv2Ie.CAUSE, 0, new byte[] {
                (byte) cause, (byte) flags, (byte) ieType, 0, 0, (byte) instance});
    }

    private static Gtpv2Message causeResponse(Gtpv2Message req, int peerTeid, Gtpv2Ie cause) {
        Gtpv2MessageType rsp = switch (req.type()) {
            case DELETE_SESSION_REQUEST -> Gtpv2MessageType.DELETE_SESSION_RESPONSE;
            case MODIFY_BEARER_REQUEST -> Gtpv2MessageType.MODIFY_BEARER_RESPONSE;
            default -> Gtpv2MessageType.CREATE_SESSION_RESPONSE;
        };
        return new Gtpv2Message(rsp, peerTeid, req.sequence(), req.recovery(), List.of(cause));
    }

    private static Gtpv2Message createSessionResponse(Gtpv2Message req, Fteid sgwS5c, int ebi,
                                                      CreateSessionResult r) {
        List<Gtpv2Ie> ies = new ArrayList<>();
        ies.add(Gtpv2Ies.causeAccepted());
        // TS 29.274 Table 7.2.2-1 (:919-920): on S5/S8 the PGW's control-plane F-TEID is the
        // "PGW S5/S8 F-TEID for ... GTP based Control Plane interface" at instance 1 (the
        // instance-0 "Sender F-TEID for Control Plane" is the S11/S4 shape, not S5/S8).
        ies.add(new Gtpv2Ie(Gtpv2Ie.FTEID, 1, Gtpv2Ies.encodeFteid(gtp(r.pgwS5c()))));
        if (r.ue().ipv4() != null) {
            ies.add(new Gtpv2Ie(Gtpv2Ie.PDN_ADDRESS, 0, Gtpv2Ies.encodePaa(r.ue().ipv4())));
        }
        ies.add(new Gtpv2Ie(Gtpv2Ie.BEARER_CONTEXT, 0,
                Gtpv2Ies.encodeBearerContext((byte) ebi, gtp(r.pgwS5u()), Gtpv2Ies.causeAccepted())));
        // W3-b: emit P-CSCF / DNS PCO on the IMS APN.
        if (!r.pco().isEmpty()) {
            ies.add(Gtpv2Ies.pco(r.pco()));
        }
        return new Gtpv2Message(Gtpv2MessageType.CREATE_SESSION_RESPONSE,
                sgwS5c.teid(), req.sequence(), req.recovery(), ies);
    }

    private static GtpFteid gtp(Fteid f) {
        return new GtpFteid(f.teid(), f.address(), f.interfaceType());
    }

    private static Fteid api(GtpFteid g) {
        return new Fteid(g.teid(), g.address(), g.interfaceType());
    }

    private void send(Gtpv2Message msg, InetSocketAddress peer) {
        RaCommandPort port = gtpRa;
        if (port == null) {
            LOG.warn("PgwSbb: gtpv2c-ra not injected");
            return;
        }
        port.sendCommand(new SendGtpv2Message(msg, peer));
    }

    public static final class $Concrete extends PgwSbb {
        private final Map<String, Object> local = new ConcurrentHashMap<>();

        public $Concrete() {
            super();
        }

        public $Concrete(PgwControl pgw) {
            super(pgw);
        }

        @Override public String getImsi() { return str("imsi"); }
        @Override public void setImsi(String v) { put("imsi", v); write("setImsi", String.class, v); }
        @Override public String getApn() { return str("apn"); }
        @Override public void setApn(String v) { put("apn", v); write("setApn", String.class, v); }
        @Override public Integer getS5cTeid() { return i("s5cTeid"); }
        @Override public void setS5cTeid(Integer v) { put("s5cTeid", v); write("setS5cTeid", Integer.class, v); }
        @Override public Long getPfcpSeid() { return lng("pfcpSeid"); }
        @Override public void setPfcpSeid(Long v) { put("pfcpSeid", v); write("setPfcpSeid", Long.class, v); }

        private String str(String key) {
            Object v = local.get(key);
            return v instanceof String s ? s : null;
        }

        private Integer i(String key) {
            Object v = local.get(key);
            return v instanceof Integer n ? n : null;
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
            }
        }

        private static Method method(String name, Class<?>... params) {
            try {
                return PgwSbb.class.getMethod(name, params);
            } catch (NoSuchMethodException e) {
                throw new IllegalStateException(e);
            }
        }
    }
}