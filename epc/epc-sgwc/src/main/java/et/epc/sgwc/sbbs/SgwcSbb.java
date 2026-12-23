package et.epc.sgwc.sbbs;

import com.microjainslee.api.ActivityContextInterface;
import com.microjainslee.api.RaCommandPort;
import com.microjainslee.api.SleeEvent;
import com.microjainslee.api.SleeEventHandler;
import com.microjainslee.api.annotations.CmpField;
import com.microjainslee.api.annotations.InjectRa;
import com.microjainslee.api.annotations.SbbAnnotation;
import com.microjainslee.core.CmpBackedSbb;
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
import et.epc.sgwc.GtpcShapes;
import et.epc.sgwc.SgwControl;
import et.epc.sgwc.SgwCreateSessionResult;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * SGW-C application SBB. Owns S11 (GTPv2-C) procedures and delegates Sxa (PFCP)
 * rule programming to {@link SgwControl}. GTP Echo / Association / Heartbeat
 * stay on the vendor {@code gtpv2c-ra} / {@code pfcp-ra} transport. CMP holds
 * the in-flight S11-C TEID correlation.
 */
@SbbAnnotation(name = "SgwcSbb", vendor = "et.epc", version = "1.0")
public abstract class SgwcSbb extends CmpBackedSbb implements SleeEventHandler {

    private static final Logger LOG = LogManager.getLogger(SgwcSbb.class);

    private final SgwControl sgw;

    @InjectRa(name = "gtpv2c-ra")
    private volatile RaCommandPort gtpRa;

    @InjectRa(name = "pfcp-ra")
    private volatile RaCommandPort pfcpRa;

    public SgwcSbb() {
        this(null);
    }

    public SgwcSbb(SgwControl sgw) {
        this.sgw = sgw;
        // PFCP-stage completions are pushed by SgwControl; register once per
        // control object (entities are pooled, the control is a singleton).
        if (sgw != null && WIRED_CONTROLS.add(sgw)) {
            sgw.addOutcomeListener(this::deliverOutcome);
        }
    }

    private static final java.util.Set<Object> WIRED_CONTROLS =
            java.util.Collections.synchronizedSet(java.util.Collections.newSetFromMap(new java.util.WeakHashMap<>()));

    @CmpField("imsi")
    public abstract String getImsi();

    @CmpField("imsi")
    public abstract void setImsi(String imsi);

    @CmpField("apn")
    public abstract String getApn();

    @CmpField("apn")
    public abstract void setApn(String apn);

    @CmpField("s11cTeid")
    public abstract Integer getS11cTeid();

    @CmpField("s11cTeid")
    public abstract void setS11cTeid(Integer teid);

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
                case CREATE_SESSION_RESPONSE -> s5cResponse(ev);
                case MODIFY_BEARER_REQUEST -> modifyBearer(ev);
                case DELETE_SESSION_REQUEST -> deleteSession(ev);
                case RELEASE_ACCESS_BEARERS_REQUEST -> releaseAccessBearers(ev);
                case DOWNLINK_DATA_NOTIFICATION -> downlinkDataNotification(ev);
                case DOWNLINK_DATA_NOTIFICATION_ACKNOWLEDGE -> {
                    if (sgw != null) {
                        sgw.onDdnAck(msg);
                    } else {
                        LOG.debug("SgwcSbb DDN-Ack seq={}", msg.sequence());
                    }
                }
                default -> LOG.debug("SgwcSbb ignore {}", msg.type());
            }
        } catch (RuntimeException e) {
            LOG.warn("SgwcSbb {} failed: {}", msg.type(), e.toString());
            // TS 29.274 §7.7.5 (:3678): an unexpected triggered message that is not a request is
            // discarded; only a failed request is answered (with "System failure", §8.4 :4216).
            if (msg.type().isRequest()) {
                send(error(msg, peerTeid(msg), GtpcShapes.CAUSE_SYSTEM_FAILURE), ev.peer());
            }
        }
    }

    /** Sxa completions and reports route to SgwControl; Association/Heartbeat stay status only. */
    private void onPfcp(PfcpMessageEvent ev) {
        PfcpMessage msg = ev.message();
        switch (msg.type()) {
            case ASSOCIATION_SETUP_REQUEST, ASSOCIATION_SETUP_RESPONSE,
                    HEARTBEAT_REQUEST, HEARTBEAT_RESPONSE ->
                    LOG.info("SgwcSbb pfcp {} seid={} seq={}", msg.type(), msg.seid(), msg.sequence());
            case SESSION_ESTABLISHMENT_RESPONSE -> {
                if (sgw != null) {
                    sgw.onPfcpEstablishmentResponse(msg);
                }
            }
            case SESSION_MODIFICATION_RESPONSE -> {
                if (sgw != null) {
                    sgw.onPfcpModificationResponse(msg);
                }
            }
            case SESSION_DELETION_RESPONSE -> {
                if (sgw != null) {
                    sgw.onPfcpDeletionResponse(msg);
                }
            }
            case SESSION_REPORT_REQUEST -> {
                if (sgw != null) {
                    sgw.onSessionReport(msg, ev.peer()).ifPresent(d -> send(d.message(), d.mme()));
                } else {
                    LOG.warn("SgwcSbb SESSION_REPORT_REQUEST seid={} seq={} no SgwControl",
                            msg.seid(), msg.sequence());
                }
            }
            default -> LOG.debug("SgwcSbb ignore pfcp {}", msg.type());
        }
    }

    /** PFCP-stage outcomes (establishment/modification, incl. timer expiry) → GTP answers. */
    private void deliverOutcome(Object outcome) {
        switch (outcome) {
            case SgwControl.CreateOutcome c -> answerCreate(c);
            case SgwControl.ModifyOutcome m -> answerModify(m);
            case SgwControl.DeleteOutcome d -> answerDelete(d);
            case SgwControl.ReleaseAccessOutcome r -> answerReleaseAccess(r);
            default -> {}
        }
    }

    private void createSession(Gtpv2MessageEvent ev) {
        Gtpv2Message msg = ev.message();
        Fteid sender = GtpcShapes.fteidAt(msg, 0);
        String imsiDigits = GtpcShapes.imsiDigits(msg);
        String apnName = GtpcShapes.apn(msg);
        // §5.5.2: a Create Session Request carries the requester's TEID in its Sender F-TEID
        // (instance 0); header TEID is 0 on first create, so use the Sender F-TEID when present.
        int peerTeid = sender == null ? 0 : sender.teid();
        if (sender == null) {
            // §7.7.6 (:3682) + §8.4 (:4206): mandatory IE missing names the offending F-TEID.
            send(causeResponse(msg, peerTeid, GtpcShapes.causeWithOffendingIe(
                    GtpcShapes.CAUSE_MANDATORY_IE_MISSING, Gtpv2Ie.FTEID, 0, 0)), ev.peer());
            return;
        }
        if (imsiDigits == null) {
            send(causeResponse(msg, peerTeid, GtpcShapes.causeWithOffendingIe(
                    GtpcShapes.CAUSE_MANDATORY_IE_MISSING, Gtpv2Ie.IMSI, 0, 0)), ev.peer());
            return;
        }
        if (apnName == null) {
            send(causeResponse(msg, peerTeid, GtpcShapes.causeWithOffendingIe(
                    GtpcShapes.CAUSE_MANDATORY_IE_MISSING, Gtpv2Ie.APN, 0, 0)), ev.peer());
            return;
        }
        List<Gtpv2Ie> bearer = GtpcShapes.firstBearer(msg);
        int ebi = GtpcShapes.ebi(msg);
        if (ebi < 0) {
            // Table 7.2.1-2: EPS Bearer ID is mandatory in the Bearer Context to be created.
            send(causeResponse(msg, sender.teid(), GtpcShapes.causeWithOffendingIe(
                    GtpcShapes.CAUSE_MANDATORY_IE_MISSING, Gtpv2Ie.EBI, 0, GtpcShapes.CAUSE_FLAG_BCE)),
                    ev.peer());
            return;
        }
        if (!GtpcShapes.validEbi(ebi)) {
            // §7.7.8: a reserved EBI value (0-4) is a semantically invalid mandatory IE.
            send(causeResponse(msg, sender.teid(), GtpcShapes.causeWithOffendingIe(
                    GtpcShapes.CAUSE_MANDATORY_IE_INCORRECT, Gtpv2Ie.EBI, 0, GtpcShapes.CAUSE_FLAG_BCE)),
                    ev.peer());
            return;
        }
        byte[] qos = GtpcShapes.bearerIe(bearer, GtpcShapes.BEARER_QOS);
        if (qos == null) {
            // Table 7.2.1-2: Bearer Level QoS is mandatory in the Bearer Context to be created.
            send(causeResponse(msg, sender.teid(), GtpcShapes.causeWithOffendingIe(
                    GtpcShapes.CAUSE_MANDATORY_IE_MISSING, GtpcShapes.BEARER_QOS, 0,
                    GtpcShapes.CAUSE_FLAG_BCE)), ev.peer());
            return;
        }
        Imsi imsi = new Imsi(imsiDigits);
        ApnConfig apn = apnOf(apnName);
        setImsi(imsi.digits());
        setApn(apnName);
        if (sgw == null) {
            // TS 29.274 §8.4 (:4214): no SGW-C control → "Service not supported".
            send(error(msg, sender.teid(), GtpcShapes.CAUSE_SERVICE_NOT_SUPPORTED), ev.peer());
            return;
        }
        // Two-phase: Sxb (in-process) then Sxa; answered by deliverOutcome.
        SgwControl.S11Context s11 = new SgwControl.S11Context(ev.peer(), msg.sequence(),
                msg.recovery(), sender, ebi, qos, List.of());
        sgw.beginCreateSession(imsi, apn, s11, null, msg.teid()).ifPresent(this::answerCreate);
    }

    private void s5cResponse(Gtpv2MessageEvent ev) {
        if (sgw == null) {
            LOG.debug("SgwcSbb S5-C response ignored: no SgwControl");
            return;
        }
        sgw.onS5cCreateResponse(ev.message()).ifPresent(this::answerCreate);
    }

    private void answerCreate(SgwControl.CreateOutcome o) {
        SgwControl.S11Context s11 = o.s11();
        int mmeTeid = s11.mmeS11() == null ? 0 : s11.mmeS11().teid();
        if (!o.accepted()) {
            send(new Gtpv2Message(Gtpv2MessageType.CREATE_SESSION_RESPONSE, mmeTeid, s11.sequence(),
                    s11.recovery(), List.of(Gtpv2Ies.cause(o.cause()))), s11.mme());
            return;
        }
        SgwCreateSessionResult r = o.result();
        setS11cTeid(r.sgwS11c().teid());
        send(createSessionResponse(s11, r), s11.mme());
    }

    private void modifyBearer(Gtpv2MessageEvent ev) {
        Gtpv2Message msg = ev.message();
        int ebi = GtpcShapes.ebi(msg);
        // TS 29.274 §5.5.2: the response header TEID is the requester's control TEID (looked up
        // by our own header TEID), 0 when it is not known.
        int peer = peerTeid(msg);
        if (ebi < 0) {
            // Table 7.2.7-1: the Bearer Context to be modified carries its EBI (M).
            send(causeResponse(msg, peer, GtpcShapes.causeWithOffendingIe(
                    GtpcShapes.CAUSE_MANDATORY_IE_MISSING, Gtpv2Ie.EBI, 0, GtpcShapes.CAUSE_FLAG_BCE)),
                    ev.peer());
            return;
        }
        if (!GtpcShapes.validEbi(ebi)) {
            send(causeResponse(msg, peer, GtpcShapes.causeWithOffendingIe(
                    GtpcShapes.CAUSE_MANDATORY_IE_INCORRECT, Gtpv2Ie.EBI, 0, GtpcShapes.CAUSE_FLAG_BCE)),
                    ev.peer());
            return;
        }
        if (sgw == null) {
            // §5.5.2: unknown TEID-C -> "Context not found", response header TEID zero.
            send(error(msg, 0, GtpcShapes.CAUSE_CONTEXT_NOT_FOUND), ev.peer());
            return;
        }
        Fteid newEnb = GtpcShapes.bearerFteid(GtpcShapes.firstBearer(msg), GtpcShapes.IF_S1U_ENB);
        if (newEnb == null) {
            // TS 29.274 §7.7.6 (:3685) + Table 7.2.7-2 (:1466): the S1 eNodeB F-TEID is a
            // conditional IE (instance 0, inside the Bearer Context); its absence is "Conditional
            // IE missing" naming the offending F-TEID — never the sender F-TEID fallback.
            send(causeResponse(msg, peer, GtpcShapes.causeWithOffendingIe(
                    GtpcShapes.CAUSE_CONDITIONAL_IE_MISSING, Gtpv2Ie.FTEID, 0,
                    GtpcShapes.CAUSE_FLAG_BCE)), ev.peer());
            return;
        }
        SgwControl.S11Context ctx = new SgwControl.S11Context(ev.peer(), msg.sequence(),
                msg.recovery(), sgw.mmeS11(msg.teid()), ebi, null, List.of());
        try {
            sgw.beginModifyAccessByTeid(msg.teid(), newEnb, ctx);
        } catch (java.util.NoSuchElementException unknown) {
            send(error(msg, peer, GtpcShapes.CAUSE_CONTEXT_NOT_FOUND), ev.peer());
        } catch (IllegalStateException duplicate) {
            LOG.warn("SgwcSbb Modify Bearer already in flight teid={}: {}",
                    msg.teid(), duplicate.toString());
            send(error(msg, peer, GtpcShapes.CAUSE_SYSTEM_FAILURE), ev.peer());
        }
    }

    private void answerModify(SgwControl.ModifyOutcome o) {
        SgwControl.S11Context s11 = o.s11();
        int mmeTeid = s11.mmeS11() == null ? 0 : s11.mmeS11().teid();
        if (!o.accepted()) {
            send(new Gtpv2Message(Gtpv2MessageType.MODIFY_BEARER_RESPONSE, mmeTeid, s11.sequence(),
                    s11.recovery(), List.of(Gtpv2Ies.cause(o.cause()))), s11.mme());
            return;
        }
        setS11cTeid(o.s11cTeid());
        send(new Gtpv2Message(Gtpv2MessageType.MODIFY_BEARER_RESPONSE, mmeTeid, s11.sequence(),
                s11.recovery(),
                List.of(Gtpv2Ies.causeAccepted(),
                        GtpcShapes.bearerContext(s11.ebi(), GtpcShapes.CAUSE_ACCEPTED,
                                List.of(GtpcShapes.fteid(0, o.sgwS1u()))))),
                s11.mme());
    }

    private void deleteSession(Gtpv2MessageEvent ev) {
        if (sgw == null) {
            // Nothing can resolve the S11 context: honest "Context not found" with header TEID
            // zero (TS 29.274 §5.5.2: unknown TEID-C), never the request's TEID (ours) and never
            // a blind accept.
            send(new Gtpv2Message(Gtpv2MessageType.DELETE_SESSION_RESPONSE,
                    0, ev.message().sequence(), ev.message().recovery(),
                    List.of(Gtpv2Ies.cause(GtpcShapes.CAUSE_CONTEXT_NOT_FOUND))),
                    ev.peer());
            return;
        }
        int lbi = GtpcShapes.lbi(ev.message());
        if (lbi >= 0 && !GtpcShapes.validEbi(lbi)) {
            // §7.7.8: reserved LBI value (0-4) is a semantically invalid conditional IE.
            send(causeResponse(ev.message(), peerTeid(ev.message()),
                    GtpcShapes.causeWithOffendingIe(
                            GtpcShapes.CAUSE_MANDATORY_IE_INCORRECT, Gtpv2Ie.EBI, 0,
                            GtpcShapes.CAUSE_FLAG_PCE)),
                    ev.peer());
            return;
        }
        SgwControl.S11Context s11 = new SgwControl.S11Context(ev.peer(), ev.message().sequence(),
                ev.message().recovery(), sgw.mmeS11(ev.message().teid()),
                lbi, null, List.of());
        sgw.beginDeleteSession(ev.message().teid(), s11).ifPresent(this::answerDelete);
    }

    private void answerDelete(SgwControl.DeleteOutcome o) {
        SgwControl.S11Context s11 = o.s11();
        Fteid mme = o.mmeS11() != null ? o.mmeS11() : s11.mmeS11();
        send(new Gtpv2Message(Gtpv2MessageType.DELETE_SESSION_RESPONSE, mme == null ? 0 : mme.teid(),
                s11.sequence(), s11.recovery(), List.of(Gtpv2Ies.cause(o.cause()))), s11.mme());
    }

    /** Inbound DDN (176) is odd on an SGW; ack 177 so the peer is not left hanging. */
    private void downlinkDataNotification(Gtpv2MessageEvent ev) {
        send(new Gtpv2Message(Gtpv2MessageType.DOWNLINK_DATA_NOTIFICATION_ACKNOWLEDGE,
                ev.message().teid(), ev.message().sequence(), ev.message().recovery(),
                List.of(Gtpv2Ies.causeAccepted())), ev.peer());
    }

    /**
     * Release Access Bearers (TS 23.401 §5.3.5 steps 2-3): drop S1-U forwarding, keep the S5/Sxa
     * checkpoint. Cause 16 is answered only after the SGW-U accepts the Sxa Session Modifications
     * (via {@link #answerReleaseAccess}); 64 when the S11 TEID is unknown, 72 when a modification is
     * already in flight.
     */
    private void releaseAccessBearers(Gtpv2MessageEvent ev) {
        if (sgw == null) {
            // §5.5.2: response header TEID is the MME's, 0 when the session is unknown
            // (coordinator fix turn 9: this branch used the request header TEID, i.e. ours).
            send(releaseAccessResponse(0, ev.message().sequence(),
                    ev.message().recovery(), GtpcShapes.CAUSE_CONTEXT_NOT_FOUND), ev.peer());
            return;
        }
        SgwControl.S11Context s11 = new SgwControl.S11Context(ev.peer(), ev.message().sequence(),
                ev.message().recovery(), sgw.mmeS11(ev.message().teid()), -1, null, List.of());
        try {
            sgw.beginReleaseAccess(ev.message().teid(), s11);
        } catch (java.util.NoSuchElementException unknown) {
            send(releaseAccessResponse(headerTeid(s11), s11.sequence(), s11.recovery(),
                    GtpcShapes.CAUSE_CONTEXT_NOT_FOUND), s11.mme());
        } catch (IllegalStateException inFlight) {
            LOG.warn("SgwcSbb Release Access Bearers already in flight teid={}: {}",
                    ev.message().teid(), inFlight.toString());
            send(releaseAccessResponse(headerTeid(s11), s11.sequence(), s11.recovery(),
                    GtpcShapes.CAUSE_SYSTEM_FAILURE), s11.mme());
        }
    }

    /** Release Access Bearers Response once every Sxa modification is accepted (or not). */
    private void answerReleaseAccess(SgwControl.ReleaseAccessOutcome o) {
        SgwControl.S11Context s11 = o.s11();
        send(releaseAccessResponse(headerTeid(s11), s11.sequence(), s11.recovery(), o.cause()), s11.mme());
    }

    private static int headerTeid(SgwControl.S11Context s11) {
        return s11.mmeS11() == null ? 0 : s11.mmeS11().teid();
    }

    /**
     * TS 29.274 §5.5.2: the response header TEID is the requester's control TEID, looked up from
     * the live S11 session by our own header TEID; zero when it is not known (never the request
     * header TEID, which is ours). A Create Session Request has no session yet and carries the
     * requester's TEID in its Sender F-TEID (handled at those call sites).
     */
    private int peerTeid(Gtpv2Message req) {
        if (sgw == null) {
            return 0;
        }
        Fteid mme = sgw.mmeS11(req.teid());
        return mme == null ? 0 : mme.teid();
    }

    private static Gtpv2Message releaseAccessResponse(int teid, int sequence, byte recovery, int cause) {
        return new Gtpv2Message(Gtpv2MessageType.RELEASE_ACCESS_BEARERS_RESPONSE,
                teid, sequence, recovery, List.of(Gtpv2Ies.cause(cause)));
    }

    private static ApnConfig apnOf(String name) {
        return et.epc.api.PcoDefaults.named(name);
    }

    private static Gtpv2Message createSessionResponse(SgwControl.S11Context s11, SgwCreateSessionResult r) {
        List<Gtpv2Ie> ies = new java.util.ArrayList<>();
        ies.add(Gtpv2Ies.causeAccepted());
        ies.add(GtpcShapes.fteid(0, r.sgwS11c()));
        if (r.ue().ipv4() != null) {
            ies.add(new Gtpv2Ie(Gtpv2Ie.PDN_ADDRESS, 0, Gtpv2Ies.encodePaa(r.ue().ipv4())));
        }
        ies.add(GtpcShapes.bearerContext(s11.ebi(), GtpcShapes.CAUSE_ACCEPTED, bearerIes(r)));
        // W3-b: relay PGW PCO (P-CSCF/DNS) verbatim to the MME.
        if (!r.pgw().pco().isEmpty()) {
            ies.add(Gtpv2Ies.pco(r.pgw().pco()));
        }
        return new Gtpv2Message(Gtpv2MessageType.CREATE_SESSION_RESPONSE,
                s11.mmeS11() == null ? 0 : s11.mmeS11().teid(), s11.sequence(), s11.recovery(), ies);
    }

    /**
     * Bearer Context Created (TS 29.274 Table 7.2.2-2, text line 973 for the instance-2 IE):
     * S1-U SGW F-TEID at instance 0, the S5/S8-U PGW F-TEID at instance 2 during E-UTRAN Initial
     * Attach (GTP-based S5/S8), and the PGW-modified Bearer QoS only when present.
     */
    private static List<Gtpv2Ie> bearerIes(SgwCreateSessionResult r) {
        List<Gtpv2Ie> bearer = new java.util.ArrayList<>();
        bearer.add(GtpcShapes.fteid(0, r.sgwS1u()));
        bearer.add(GtpcShapes.fteid(2, r.pgw().pgwS5u()));
        if (r.modifiedBearerQos() != null) {
            bearer.add(new Gtpv2Ie(GtpcShapes.BEARER_QOS, 0, r.modifiedBearerQos()));
        }
        return bearer;
    }

    /**
     * Rejection response header: TS 29.274 §5.5.2 (:409 unknown TEID-C -> zero + "Context not
     * found"; :410 protocol error -> peer TEID, or zero with a cause that is not 64).
     */
    private static Gtpv2Message error(Gtpv2Message req, int peerTeid, int cause) {
        Gtpv2MessageType rsp = switch (req.type()) {
            case CREATE_SESSION_REQUEST -> Gtpv2MessageType.CREATE_SESSION_RESPONSE;
            case MODIFY_BEARER_REQUEST -> Gtpv2MessageType.MODIFY_BEARER_RESPONSE;
            case DELETE_SESSION_REQUEST -> Gtpv2MessageType.DELETE_SESSION_RESPONSE;
            case RELEASE_ACCESS_BEARERS_REQUEST -> Gtpv2MessageType.RELEASE_ACCESS_BEARERS_RESPONSE;
            default -> Gtpv2MessageType.CREATE_SESSION_RESPONSE;
        };
        return new Gtpv2Message(rsp, peerTeid, req.sequence(), req.recovery(),
                List.of(Gtpv2Ies.cause(cause)));
    }

    /** Rejection whose Cause IE names the offending IE (TS 29.274 §8.4), header as {@link #error}. */
    private static Gtpv2Message causeResponse(Gtpv2Message req, int peerTeid, Gtpv2Ie cause) {
        Gtpv2MessageType rsp = switch (req.type()) {
            case CREATE_SESSION_REQUEST -> Gtpv2MessageType.CREATE_SESSION_RESPONSE;
            case MODIFY_BEARER_REQUEST -> Gtpv2MessageType.MODIFY_BEARER_RESPONSE;
            case DELETE_SESSION_REQUEST -> Gtpv2MessageType.DELETE_SESSION_RESPONSE;
            case RELEASE_ACCESS_BEARERS_REQUEST -> Gtpv2MessageType.RELEASE_ACCESS_BEARERS_RESPONSE;
            default -> Gtpv2MessageType.CREATE_SESSION_RESPONSE;
        };
        return new Gtpv2Message(rsp, peerTeid, req.sequence(), req.recovery(), List.of(cause));
    }

    private void send(Gtpv2Message msg, InetSocketAddress peer) {
        RaCommandPort port = gtpRa;
        if (port == null) {
            LOG.warn("SgwcSbb: gtpv2c-ra not injected");
            return;
        }
        port.sendCommand(new SendGtpv2Message(msg, peer));
    }

    public static final class $Concrete extends SgwcSbb {

        private final Map<String, Object> local = new ConcurrentHashMap<>();

        public $Concrete() {
            super();
        }

        public $Concrete(SgwControl sgw) {
            super(sgw);
        }

        @Override public String getImsi() { return str("imsi"); }
        @Override public void setImsi(String v) { put("imsi", v); write("setImsi", String.class, v); }
        @Override public String getApn() { return str("apn"); }
        @Override public void setApn(String v) { put("apn", v); write("setApn", String.class, v); }
        @Override public Integer getS11cTeid() { return i("s11cTeid"); }
        @Override public void setS11cTeid(Integer v) { put("s11cTeid", v); write("setS11cTeid", Integer.class, v); }

        private String str(String key) {
            Object v = local.get(key);
            return v instanceof String s ? s : null;
        }

        private Integer i(String key) {
            Object v = local.get(key);
            return v instanceof Integer n ? n : null;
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
                return SgwcSbb.class.getMethod(name, params);
            } catch (NoSuchMethodException e) {
                throw new IllegalStateException(e);
            }
        }
    }
}