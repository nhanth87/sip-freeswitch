package et.epc.host.sbb;

import com.microjainslee.api.ActivityContextInterface;
import com.microjainslee.api.ProfileFacility;
import com.microjainslee.api.RaCommandPort;
import com.microjainslee.api.SleeEvent;
import com.microjainslee.api.SleeEventHandler;
import com.microjainslee.api.annotations.CmpField;
import com.microjainslee.api.annotations.InjectRa;
import com.microjainslee.api.annotations.SbbAnnotation;
import com.microjainslee.core.CmpBackedSbb;
import et.epc.api.ApnConfig;
import et.epc.api.Fteid;
import et.epc.api.Imsi;
import com.microjainslee.ra.gtpv2c.Gtpv2Ie;
import com.microjainslee.ra.gtpv2c.Gtpv2Ies;
import com.microjainslee.ra.gtpv2c.Gtpv2Message;
import com.microjainslee.ra.gtpv2c.Gtpv2MessageType;
import com.microjainslee.ra.gtpv2c.command.GtpEchoCommand;
import com.microjainslee.ra.gtpv2c.command.SendGtpv2Message;
import com.microjainslee.ra.gtpv2c.event.GtpEchoEvent;
import com.microjainslee.ra.gtpv2c.event.GtpProcedureTimeoutEvent;
import com.microjainslee.ra.gtpv2c.event.Gtpv2MessageEvent;
import com.microjainslee.ra.pfcp.PfcpIe;
import com.microjainslee.ra.pfcp.PfcpIes;
import com.microjainslee.ra.pfcp.PfcpMessage;
import com.microjainslee.ra.pfcp.command.PfcpAssociateCommand;
import com.microjainslee.ra.pfcp.command.SendPfcpMessage;
import com.microjainslee.ra.pfcp.event.PfcpAssociationEvent;
import com.microjainslee.ra.pfcp.event.PfcpHeartbeatEvent;
import com.microjainslee.ra.pfcp.event.PfcpMessageEvent;
import et.epc.pgwc.PgwControl;
import et.epc.profile.ApnProfile;
import et.epc.profile.EpcProfiles;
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
 * GTP-C / PFCP application SBB. UDP, Echo, Association stay on {@code gtpv2c-ra}
 * / {@code pfcp-ra}. CMP holds the live TEID/SEID correlate; Profile is APN only.
 */
@SbbAnnotation(name = "GtpGatewaySbb", vendor = "et.epc", version = "1.0")
public abstract class GtpGatewaySbb extends CmpBackedSbb implements SleeEventHandler {

    private static final Logger LOG = LogManager.getLogger(GtpGatewaySbb.class);

    private final SgwControl sgw;
    private final PgwControl pgw;
    private final ProfileFacility profiles;

    @InjectRa(name = "gtpv2c-ra")
    private volatile RaCommandPort gtpRa;

    @InjectRa(name = "pfcp-ra")
    private volatile RaCommandPort pfcpRa;

    public GtpGatewaySbb() {
        this(null, null, null);
    }

    public GtpGatewaySbb(SgwControl sgw, PgwControl pgw, ProfileFacility profiles) {
        this.sgw = sgw;
        this.pgw = pgw;
        this.profiles = profiles;
        // PFCP-stage completions (Sxa establishment/modification, incl. timer
        // expiry) are pushed to listeners by the controls; register once per
        // control object (entities are pooled, the controls are singletons).
        if (sgw != null && WIRED_CONTROLS.add(sgw)) {
            sgw.addOutcomeListener(this::deliverSgwOutcome);
        }
        if (pgw != null && WIRED_CONTROLS.add(pgw)) {
            pgw.addEstablishListener(this::deliverPgwDirectOutcome);
        }
    }

    private static final java.util.Set<Object> WIRED_CONTROLS =
            java.util.Collections.synchronizedSet(java.util.Collections.newSetFromMap(new java.util.WeakHashMap<>()));

    /** Direct (no {@link PgwS5cProcedure}) S5-C creates waiting on Sxb. */
    private record PendingDirect(Imsi imsi, ApnConfig apn, Gtpv2Message req, InetSocketAddress peer,
                                 Fteid sgwS5c, int ebi) {}

    /** Shared by every pooled entity: the outcome listener is one entity, the request may land on another. */
    private static final Map<Long, PendingDirect> directPending = new ConcurrentHashMap<>();

    /** Port for outcomes delivered to the listening entity, which the container may never have activated. */
    private volatile RaCommandPort outcomePort;

    public GtpGatewaySbb withOutcomePort(RaCommandPort port) {
        this.outcomePort = port;
        return this;
    }

    /** PGW-C S5-C create with Gx in between (two-phase); null = one-step create. */
    private volatile PgwS5cProcedure pgwProcedure;

    public GtpGatewaySbb withPgwProcedure(PgwS5cProcedure procedure) {
        this.pgwProcedure = procedure;
        return this;
    }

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

    @CmpField("pfcpSeid")
    public abstract Long getPfcpSeid();

    @CmpField("pfcpSeid")
    public abstract void setPfcpSeid(Long seid);

    @CmpField("generation")
    public abstract Long getGeneration();

    @CmpField("generation")
    public abstract void setGeneration(Long generation);

    @Override public void sbbCreate() {}
    @Override public void sbbActivate() {}
    @Override public void sbbPassivate() {}
    @Override public void sbbRemove() {}

    @Override
    public void onEvent(SleeEvent event, ActivityContextInterface aci) {
        switch (event) {
            case Gtpv2MessageEvent gtp -> onGtp(gtp);
            case GtpEchoEvent echo -> onGtpEcho(echo);
            case GtpProcedureTimeoutEvent timeout -> onGtpTimeout(timeout);
            case PfcpMessageEvent pfcp -> onPfcp(pfcp);
            case PfcpAssociationEvent assoc -> onPfcpAssociation(assoc);
            case PfcpHeartbeatEvent hb -> onPfcpHeartbeat(hb);
            default -> {}
        }
    }

    private void onGtp(Gtpv2MessageEvent ev) {
        Gtpv2Message msg = ev.message();
        try {
            switch (msg.type()) {
                case CREATE_SESSION_REQUEST -> createSession(ev);
                case CREATE_SESSION_RESPONSE -> s5cResponse(ev);
                case DELETE_SESSION_RESPONSE -> s5cDeleteResponse(ev);
                case MODIFY_BEARER_REQUEST -> modifyBearer(ev);
                case DELETE_SESSION_REQUEST -> deleteSession(ev);
                case RELEASE_ACCESS_BEARERS_REQUEST -> releaseAccessBearers(ev);
                case CREATE_BEARER_REQUEST -> createBearerRequest(ev);
                case CREATE_BEARER_RESPONSE -> createBearerResponse(ev);
                case DELETE_BEARER_REQUEST -> deleteBearerRequest(ev);
                case DELETE_BEARER_RESPONSE -> deleteBearerResponse(ev);
                case DELETE_BEARER_COMMAND -> deleteBearerCommand(ev);
                case DELETE_BEARER_FAILURE_INDICATION -> deleteBearerFailureIndication(ev);
                case DOWNLINK_DATA_NOTIFICATION -> downlinkDataNotification(ev);
                case DOWNLINK_DATA_NOTIFICATION_ACKNOWLEDGE -> {
                    if (sgw != null) {
                        sgw.onDdnAck(msg);
                    } else {
                        LOG.debug("GtpGatewaySbb DDN-Ack seq={}", msg.sequence());
                    }
                }
                default -> LOG.debug("GtpGatewaySbb ignore {}", msg.type());
            }
        } catch (RuntimeException e) {
            Throwable root = e;
            while (root.getCause() != null && root.getCause() != root) {
                root = root.getCause();
            }
            LOG.warn("GtpGatewaySbb {} failed: {}{}", msg.type(), e.toString(),
                    root == e ? "" : " (root: " + root + ")");
            if (msg.type().isRequest()) {
                send(error(msg, peerTeid(msg), GtpcShapes.CAUSE_SYSTEM_FAILURE), ev.peer());
            } else if (msg.type() == Gtpv2MessageType.DELETE_BEARER_COMMAND) {
                // §4.2.5 :309 + Table 7.2.17.2-1/-2: a failed Command is answered by its Failure
                // Indication (Cause M, failed Bearer Contexts M), never by silence.
                send(commandFailure(msg, peerTeid(msg)), ev.peer());
            }
        }
    }

    private void onPfcp(PfcpMessageEvent ev) {
        PfcpMessage msg = ev.message();
        switch (msg.type()) {
            case com.microjainslee.ra.pfcp.PfcpMessageType.SESSION_ESTABLISHMENT_RESPONSE -> {
                boolean handled = false;
                if (sgw != null) {
                    handled |= sgw.onPfcpEstablishmentResponse(msg).isPresent();
                }
                if (pgw != null) {
                    handled |= pgw.onPfcpEstablishmentResponse(msg).isPresent();
                }
                if (!handled) {
                    setPfcpSeid(msg.seid());
                }
            }
            case com.microjainslee.ra.pfcp.PfcpMessageType.SESSION_MODIFICATION_RESPONSE -> {
                // PGW-C first: its dedicated-bearer completion is a precise boolean.
                // SGW-C dedicated/release completions return Optional.empty() by design,
                // so gate on its pending check, not isPresent(); unclaimed responses keep
                // the pre-existing setPfcpSeid fallback.
                boolean handled = pgw != null && pgw.onPfcpModificationResponse(msg);
                if (!handled && sgw != null && sgw.hasPendingPfcpModification(msg.seid())) {
                    sgw.onPfcpModificationResponse(msg);
                    handled = true;
                }
                if (!handled) {
                    setPfcpSeid(msg.seid());
                }
            }
            case com.microjainslee.ra.pfcp.PfcpMessageType.SESSION_DELETION_RESPONSE -> {
                if (pgw != null) {
                    pgw.onPfcpDeletionResponse(msg);
                }
                if (sgw != null) {
                    sgw.onPfcpDeletionResponse(msg);
                }
            }
            case com.microjainslee.ra.pfcp.PfcpMessageType.SESSION_REPORT_REQUEST -> onSessionReport(ev);
            default -> setPfcpSeid(msg.seid());
        }
    }

    /**
     * PFCP Session Report Request routing (TS 29.244 §7.5.5): the PFCP SEID decides which
     * control owns the session (a DLDR or Error Indication from the SGW-U → GTP Downlink Data
     * Notification to the MME, §7.2.11; a usage report from the PGW-U → PCEF via
     * {@code PgwControl}). Each control answers the PFCP Session Report Response itself.
     */
    private void onSessionReport(PfcpMessageEvent ev) {
        PfcpMessage msg = ev.message();
        PfcpIe rt = msg.first(PfcpIe.REPORT_TYPE);
        boolean dldr = rt != null && rt.value().length > 0 && (rt.value()[0] & PfcpIe.REPORT_TYPE_DLDR) != 0;
        boolean erir = rt != null && rt.value().length > 0 && (rt.value()[0] & PfcpIe.REPORT_TYPE_ERIR) != 0;
        if (sgw != null && sgw.ownsSession(msg.seid())
                && (dldr || erir || pgw == null || !pgw.ownsSession(msg.seid()))) {
            sgw.onSessionReport(msg, ev.peer()).ifPresent(d -> send(d.message(), d.mme()));
            return;
        }
        if (pgw != null && pgw.ownsSession(msg.seid())) {
            pgw.onSessionReport(msg, ev.peer());
            return;
        }
        if (sgw != null && (dldr || erir)) {
            sgw.onSessionReport(msg, ev.peer()).ifPresent(d -> send(d.message(), d.mme()));
            return;
        }
        LOG.warn("GtpGatewaySbb SESSION_REPORT_REQUEST seid={} seq={} dldr={} erir={} no route",
                msg.seid(), msg.sequence(), dldr, erir);
        RaCommandPort port = pfcpRa;
        if (port != null) {
            port.sendCommand(new SendPfcpMessage(PfcpMessage.sessionReportResponse(msg.seid(), msg.sequence(),
                    List.of(PfcpIes.cause(65))), ev.peer()));
        }
    }

    /** PFCP-stage SGW-C outcomes (establishment/modification) → GTP answers. */
    private void deliverSgwOutcome(Object outcome) {
        switch (outcome) {
            case SgwControl.CreateOutcome c -> answerCreate(c);
            case SgwControl.ModifyOutcome m -> answerModify(m);
            case SgwControl.DeleteOutcome d -> answerDelete(d);
            case SgwControl.ReleaseAccessOutcome r -> answerReleaseAccess(r);
            default -> {}
        }
    }

    /** Direct S5-C creates (no PgwS5cProcedure) completing on Sxb. */
    private void deliverPgwDirectOutcome(PgwControl.EstablishOutcome outcome) {
        PendingDirect p = directPending.remove(outcome.seid());
        if (p == null) {
            return;
        }
        if (outcome.accepted()) {
            pgw.registerS5c(outcome.result().pgwS5c().teid(),
                    new PgwControl.S5cPeer(p.imsi(), p.apn().apn(), p.ebi(), p.sgwS5c()));
            send(PgwS5cProcedure.response(p.req(), p.sgwS5c(), p.ebi(), outcome.result()), p.peer());
        } else {
            LOG.warn("GtpGatewaySbb direct Sxb failed seid={} pfcpCause={} — S5-C rejected",
                    outcome.seid(), outcome.pfcpCause());
            send(new Gtpv2Message(Gtpv2MessageType.CREATE_SESSION_RESPONSE, p.sgwS5c().teid(),
                    p.req().sequence(), p.req().recovery(), List.of(Gtpv2Ies.cause(73))), p.peer());
        }
    }

    private void onGtpEcho(GtpEchoEvent ev) {
        RaCommandPort port = gtpRa;
        if (port != null && !ev.response()) {
            port.sendCommand(new GtpEchoCommand(ev.peer()));
        }
    }

    private void onPfcpAssociation(PfcpAssociationEvent ev) {
        RaCommandPort port = pfcpRa;
        if (port != null && !ev.associated()) {
            port.sendCommand(new PfcpAssociateCommand(ev.peer()));
        }
    }

    private void onPfcpHeartbeat(PfcpHeartbeatEvent ev) {
        RaCommandPort port = pfcpRa;
        if (port != null && !ev.response()) {
            port.sendCommand(new PfcpAssociateCommand(ev.peer()));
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
            // TS 29.274 Table 7.2.1-2: EPS Bearer ID is mandatory in the Bearer Context to be created.
            send(causeResponse(msg, sender.teid(), GtpcShapes.causeWithOffendingIe(
                    GtpcShapes.CAUSE_MANDATORY_IE_MISSING, Gtpv2Ie.EBI, 0, GtpcShapes.CAUSE_FLAG_BCE)),
                    ev.peer());
            return;
        }
        byte[] qos = GtpcShapes.bearerIe(bearer, GtpcShapes.BEARER_QOS);
        if (qos == null) {
            // TS 29.274 Table 7.2.1-2: Bearer Level QoS is mandatory in the Bearer Context to be created.
            send(causeResponse(msg, sender.teid(), GtpcShapes.causeWithOffendingIe(
                    GtpcShapes.CAUSE_MANDATORY_IE_MISSING, GtpcShapes.BEARER_QOS, 0,
                    GtpcShapes.CAUSE_FLAG_BCE)), ev.peer());
            return;
        }
        if (!GtpcShapes.validEbi(ebi)) {
            // §7.7.8: a reserved EBI value (0-4) is a semantically invalid mandatory IE.
            send(causeResponse(msg, sender.teid(), GtpcShapes.causeWithOffendingIe(
                    GtpcShapes.CAUSE_MANDATORY_IE_INCORRECT, Gtpv2Ie.EBI, 0, GtpcShapes.CAUSE_FLAG_BCE)),
                    ev.peer());
            return;
        }
        Imsi imsi = new Imsi(imsiDigits);
        ApnConfig apn = apnOf(apnName);
        setImsi(imsi.digits());
        setApn(apnName);
        if (sgw != null) {
            // GAP-sgw-pgw blocker 3: the MME's PGW S5/S8 control-plane F-TEID (instance 1)
            // selects the PGW-C for the S5-C leg.
            Fteid pgwS5c = GtpcShapes.fteidAt(msg, 1);
            SgwControl.S11Context s11 = new SgwControl.S11Context(ev.peer(), msg.sequence(), msg.recovery(),
                    sender, ebi, qos, passThrough(msg));
            // §7.2.1: the header TEID tells the SGW whether the MME already knows its S11 tunnel.
            sgw.beginCreateSession(imsi, apn, s11, pgwS5c, msg.teid()).ifPresent(this::answerCreate);
            return;
        }
        if (pgw != null) {
            s5cCreateSession(ev, imsi, apn, sender, ebi);
            return;
        }
        // TS 29.274 §8.4 (:4214): neither SGW-C nor PGW-C role → "Service not supported".
        send(error(msg, sender.teid(), GtpcShapes.CAUSE_SERVICE_NOT_SUPPORTED), ev.peer());
    }

    /**
     * PGW-C server side of S5-C (TS 29.274 §7.2.1-2): the SGW-C's Sender F-TEID (S5-C, instance 0)
     * and its S5/S8-U F-TEID in the Bearer Context; the answer goes to the SGW-C's S5-C TEID.
     */
    private void s5cCreateSession(Gtpv2MessageEvent ev, Imsi imsi, ApnConfig apn, Fteid sgwS5c, int ebi) {
        Gtpv2Message msg = ev.message();
        List<Gtpv2Ie> bearer = GtpcShapes.firstBearer(msg);
        Fteid sgwS5u = GtpcShapes.bearerFteid(bearer, GtpcShapes.IF_S5U_SGW);
        if (sgwS5u == null) {
            // TS 29.274 §7.7.6 (:3685) + Table 7.2.1-2 (:839): the S5/S8-U SGW F-TEID is a
            // conditional IE (instance 2, inside the Bearer Context); its absence is "Conditional
            // IE missing" naming the offending F-TEID, not "Mandatory IE missing".
            send(causeResponse(msg, sgwS5c.teid(), GtpcShapes.causeWithOffendingIe(
                    GtpcShapes.CAUSE_CONDITIONAL_IE_MISSING, Gtpv2Ie.FTEID, 2,
                    GtpcShapes.CAUSE_FLAG_BCE)), ev.peer());
            return;
        }
        if (GtpcShapes.bearerIe(bearer, GtpcShapes.BEARER_QOS) == null) {
            // TS 29.274 Table 7.2.1-2: Bearer Level QoS is mandatory in the Bearer Context to be created.
            send(causeResponse(msg, sgwS5c.teid(), GtpcShapes.causeWithOffendingIe(
                    GtpcShapes.CAUSE_MANDATORY_IE_MISSING, GtpcShapes.BEARER_QOS, 0,
                    GtpcShapes.CAUSE_FLAG_BCE)), ev.peer());
            return;
        }
        PgwS5cProcedure proc = pgwProcedure;
        if (proc != null) {
            // Two-phase with Gx (CCR-I → CCA event → Sxb): never waits here.
            proc.begin(msg, ev.peer(), imsi, apn, sgwS5c, sgwS5u, ebi);
            return;
        }
        // No procedure wired: still two-phase on Sxb (answer on the PFCP outcome).
        // The correlation is registered before the request leaves.
        try {
            pgw.beginCreate(imsi, apn, ebi, sgwS5u,
                    alloc -> directPending.put(alloc.seid(), new PendingDirect(imsi, apn, msg,
                            ev.peer(), sgwS5c, ebi)));
        } catch (RuntimeException e) {
            LOG.warn("GtpGatewaySbb PGW-C beginCreate failed: {}", e.toString());
            send(new Gtpv2Message(Gtpv2MessageType.CREATE_SESSION_RESPONSE, sgwS5c.teid(), msg.sequence(),
                    msg.recovery(), List.of(Gtpv2Ies.cause(73))), ev.peer());
        }
    }

    private void s5cResponse(Gtpv2MessageEvent ev) {
        if (sgw != null) {
            sgw.onS5cCreateResponse(ev.message()).ifPresent(this::answerCreate);
        }
    }

    private void s5cDeleteResponse(Gtpv2MessageEvent ev) {
        if (sgw != null) {
            sgw.onS5cDeleteResponse(ev.message()).ifPresent(this::answerDelete);
        }
    }

    /** T3 × N3 on an S5-C request this SGW-C sent: answer the MME now. */
    private void onGtpTimeout(GtpProcedureTimeoutEvent ev) {
        if (sgw == null) {
            return;
        }
        sgw.onS5cTimeout(ev.sequence()).ifPresent(outcome -> {
            switch (outcome) {
                case SgwControl.CreateOutcome c -> answerCreate(c);
                case SgwControl.DeleteOutcome d -> answerDelete(d);
                default -> {}
            }
        });
    }

    /** S11 Create Session Response (TS 29.274 Table 7.2.2-1), header TEID = MME S11 TEID. */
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
        setPfcpSeid(r.pgw().pfcpSeid());
        setGeneration(1L);
        List<Gtpv2Ie> ies = new java.util.ArrayList<>();
        ies.add(Gtpv2Ies.causeAccepted());
        ies.add(GtpcShapes.fteid(0, r.sgwS11c()));
        ies.add(GtpcShapes.fteid(1, r.pgw().pgwS5c()));
        if (r.ue().ipv4() != null) {
            ies.add(new Gtpv2Ie(Gtpv2Ie.PDN_ADDRESS, 0, Gtpv2Ies.encodePaa(r.ue().ipv4())));
        }
        List<Gtpv2Ie> bearer = new java.util.ArrayList<>();
        bearer.add(GtpcShapes.fteid(0, r.sgwS1u()));
        // TS 29.274 Table 7.2.2-2 (:973): S5/S8-U PGW F-TEID at instance 2 for GTP-based S5/S8
        // during E-UTRAN Initial Attach (interface type 5, §8.22).
        bearer.add(GtpcShapes.fteid(2, r.pgw().pgwS5u()));
        // TS 29.274 Table 7.2.2-2: Bearer Level QoS is relayed only when the PGW modified it.
        if (r.modifiedBearerQos() != null) {
            bearer.add(new Gtpv2Ie(GtpcShapes.BEARER_QOS, 0, r.modifiedBearerQos()));
        }
        ies.add(GtpcShapes.bearerContext(s11.ebi(), GtpcShapes.CAUSE_ACCEPTED, bearer));
        // W3-b: relay PGW PCO (P-CSCF/DNS) verbatim to the MME.
        if (!r.pgw().pco().isEmpty()) {
            ies.add(Gtpv2Ies.pco(r.pgw().pco()));
        }
        send(new Gtpv2Message(Gtpv2MessageType.CREATE_SESSION_RESPONSE, mmeTeid, s11.sequence(),
                s11.recovery(), ies), s11.mme());
    }

    private void answerDelete(SgwControl.DeleteOutcome o) {
        SgwControl.S11Context s11 = o.s11();
        Fteid mme = o.mmeS11() != null ? o.mmeS11() : s11.mmeS11();
        send(new Gtpv2Message(Gtpv2MessageType.DELETE_SESSION_RESPONSE, mme == null ? 0 : mme.teid(),
                s11.sequence(), s11.recovery(), List.of(Gtpv2Ies.cause(o.cause()))), s11.mme());
    }

    private void modifyBearer(Gtpv2MessageEvent ev) {
        Gtpv2Message msg = ev.message();
        int ebi = GtpcShapes.ebi(msg);
        if (ebi < 0) {
            // Table 7.2.7-1: the Bearer Context to be modified carries its EBI (M).
            send(causeResponse(msg, peerTeid(msg), GtpcShapes.causeWithOffendingIe(
                    GtpcShapes.CAUSE_MANDATORY_IE_MISSING, Gtpv2Ie.EBI, 0, GtpcShapes.CAUSE_FLAG_BCE)),
                    ev.peer());
            return;
        }
        if (!GtpcShapes.validEbi(ebi)) {
            send(causeResponse(msg, peerTeid(msg), GtpcShapes.causeWithOffendingIe(
                    GtpcShapes.CAUSE_MANDATORY_IE_INCORRECT, Gtpv2Ie.EBI, 0, GtpcShapes.CAUSE_FLAG_BCE)),
                    ev.peer());
            return;
        }
        if (sgw == null) {
            if (pgw != null) {
                // S5 side (TS 29.274 §8.4 :4209): 64 "Context not found" is only for a message
                // whose TEID-C or EBI is unknown. The PGW-C does not touch S1-U, so a Modify
                // Bearer naming a known S5-C context with a matching EBI is acknowledged.
                PgwControl.S5cPeer peer = pgw.s5cPeer(msg.teid());
                if (peer != null && ebi == peer.ebi()) {
                    send(new Gtpv2Message(Gtpv2MessageType.MODIFY_BEARER_RESPONSE,
                            peer.sgwS5c().teid(), msg.sequence(), msg.recovery(),
                            List.of(Gtpv2Ies.causeAccepted())), ev.peer());
                    return;
                }
            }
            // §5.5.2: no S11 session can resolve the peer TEID; a PGW S5-C context may still
            // name it, else header TEID zero with "Context not found" (unknown TEID-C).
            send(error(msg, peerTeid(msg), GtpcShapes.CAUSE_CONTEXT_NOT_FOUND), ev.peer());
            return;
        }
        Fteid mme = sgw.mmeS11(msg.teid());
        Fteid newEnb = GtpcShapes.bearerFteid(GtpcShapes.firstBearer(msg), GtpcShapes.IF_S1U_ENB);
        if (newEnb == null) {
            // TS 29.274 §7.7.6 (:3685) + Table 7.2.7-2 (:1466): the S1 eNodeB F-TEID is a
            // conditional IE (instance 0, inside the Bearer Context); its absence is "Conditional
            // IE missing" naming the offending F-TEID, not "Mandatory IE missing".
            send(causeResponse(msg, mme == null ? 0 : mme.teid(), GtpcShapes.causeWithOffendingIe(
                    GtpcShapes.CAUSE_CONDITIONAL_IE_MISSING, Gtpv2Ie.FTEID, 0,
                    GtpcShapes.CAUSE_FLAG_BCE)), ev.peer());
            return;
        }
        // Two-phase on Sxa: the Modify Bearer Response follows the PFCP
        // Modification Response (answerModify via the outcome listener).
        SgwControl.S11Context ctx = new SgwControl.S11Context(ev.peer(), msg.sequence(), msg.recovery(),
                mme, ebi, null, List.of());
        try {
            sgw.beginModifyAccessByTeid(msg.teid(), newEnb, ctx);
        } catch (java.util.NoSuchElementException unknown) {
            send(new Gtpv2Message(Gtpv2MessageType.MODIFY_BEARER_RESPONSE, mme == null ? 0 : mme.teid(),
                    msg.sequence(), msg.recovery(), List.of(Gtpv2Ies.cause(GtpcShapes.CAUSE_CONTEXT_NOT_FOUND))),
                    ev.peer());
        } catch (IllegalStateException duplicate) {
            LOG.warn("GtpGatewaySbb Modify Bearer already in flight teid={}: {}",
                    msg.teid(), duplicate.toString());
            send(new Gtpv2Message(Gtpv2MessageType.MODIFY_BEARER_RESPONSE, mme == null ? 0 : mme.teid(),
                    msg.sequence(), msg.recovery(), List.of(Gtpv2Ies.cause(GtpcShapes.CAUSE_SYSTEM_FAILURE))),
                    ev.peer());
        }
    }

    /** Modify Bearer Response (TS 29.274 Table 7.2.8-1) once Sxa answers. */
    private void answerModify(SgwControl.ModifyOutcome o) {
        SgwControl.S11Context s11 = o.s11();
        int mmeTeid = s11.mmeS11() == null ? 0 : s11.mmeS11().teid();
        if (!o.accepted()) {
            send(new Gtpv2Message(Gtpv2MessageType.MODIFY_BEARER_RESPONSE, mmeTeid, s11.sequence(),
                    s11.recovery(), List.of(Gtpv2Ies.cause(o.cause()))), s11.mme());
            return;
        }
        setS11cTeid(o.s11cTeid());
        send(new Gtpv2Message(Gtpv2MessageType.MODIFY_BEARER_RESPONSE, mmeTeid,
                s11.sequence(), s11.recovery(),
                List.of(Gtpv2Ies.causeAccepted(),
                        GtpcShapes.bearerContext(s11.ebi(), GtpcShapes.CAUSE_ACCEPTED,
                                List.of(GtpcShapes.fteid(0, o.sgwS1u()))))),
                s11.mme());
    }

    private void deleteSession(Gtpv2MessageEvent ev) {
        Gtpv2Message msg = ev.message();
        if (sgw != null) {
            int lbi = GtpcShapes.lbi(msg);
            if (lbi >= 0 && !GtpcShapes.validEbi(lbi)) {
                // §7.7.8: reserved LBI value (0-4) is a semantically invalid conditional IE.
                send(causeResponse(msg, peerTeid(msg), GtpcShapes.causeWithOffendingIe(
                        GtpcShapes.CAUSE_MANDATORY_IE_INCORRECT, Gtpv2Ie.EBI, 0, GtpcShapes.CAUSE_FLAG_PCE)),
                        ev.peer());
                return;
            }
            SgwControl.S11Context s11 = new SgwControl.S11Context(ev.peer(), msg.sequence(), msg.recovery(),
                    sgw.mmeS11(msg.teid()), lbi, null, List.of());
            sgw.beginDeleteSession(msg.teid(), s11).ifPresent(this::answerDelete);
            return;
        }
        if (pgw != null) {
            // S5-C Delete Session on the PGW-C: correlated on our S5-C TEID; CCR-T after (§4.5.7).
            PgwControl.S5cPeer known = pgw.s5cPeer(msg.teid());
            int lbi = GtpcShapes.lbi(msg);
            if (known != null && lbi >= 0 && lbi != known.ebi()) {
                LOG.warn("GtpGatewaySbb Delete Session LBI {} does not match S5-C context EBI {} teid=0x{}",
                        lbi, known.ebi(), Integer.toHexString(msg.teid()));
                send(new Gtpv2Message(Gtpv2MessageType.DELETE_SESSION_RESPONSE, known.sgwS5c().teid(),
                        msg.sequence(), msg.recovery(),
                        List.of(Gtpv2Ies.cause(GtpcShapes.CAUSE_CONTEXT_NOT_FOUND))), ev.peer());
                return;
            }
            long chargingId = known == null ? 0L : pgw.chargingId(known.imsi(), known.ebi());
            PgwControl.S5cPeer peer = pgw.deleteByS5cTeid(msg.teid());
            PgwS5cProcedure proc = pgwProcedure;
            if (peer != null && proc != null) {
                proc.terminate(peer.imsi(), peer.apn(), chargingId);
            }
            send(new Gtpv2Message(Gtpv2MessageType.DELETE_SESSION_RESPONSE,
                    peer == null ? 0 : peer.sgwS5c().teid(), msg.sequence(), msg.recovery(),
                    List.of(Gtpv2Ies.cause(peer == null
                            ? GtpcShapes.CAUSE_CONTEXT_NOT_FOUND : GtpcShapes.CAUSE_ACCEPTED))), ev.peer());
            return;
        }
        send(error(msg, 0, GtpcShapes.CAUSE_CONTEXT_NOT_FOUND), ev.peer());
    }

    /** PGW-C → SGW-C Create Bearer Request (S5, TS 29.274 §7.2.3): relay on S11, or "Context not found". */
    private void createBearerRequest(Gtpv2MessageEvent ev) {
        Gtpv2Message msg = ev.message();
        if (sgw == null || !sgw.onS5cCreateBearerRequest(msg)) {
            // §5.5.2 / §8.4: unknown TEID-C → header TEID 0 + "Context not found".
            send(new Gtpv2Message(Gtpv2MessageType.CREATE_BEARER_RESPONSE, 0, msg.sequence(),
                    msg.recovery(), List.of(Gtpv2Ies.cause(GtpcShapes.CAUSE_CONTEXT_NOT_FOUND))), ev.peer());
        }
    }

    /**
     * Create Bearer Response: the SGW-C's S11 response from the MME, else the SGW-C's S5 response
     * at the PGW-C — each control completes the pending whose sequence it owns.
     */
    private void createBearerResponse(Gtpv2MessageEvent ev) {
        Gtpv2Message msg = ev.message();
        boolean handled = sgw != null && sgw.onS11CreateBearerResponse(msg);
        if (!handled && pgw != null) {
            pgw.onCreateBearerResponse(msg);
        }
    }

    /** PGW-C → SGW-C Delete Bearer Request (S5, TS 29.274 §7.2.9.2): relay on S11, or "Context not found". */
    private void deleteBearerRequest(Gtpv2MessageEvent ev) {
        Gtpv2Message msg = ev.message();
        if (sgw == null || !sgw.onS5cDeleteBearerRequest(msg)) {
            send(new Gtpv2Message(Gtpv2MessageType.DELETE_BEARER_RESPONSE, 0, msg.sequence(),
                    msg.recovery(), List.of(Gtpv2Ies.cause(GtpcShapes.CAUSE_CONTEXT_NOT_FOUND))), ev.peer());
        }
    }

    /** Delete Bearer Response: the SGW-C's S11 response from the MME, else the PGW-C's S5 response. */
    private void deleteBearerResponse(Gtpv2MessageEvent ev) {
        Gtpv2Message msg = ev.message();
        boolean handled = sgw != null && sgw.onS11DeleteBearerResponse(msg);
        if (!handled && pgw != null) {
            handled = pgw.onDeleteBearerResponse(msg);
            if (!handled) {
                pgw.onPdnDeleteBearerResponse(msg);
            }
        }
    }

    /**
     * Delete Bearer Command (TS 29.274 §7.2.17.1): the same message type runs on both legs - S11
     * (MME→SGW) and S5/S8 (SGW→PGW) - so the header TEID decides. An S11-C TEID of this SGW-C is
     * the MME's request; anything else is the S5 leg at the PGW-C (in a combined node the SGW's own
     * forwarded Command comes back through the same RA).
     */
    private void deleteBearerCommand(Gtpv2MessageEvent ev) {
        Gtpv2Message msg = ev.message();
        if (sgw != null && sgw.ownsS11Teid(msg.teid())) {
            sgw.onS11DeleteBearerCommand(msg, ev.peer());
            return;
        }
        if (pgw != null && pgw.onDeleteBearerCommand(msg)) {
            return;
        }
        if (sgw != null) {
            // Unknown S11 tunnel: still answer the MME with the Failure Indication.
            sgw.onS11DeleteBearerCommand(msg, ev.peer());
            return;
        }
        LOG.warn("GtpGatewaySbb Delete Bearer Command teid=0x{} seq={} with no SGW-C/PGW-C role",
                Integer.toHexString(msg.teid()), msg.sequence());
    }

    /** Delete Bearer Failure Indication (67): only the SGW-C forwards it to the MME (§7.2.17.2). */
    private void deleteBearerFailureIndication(Gtpv2MessageEvent ev) {
        Gtpv2Message msg = ev.message();
        if (sgw != null && sgw.onS5cDeleteBearerFailureIndication(msg)) {
            return;
        }
        LOG.warn("GtpGatewaySbb Delete Bearer Failure Indication teid=0x{} seq={} not routed",
                Integer.toHexString(msg.teid()), msg.sequence());
    }

    /** IEs the SGW-C carries from S11 onto S5-C (Table 7.2.1-1). */
    private static List<Gtpv2Ie> passThrough(Gtpv2Message msg) {
        List<Gtpv2Ie> out = new java.util.ArrayList<>();
        for (Gtpv2Ie ie : msg.ies()) {
            if (GtpcShapes.S5_PASS_THROUGH.contains(ie.type())) {
                out.add(ie);
            }
        }
        return out;
    }

    /**
     * Release Access Bearers (TS 23.401 §5.3.5 steps 2-3): drop S1-U forwarding, keep S5. Cause 16
     * is answered only after the SGW-U accepts the Sxa Session Modifications; 64 when the S11 TEID
     * is unknown, 72 when a modification is already in flight.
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
            LOG.warn("GtpGatewaySbb Release Access Bearers already in flight teid={}: {}",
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

    private static Gtpv2Message releaseAccessResponse(int teid, int sequence, byte recovery, int cause) {
        return new Gtpv2Message(Gtpv2MessageType.RELEASE_ACCESS_BEARERS_RESPONSE,
                teid, sequence, recovery, List.of(Gtpv2Ies.cause(cause)));
    }

    /** Inbound DDN (176) is odd on an SGW; still ack 177 so the peer is not left hanging. */
    private void downlinkDataNotification(Gtpv2MessageEvent ev) {
        send(new Gtpv2Message(Gtpv2MessageType.DOWNLINK_DATA_NOTIFICATION_ACKNOWLEDGE,
                ev.message().teid(), ev.message().sequence(), ev.message().recovery(),
                List.of(Gtpv2Ies.causeAccepted())), ev.peer());
    }

    private ApnConfig apnOf(String name) {
        if (profiles != null) {
            return EpcProfiles.findApn(profiles, name)
                    .map(GtpGatewaySbb::toApnConfig)
                    .orElseGet(() -> et.epc.api.PcoDefaults.named(name));
        }
        return et.epc.api.PcoDefaults.named(name);
    }

    private static ApnConfig toApnConfig(ApnProfile row) {
        return et.epc.api.PcoDefaults.named(row.getApn());
    }

    /**
     * TS 29.274 §5.5.2: the response header TEID is the requester's control TEID — the value this
     * node advertised to the peer — looked up from the live SGW-C/PGW-C session by our own header
     * TEID, or zero when it is not known. Never {@link Gtpv2Message#teid()}, which is our own TEID,
     * not the peer's. Create Session Requests carry the peer TEID in the Sender F-TEID instead
     * (handled at the call sites, before any session exists).
     */
    private int peerTeid(Gtpv2Message req) {
        if (sgw != null) {
            Fteid mme = sgw.mmeS11(req.teid());
            if (mme != null) {
                return mme.teid();
            }
        }
        if (pgw != null) {
            PgwControl.S5cPeer peer = pgw.s5cPeer(req.teid());
            if (peer != null) {
                return peer.sgwS5c().teid();
            }
        }
        return 0;
    }

    /**
     * Rejection response header: TS 29.274 §5.5.2 (:409 unknown TEID-C -> zero + "Context not
     * found"; :410 protocol error -> peer TEID, or zero with a cause that is not 64).
     */
    private static Gtpv2Message error(Gtpv2Message req, int peerTeid, int cause) {
        Gtpv2MessageType rsp = rejectionType(req.type());
        if (rsp == null) {
            return null;
        }
        return new Gtpv2Message(rsp, peerTeid, req.sequence(), req.recovery(),
                List.of(Gtpv2Ies.cause(cause)));
    }

    /** Rejection whose Cause IE names the offending IE (TS 29.274 §8.4), header as {@link #error}. */
    private static Gtpv2Message causeResponse(Gtpv2Message req, int peerTeid, Gtpv2Ie cause) {
        Gtpv2MessageType rsp = rejectionType(req.type());
        if (rsp == null) {
            return null;
        }
        return new Gtpv2Message(rsp, peerTeid, req.sequence(), req.recovery(), List.of(cause));
    }

    /**
     * TS 29.274 §4.2.5 :309 with Table 7.2.17.2-1/-2: the Failure Indication of a Delete Bearer
     * Command that failed inside this node - Cause and one failed Bearer Context (EBI + Cause) per
     * EBI the Command named. A Command whose Bearer Contexts cannot be read still gets its Cause.
     */
    static Gtpv2Message commandFailure(Gtpv2Message cmd, int peerTeid) {
        List<Gtpv2Ie> ies = new java.util.ArrayList<>();
        ies.add(Gtpv2Ies.cause(GtpcShapes.CAUSE_SYSTEM_FAILURE));
        List<Integer> named;
        try {
            named = GtpcShapes.bearerContextEbis(cmd).stream().distinct().toList();
        } catch (RuntimeException unreadable) {
            named = List.of();
        }
        for (int ebi : named) {
            ies.add(GtpcShapes.bearerContext(ebi, GtpcShapes.CAUSE_SYSTEM_FAILURE, List.of()));
        }
        return new Gtpv2Message(Gtpv2MessageType.DELETE_BEARER_FAILURE_INDICATION, peerTeid,
                cmd.sequence(), cmd.recovery(), ies);
    }

    /**
     * The answer type of a rejected Request (§7.7.6: the Response of the request's type), with
     * §4.2.5 :309 for a Command (its Failure Indication). Null for a type with no answer: the
     * caller sends nothing rather than a response of the wrong type.
     */
    static Gtpv2MessageType rejectionType(Gtpv2MessageType req) {
        return switch (req) {
            case CREATE_SESSION_REQUEST -> Gtpv2MessageType.CREATE_SESSION_RESPONSE;
            case MODIFY_BEARER_REQUEST -> Gtpv2MessageType.MODIFY_BEARER_RESPONSE;
            case DELETE_SESSION_REQUEST -> Gtpv2MessageType.DELETE_SESSION_RESPONSE;
            case RELEASE_ACCESS_BEARERS_REQUEST -> Gtpv2MessageType.RELEASE_ACCESS_BEARERS_RESPONSE;
            case CREATE_BEARER_REQUEST -> Gtpv2MessageType.CREATE_BEARER_RESPONSE;
            case DELETE_BEARER_REQUEST -> Gtpv2MessageType.DELETE_BEARER_RESPONSE;
            // §4.2.5 :309: a failed Command is answered by its Failure Indication.
            case DELETE_BEARER_COMMAND -> Gtpv2MessageType.DELETE_BEARER_FAILURE_INDICATION;
            case DOWNLINK_DATA_NOTIFICATION -> Gtpv2MessageType.DOWNLINK_DATA_NOTIFICATION_ACKNOWLEDGE;
            default -> null;
        };
    }

    private void send(Gtpv2Message msg, InetSocketAddress peer) {
        if (msg == null) {
            LOG.warn("GtpGatewaySbb: no rejection message type for this request; nothing sent");
            return;
        }
        RaCommandPort port = gtpRa != null ? gtpRa : outcomePort;
        if (port == null) {
            LOG.warn("GtpGatewaySbb: gtpv2c-ra not injected");
            return;
        }
        port.sendCommand(new SendGtpv2Message(msg, peer));
    }

    public static final class $Concrete extends GtpGatewaySbb {
        private final Map<String, Object> local = new ConcurrentHashMap<>();

        public $Concrete() {
            super();
        }

        public $Concrete(SgwControl sgw, PgwControl pgw, ProfileFacility profiles) {
            super(sgw, pgw, profiles);
        }

        @Override public String getImsi() { return str("imsi"); }
        @Override public void setImsi(String v) { put("imsi", v); write("setImsi", String.class, v); }
        @Override public String getApn() { return str("apn"); }
        @Override public void setApn(String v) { put("apn", v); write("setApn", String.class, v); }
        @Override public Integer getS11cTeid() { return i("s11cTeid"); }
        @Override public void setS11cTeid(Integer v) { put("s11cTeid", v); write("setS11cTeid", Integer.class, v); }
        @Override public Long getPfcpSeid() { return lng("pfcpSeid"); }
        @Override public void setPfcpSeid(Long v) { put("pfcpSeid", v); write("setPfcpSeid", Long.class, v); }
        @Override public Long getGeneration() { return lng("generation"); }
        @Override public void setGeneration(Long v) { put("generation", v); write("setGeneration", Long.class, v); }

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
                return GtpGatewaySbb.class.getMethod(name, params);
            } catch (NoSuchMethodException e) {
                throw new IllegalStateException(e);
            }
        }
    }
}
