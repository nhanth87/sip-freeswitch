package et.elisa.ims.scscf;

import com.microjainslee.ra.sipservlet.events.SipEvent;
import et.elisa.ims.SipRelay;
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
import com.microjainslee.ra.sipservlet.command.SendAck;
import com.microjainslee.ra.sipservlet.command.SendBye;
import com.microjainslee.ra.sipservlet.command.SendInvite;
import com.microjainslee.ra.sipservlet.command.SendReinvite;
import com.microjainslee.ra.sipservlet.command.SendResponse;
import com.microjainslee.ra.sipservlet.command.SipOutboundCommand;
import com.microjainslee.ra.sipservlet.events.SipCancelEvent;
import com.microjainslee.ra.sipservlet.events.SipInfoEvent;
import com.microjainslee.ra.sipservlet.events.SipPrackEvent;
import com.microjainslee.ra.sipservlet.events.SipUpdateEvent;
import com.microjainslee.ra.sipservlet.events.SipAckEvent;
import com.microjainslee.ra.sipservlet.events.SipByeEvent;
import com.microjainslee.ra.sipservlet.events.SipInviteEvent;
import com.microjainslee.ra.sipservlet.events.SipResponseEvent;
import et.elisa.cluster.DialogCheckpoint;
import et.elisa.cmp.DialogCmpPersistence;
import et.elisa.cmp.InviteCmpSnapshot;
import et.elisa.cdr.CdrIngestService;
import et.elisa.ims.charging.OnlineChargingService;
import et.elisa.ims.charging.PChargingVectors;
import et.elisa.ims.config.ImsRoleFlags;
import et.elisa.ims.cx.CxUserData;
import et.elisa.ims.cx.CxUserDataStore;
import et.elisa.ims.hss.HssLiteService;
import et.elisa.ims.mmtel.MmtelService;
import et.elisa.ims.reg.BindingStore;
import et.elisa.ims.reg.SipProxyText;
import et.elisa.logging.SleeEventTrace;
import et.elisa.metrics.SipCpsMetrics;
import et.elisa.persist.ImsBinding;
import et.elisa.persist.ImsSubscriber;
import et.elisa.sbbs.SbbConvergence;
import et.elisa.sbbs.SbbEntityLifecycle;
import java.lang.reflect.Method;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * S-CSCF session — ISC to FreeSWITCH AS/MRF; MT via binding Contact + flow.
 * <p>
 * JAIN SLEE 1.1 §6.5 CMP fields recover app call state after SBB entity death
 * via {@link DialogCmpPersistence} (ISPN → PG). Mid-dialog SendResponse/SendBye
 * after failover uses RA {@code DialogRegistry.restorePortable} primed from
 * checkpoint {@link et.elisa.cluster.SipDialogHa} (lab N–N — not Chronos).
 */
@SbbAnnotation(name = "ScscfInviteSbb", vendor = "et.elisa", version = "1.0")
public abstract class ScscfInviteSbb extends CmpBackedSbb implements SleeEventHandler {

    private static final Logger LOG = LogManager.getLogger(ScscfInviteSbb.class);

    private final ImsRoleFlags roles;
    private final IscAsRouter isc;
    private final BindingStore bindings;
    private final DialogCmpPersistence cmpStore;
    private final SipCpsMetrics metrics;
    private final HssLiteService hss;
    private final OnlineChargingService charging;
    private final MmtelService mmtel;
    private final CdrIngestService cdr;
    private final String nodeId;
    private final String fsNodeId;

    @InjectRa(name = "sip-servlet-ra")
    private volatile RaCommandPort sipRa;

    /** Frees the dialog entity when the call is over (§6.3). */
    private final SbbEntityLifecycle lifecycle = new SbbEntityLifecycle();

    /** MVNO admission: tenantId → may originate (MvnoTenant profile, memory only). */
    private volatile java.util.function.Predicate<String> tenantGate;

    /** Cx SAA profile cache; non-null + remote mode replaces the local HSS reads. */
    private volatile CxUserDataStore cxUserData;

    /** Original dialog identifier records (TS 24.229 §5.4.3.4); null in unit tests that do not need them. */
    private volatile AsDialogRegistry asDialogs;

    public ScscfInviteSbb withTenantGate(java.util.function.Predicate<String> gate) {
        this.tenantGate = gate;
        return this;
    }

    public ScscfInviteSbb withUserDataStore(CxUserDataStore store) {
        this.cxUserData = store;
        return this;
    }

    public ScscfInviteSbb withAsDialogs(AsDialogRegistry registry) {
        this.asDialogs = registry;
        return this;
    }

    public ScscfInviteSbb() {
        this(null, null, null, null, null, null, null, null, null, "elisa-1", "fallback");
    }

    public ScscfInviteSbb(ImsRoleFlags roles, IscAsRouter isc, BindingStore bindings,
                          DialogCmpPersistence cmpStore, SipCpsMetrics metrics, HssLiteService hss,
                          String nodeId, String fsNodeId) {
        this(roles, isc, bindings, cmpStore, metrics, hss, null, null, null, nodeId, fsNodeId);
    }

    public ScscfInviteSbb(ImsRoleFlags roles, IscAsRouter isc, BindingStore bindings,
                          DialogCmpPersistence cmpStore, SipCpsMetrics metrics, HssLiteService hss,
                          OnlineChargingService charging, String nodeId, String fsNodeId) {
        this(roles, isc, bindings, cmpStore, metrics, hss, charging, null, null, nodeId, fsNodeId);
    }

    public ScscfInviteSbb(ImsRoleFlags roles, IscAsRouter isc, BindingStore bindings,
                          DialogCmpPersistence cmpStore, SipCpsMetrics metrics, HssLiteService hss,
                          OnlineChargingService charging, MmtelService mmtel, CdrIngestService cdr,
                          String nodeId, String fsNodeId) {
        this.roles = roles;
        this.isc = isc;
        this.bindings = bindings;
        this.cmpStore = cmpStore;
        this.metrics = metrics;
        this.hss = hss;
        this.charging = charging;
        this.mmtel = mmtel;
        this.cdr = cdr;
        this.nodeId = nodeId;
        this.fsNodeId = fsNodeId;
    }

    // ── JAIN SLEE 1.1 §6.5 CMP ──────────────────────────────────────────

    /**
     * Local mirror of the CMP fields, used when the entity has no container store bound
     * (unit tests) and by the IES temporary instance, which is never a pooled entity.
     * The class is concrete because {@code InitialEventSelectorDispatcher} creates the
     * selector's temporary instance reflectively from the registered SBB class
     * (refs/IES/InitialEventSelectorDispatcher.java:409); an abstract registered class
     * would make every event of this type fail IES and be dropped.
     */
    @CmpField("sipCallId")
    public abstract String getSipCallId();

    @CmpField("sipCallId")
    public abstract void setSipCallId(String sipCallId);

    @CmpField("fsUuid")
    public abstract String getFsUuid();

    @CmpField("fsUuid")
    public abstract void setFsUuid(String fsUuid);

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

    @CmpField("trunkUri")
    public abstract String getTrunkUri();

    @CmpField("trunkUri")
    public abstract void setTrunkUri(String trunkUri);

    @CmpField("peer")
    public abstract String getPeer();

    @CmpField("peer")
    public abstract void setPeer(String peer);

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

    @CmpField("startedAtEpochMs")
    public abstract Long getStartedAtEpochMs();

    @CmpField("startedAtEpochMs")
    public abstract void setStartedAtEpochMs(Long startedAtEpochMs);

    @CmpField("updatedAtEpochMs")
    public abstract Long getUpdatedAtEpochMs();

    @CmpField("updatedAtEpochMs")
    public abstract void setUpdatedAtEpochMs(Long updatedAtEpochMs);

    @Override
    public void sbbCreate() {
        // Entity id bound by container before this; CMP empty until INVITE or restore.
    }

    @Override
    public void sbbActivate() {
        // If entity was passivated with CMP in container store, CmpAccessorInvoker
        // already holds fields. Cluster recovery: restore by sipCallId if set.
        String callId = getSipCallId();
        if (callId != null && !callId.isBlank()) {
            restoreCmp(callId);
        }
    }

    @Override
    public void sbbPassivate() {
        flushCmp();
    }

    @Override
    public void sbbRemove() {
        String callId = getSipCallId();
        if (callId != null && cmpStore != null) {
            cmpStore.remove(callId);
        }
        if (callId != null && asDialogs != null) {
            asDialogs.removeByCallId(callId);
        }
    }

    @Override
    public void sbbStore() {
        cmpPersist();
        flushCmp();
    }

    @Override
    public void setSbbContext(SbbContext ctx) {
        lifecycle.bind(ctx);
    }

    @Override
    public void unsetSbbContext() {
        lifecycle.unbind();
    }

    /**
     * One entity per SIP dialog: the Call-ID is the identity every event of this SBB carries
     * (RFC 3261 §12.2.1.1 also has the two tags, but only the INVITE event exposes one).
     * The INVITE starts the dialog; ACK/BYE/CANCEL/PRACK/UPDATE/INFO and the responses
     * continue it. The entity is removed when the dialog ends (final response).
     */
    @InitialEventSelect(name = "scscf-dialog")
    public InitialEventSelectResult selectInitialEvent(InitialEventSelectCondition c) {
        String callId = SbbConvergence.callId(c.getEvent());
        if (callId == null) {
            return SbbConvergence.drop();
        }
        String key = SbbConvergence.key("ScscfInviteSbb", SbbConvergence.SIP, callId);
        return c.getEvent() instanceof SipInviteEvent
                ? SbbConvergence.initial(key)
                : SbbConvergence.continuing(key);
    }

    @Override
    public void onEvent(SleeEvent event, ActivityContextInterface aci) {
        SleeEventTrace.inSbb("ScscfInviteSbb", event);
        try {
            switch (event) {
                case SipInviteEvent e -> onInvite(e);
                case SipAckEvent e -> onAck(e);
                case SipByeEvent e -> onBye(e);
                case SipCancelEvent e -> relay(e);
                case SipPrackEvent e -> relay(e);
                case SipUpdateEvent e -> relay(e);
                case SipInfoEvent e -> relay(e);
                case SipResponseEvent e -> onResponse(e);
                default -> {}
            }
            SleeEventTrace.outSbb("ScscfInviteSbb", event, null);
        } catch (Throwable t) {
            LOG.error("[S-CSCF] onEvent failed: {}", t.toString(), t);
            SleeEventTrace.outSbb("ScscfInviteSbb", event, "error=" + t.getClass().getSimpleName());
        }
    }

    void onInvite(SipInviteEvent e) {
        if (roles == null || !roles.scscf()) {
            return;
        }
        // Hot store only: a re-INVITE's dialog is in ISPN (DIST_SYNC across S-CSCFs);
        // the PG fallback would cost a SELECT on every fresh Call-ID for nothing.
        String current = getSipCallId();
        if (e.callId() != null && !e.callId().equals(current) && cmpStore != null) {
            cmpStore.loadHot(e.callId()).ifPresent(this::applyCmp);
        }
        // W1-a re-INVITE: never downgrade a live EARLY/CONFIRMED dialog to INVITE
        // (would break recovery policy + startedAt/duration). Refresh checkpoint only.
        // A request carrying our ODi token is not a re-INVITE of this leg: it comes back
        // from the AS (TS 24.229 §5.4.3.4) and must take the terminating part, even if
        // the AS kept the Call-ID.
        String topRoute = AsDialogRegistry.topRoute(e.route() == null ? List.of() : e.route());
        boolean asReturn = AsDialogRegistry.isOwnRoute(topRoute, roles.scscfUri())
                && AsDialogRegistry.isToken(AsDialogRegistry.userOf(topRoute));
        if (!asReturn && !e.inDialog() && e.callId() != null && e.callId().equals(getSipCallId())
                && DialogCheckpoint.STATE_INVITE.equals(getDialogState())) {
            // A retransmitted initial INVITE while the first one is in flight: forwarding
            // it again opened a second far dialog on the same Call-ID (lessons.md § SIP).
            LOG.debug("[S-CSCF] retransmitted INVITE absorbed callId={}", e.callId());
            return;
        }
        if (metrics != null) {
            metrics.onInvite();
        }
        boolean knownDialog = !asReturn
                && e.callId() != null && e.callId().equals(getSipCallId())
                && getTrunkUri() != null
                && (DialogCheckpoint.STATE_EARLY.equals(getDialogState())
                        || DialogCheckpoint.STATE_CONFIRMED.equals(getDialogState()));
        // RFC 3261 §12.2.1.1 + §14: a re-INVITE continues the existing dialog. It must
        // never be routed as a fresh initial INVITE (which opened a second dialog and a
        // second far transaction). SendReinvite uses the stored direction/route set.
        boolean reInvite = !asReturn && (knownDialog || e.inDialog());
        if (reInvite) {
            if (knownDialog) {
                setUpdatedAtEpochMs(Instant.now().toEpochMilli());
                flushCmp();
            }
            // N9: an in-dialog INVITE arriving while the far initial INVITE is still
            // unanswered (dialogState==INVITE, no far response yet) must be answered, not
            // relayed. The RA's buildDialogRequest FAR branch drops a SendReinvite when no
            // far dialog response exists yet, so the UE would otherwise retransmit to timeout.
            // RFC 3261 §14.2 (rfc3261.txt:4905-4909): "A UAS that receives a second INVITE
            // before it sends the final response to a first INVITE with a lower CSeq sequence
            // number on the same dialog MUST return a 500 (Server Internal Error) response to
            // the second INVITE and MUST include a Retry-After header field with a randomly
            // chosen value of between 0 and 10 seconds."
            if (!knownDialog && e.callId() != null && e.callId().equals(getSipCallId())
                    && DialogCheckpoint.STATE_INVITE.equals(getDialogState())) {
                LOG.debug("[S-CSCF] re-INVITE callId={} racing the unanswered far INVITE — 500", e.callId());
                send(new SendResponse(e.callId(), 500, "Server Internal Error",
                        Map.of("Retry-After", Integer.toString(ThreadLocalRandom.current().nextInt(0, 11)))));
                return;
            }
            LOG.debug("[S-CSCF] re-INVITE callId={} on the existing dialog", e.callId());
            send(new SendReinvite(e.callId(), e.sdpBody(), reinviteHeaders(e), null));
            return;
        }
        onInitialInvite(e);
    }

    /**
     * First visit or return from the AS. The topmost Route decides: our own URI with a
     * known ODi token means the request comes back from the AS (TS 24.229 §5.4.3.4),
     * otherwise it is originating (TS 24.229 §5.4.3.2).
     */
    private void onInitialInvite(SipInviteEvent e) {
        List<String> routes = e.route() == null ? List.of() : new ArrayList<>(e.route());
        // RFC 3261 §16.6 item 6 strict-router form (rfc3261.txt:5775-5788): the last Route
        // value carries the original Request-URI of an upstream proxy. It is not a route to
        // visit, so it never goes into a forwarded request.
        routes.removeIf(r -> SipProxyText.hasParam(r, SipProxyText.ORIGINAL_REQUEST_URI_PARAM));
        String top = AsDialogRegistry.topRoute(routes);
        AsDialogRecord odi = null;
        if (AsDialogRegistry.isOwnRoute(top, roles.scscfUri())) {
            routes = AsDialogRegistry.dropTopRoute(routes);
            String token = AsDialogRegistry.userOf(top);
            if (AsDialogRegistry.isToken(token)) {
                odi = asDialogs == null ? null : asDialogs.byToken(token).orElse(null);
                if (odi == null) {
                    // RFC 3261 §21.4.5: the user named in the Request-URI (here the ODi
                    // token in the S-CSCF URI) does not exist, or its record expired.
                    LOG.debug("[S-CSCF] INVITE callId={} unknown or expired ODi token", e.callId());
                    send(new SendResponse(e.callId(), 404, "Not Found"));
                    return;
                }
            }
        }
        if (odi != null) {
            terminatingFromAs(e, odi, routes);
            return;
        }
        originating(e, routes);
    }

    /** TS 24.229 §5.4.3.2: originating request; iFC may send it to the AS. */
    private void originating(SipInviteEvent e, List<String> routes) {
        boolean cxProfileMode = cxUserData != null && cxUserData.remote();
        // A request addressed to a locally registered served user is terminating
        // (TS 24.229 §5.4.3.1): the originating subscription checks do not apply to it.
        boolean calleeRegistered = bindings != null && bindings.findLive(e.toUri()).isPresent();
        CxUserData originator = null;
        if (cxProfileMode) {
            // TS 29.228 / TS 24.229: an originating request needs a registered
            // subscription; the SAA profile is the only source in remote mode.
            originator = cxUserData.find(e.fromUri()).orElse(null);
            if (!calleeRegistered && (originator == null || originator.barred(e.fromUri()))) {
                send(new SendResponse(e.callId(), 403, "Forbidden"));
                LOG.debug("[S-CSCF] INVITE callId={} 403: no usable Cx profile for {}",
                        e.callId(), e.fromUri());
                return;
            }
        }
        String callerTenant = hss == null || cxProfileMode ? null
                : hss.resolveIdentity(e.fromUri()).map(s -> s.tenantId).orElse(null);
        java.util.function.Predicate<String> gate = tenantGate;
        if (callerTenant != null && gate != null && !gate.test(callerTenant)) {
            send(new SendResponse(e.callId(), 403, "Tenant Disabled"));
            LOG.debug("[S-CSCF] INVITE callId={} rejected: tenant {} disabled", e.callId(), callerTenant);
            return;
        }
        String to = e.toUri();
        if (mmtel != null) {
            MmtelService.Decision md = mmtel.evaluate(e.fromUri(), to, false);
            if (md.action() == MmtelService.Action.BARRED) {
                send(new SendResponse(e.callId(), md.sipStatus(), md.reason()));
                return;
            }
            if (md.action() == MmtelService.Action.DIVERT && md.divertUri() != null) {
                to = md.divertUri();
            }
        }
        String ifc = null;
        if (cxProfileMode && originator != null) {
            ifc = originator.ifcJson(e.fromUri());
        } else if (hss != null) {
            ifc = hss.findByImpu(e.fromUri()).map(s -> s.ifcJson).orElse(null);
        }
        boolean mrf = isMrfDestination(to);
        boolean invokeAs = isc != null && (mrf || isc.shouldInvokeAs(ifc));
        String target;
        String nextHop = null;
        List<String> outRoutes = new ArrayList<>(routes);
        String token = null;
        String scscfRoute = null;
        if (invokeAs) {
            String as = isc.asUri();
            if (mrf) {
                // MRF service number: Request-URI stays the AS, as before.
                target = as;
                outRoutes.add(0, "<" + as + ";lr>");
                nextHop = as;
            } else {
                token = asDialogs == null ? null : asDialogs.newToken();
                scscfRoute = token == null ? roles.scscfUri()
                        : AsDialogRegistry.withUserPart(roles.scscfUri(), token);
                // TS 24.229 §5.4.3.2 step 5 a: AS URI topmost, then our own URI with the ODi.
                target = to;
                outRoutes.add(0, "<" + scscfRoute + ";lr>");
                outRoutes.add(0, "<" + as + ";lr>");
                nextHop = as;
            }
        } else if (isc != null && isc.hasBgcf() && looksLikeBreakout(to)) {
            target = isc.bgcfUri();
            nextHop = target;
        } else {
            terminate(e, to, routes, e.fromUri(), null);
            return;
        }
        Map<String, List<String>> ims = outboundHeaders(e, e.fromUri(), null, true);
        String vector = first(PChargingVectors.HEADER, ims);
        String icid = PChargingVectors.extractIcidValue(vector);
        if (icid == null || icid.isBlank()) {
            icid = PChargingVectors.synthesizeIcid(e.callId());
        }
        if (token != null) {
            // TS 24.229 §5.4.3.4: the original dialog information kept per token.
            asDialogs.put(new AsDialogRecord(token, e.callId(), to, e.fromUri(), e.fromUri(),
                    icid, scscfRoute, Instant.now().toEpochMilli()));
        }
        ims.put("Route", outRoutes);
        if (charging != null) {
            OnlineChargingService.Decision d = charging.onInvite(icid, e.callId(), getMsisdn(), to);
            if (d == OnlineChargingService.Decision.REDIRECT_302) {
                send(new SendResponse(e.callId(), 302, "Moved Temporarily"));
                return;
            }
        }
        long now = Instant.now().toEpochMilli();
        applyCmp(new InviteCmpSnapshot(e.callId(), null, msisdnFor(e.fromUri(), to), e.fromUri(), e.toUri(),
                target, null, fsNodeId, nodeId, DialogCheckpoint.STATE_INVITE, now, now));
        flushCmp();
        LOG.debug("[S-CSCF] INVITE callId={} target={} toAs={}", e.callId(), target, invokeAs);
        send(new SendInvite(e.callId(), target, e.fromUri(), e.sdpBody(), ims, nextHop));
    }

    /** The request came back from the AS with our ODi token (TS 24.229 §5.4.3.4). */
    private void terminatingFromAs(SipInviteEvent e, AsDialogRecord odi, List<String> remainingRoutes) {
        String received = e.toUri();
        String saved = odi.savedRequestUri();
        String to = received;
        if (saved != null && !saved.isBlank()) {
            if (sameUri(saved, received)) {
                to = saved;
            } else {
                // TS 24.229 §5.4.3.3 step 3: the Request-URI does not match the saved one
                // (the AS retargeted). Stop the iFC evaluation and route on Request-URI.
                LOG.debug("[S-CSCF] ODi retarget callId={} saved={} received={}",
                        e.callId(), saved, received);
            }
        }
        String caller = odi.callerIdentity() != null ? odi.callerIdentity() : e.fromUri();
        terminate(e, to, remainingRoutes, caller, odi);
    }

    /**
     * TS 24.229 §5.4.3.3 terminating part: Request-URI = registered contact and Route =
     * Path saved at registration, so the INVITE goes through the P-CSCF to the UE.
     */
    private void terminate(SipInviteEvent e, String requestUri, List<String> remainingRoutes,
                           String callerIdentity, AsDialogRecord odi) {
        String to = requestUri;
        Optional<ImsBinding> live = bindings != null ? bindings.findLive(to) : Optional.empty();
        // TS 24.229 §5.4.3.3 step 1: a barred served user identity is rejected with 404.
        String served = to;
        boolean servedBarred = cxUserData != null && cxUserData.remote()
                ? cxUserData.find(served).map(p -> p.barred(served)).orElse(false)
                : hss != null && hss.resolveIdentity(served).map(s -> !s.enabled).orElse(false);
        if (servedBarred) {
            LOG.debug("[S-CSCF] INVITE callId={} barred served user {}", e.callId(), to);
            send(new SendResponse(e.callId(), 404, "Not Found"));
            return;
        }
        if (mmtel != null) {
            MmtelService.Decision md = mmtel.evaluate(callerIdentity, to, true);
            if (md.action() == MmtelService.Action.BARRED) {
                // MMTel (service) barring keeps its own status (603 from the decision);
                // 404 above is only for a barred public user identity (§5.4.3.3 step 1).
                send(new SendResponse(e.callId(), md.sipStatus(), md.reason()));
                return;
            }
            if (md.action() == MmtelService.Action.DIVERT && md.divertUri() != null) {
                to = md.divertUri();
                live = bindings != null ? bindings.findLive(to) : Optional.empty();
            }
        }
        // TS 24.229 §5.4.3.3 step 2/5: the terminating iFC of the served user is evaluated
        // before the request is routed to the contact. A terminating-flag ODi is the return
        // from the terminating AS, so the iFC is not evaluated a second time.
        if (!(odi != null && odi.terminating())) {
            List<String> asChain = terminatingAsChain(to);
            if (!asChain.isEmpty() && asDialogs != null) {
                routeToTerminatingAs(e, to, asChain, callerIdentity, odi);
                return;
            }
        }
        Map<String, List<String>> ims = outboundHeaders(e, callerIdentity,
                odi == null ? null : odi.icid(), true);
        String target = to;
        String nextHop = null;
        List<String> routes = new ArrayList<>(remainingRoutes);
        if (live.isPresent()) {
            ImsBinding b = live.get();
            target = b.contact != null && !b.contact.isBlank() ? b.contact : to;
            List<String> path = BindingStore.pathValues(b.pathHeader);
            if (!path.isEmpty()) {
                // step 10 d: Route = the Path values stored at registration;
                // step 10 b: Request-URI = the registered contact.
                routes = new ArrayList<>(path);
                nextHop = BindingStore.pathHop(path.getFirst());
            }
            // step 10 c
            ims.put("P-Called-Party-ID", List.of(addrSpec(requestUri)));
        } else {
            boolean calleeKnown = cxUserData != null && cxUserData.remote()
                    ? cxUserData.find(to).isPresent()
                    : hss != null && hss.resolveIdentity(to).isPresent();
            if (calleeKnown) {
                send(new SendResponse(e.callId(), 480, "Temporarily Unavailable"));
                LOG.debug("[S-CSCF] INVITE callId={} callee unregistered {}", e.callId(), to);
                return;
            }
            if (isc != null && isc.hasBgcf() && looksLikeBreakout(to)) {
                target = isc.bgcfUri();
                nextHop = target;
            }
        }
        if (routes.isEmpty()) {
            ims.remove("Route");
        } else {
            ims.put("Route", routes);
        }
        long now = Instant.now().toEpochMilli();
        applyCmp(new InviteCmpSnapshot(e.callId(), null, msisdnFor(callerIdentity, to), callerIdentity,
                e.toUri(), target, null, fsNodeId, nodeId, DialogCheckpoint.STATE_INVITE, now, now));
        flushCmp();
        LOG.debug("[S-CSCF] INVITE callId={} terminating target={} nextHop={}",
                e.callId(), target, nextHop);
        send(new SendInvite(e.callId(), target, callerIdentity, e.sdpBody(), ims, nextHop));
    }

    /**
     * Terminating iFC of the served user (TS 24.229 §5.4.3.3 step 2): the explicitly configured
     * ASes only — a subscriber without a terminating iFC is never sent through the default AS.
     */
    private List<String> terminatingAsChain(String to) {
        String ifc = null;
        if (cxUserData != null && cxUserData.remote()) {
            CxUserData p = cxUserData.find(to).orElse(null);
            ifc = p == null ? null : p.ifcJson(to);
        } else if (hss != null) {
            ifc = hss.findByImpu(to).map(s -> s.ifcJson).orElse(null);
        }
        return isc == null ? List.of() : isc.explicitAsChain(ifc);
    }

    /**
     * Route a terminating INVITE to the first terminating AS (TS 24.229 §5.4.3.3 step 5 a): the
     * AS URI topmost, then our own URI carrying a terminating-flag ODi (§5.4.3.4). On return the
     * S-CSCF routes to the registered contact.
     */
    private void routeToTerminatingAs(SipInviteEvent e, String to, List<String> asChain,
                                      String callerIdentity, AsDialogRecord odi) {
        String as = asChain.getFirst();
        String token = asDialogs.newToken();
        String scscfRoute = AsDialogRegistry.withUserPart(roles.scscfUri(), token);
        String icid = odi != null && odi.icid() != null && !odi.icid().isBlank()
                ? odi.icid() : PChargingVectors.synthesizeIcid(e.callId());
        asDialogs.put(new AsDialogRecord(token, e.callId(), to, to, callerIdentity, icid,
                scscfRoute, Instant.now().toEpochMilli(), true));
        Map<String, List<String>> ims = outboundHeaders(e, callerIdentity, icid, true);
        List<String> routes = new ArrayList<>();
        routes.add("<" + as + ";lr>");
        routes.add("<" + scscfRoute + ";lr>");
        ims.put("Route", routes);
        LOG.debug("[S-CSCF] INVITE callId={} terminating AS {} for {}", e.callId(), as, to);
        send(new SendInvite(e.callId(), to, callerIdentity, e.sdpBody(), ims, as));
    }

    /**
     * IMS headers of a re-INVITE, flattened to the single-value form the RA command
     * takes. RFC 4028 §7.4 keeps Session-Expires/Min-SE across a re-INVITE; the rest
     * (P-Charging-Vector, Privacy, ...) are the ones TS 24.229 §5.4.3.2 requires the
     * S-CSCF to forward.
     */
    private static Map<String, String> reinviteHeaders(SipInviteEvent e) {
        Map<String, List<String>> ims = e.imsHeaders();
        if (ims == null || ims.isEmpty()) {
            return Map.of();
        }
        Map<String, String> out = new java.util.LinkedHashMap<>();
        ims.forEach((name, values) -> {
            if (name != null && values != null && !values.isEmpty()) {
                out.put(name, String.join(", ", values));
            }
        });
        // The route set is the RA's dialog state (RFC 3261 §12.2.1.1); an inbound
        // Route must not be added a second time.
        out.remove("Route");
        return out;
    }

    /** Outbound IMS headers of a request this S-CSCF sends. */
    private Map<String, List<String>> outboundHeaders(SipInviteEvent e, String callerIdentity,
                                                      String icidOverride, boolean initial) {
        Map<String, List<String>> ims = PChargingVectors.copyIms(e.imsHeaders());
        // TS 24.229 §5.4.3.2 step 1 b: the served user is taken from the P-Asserted-Identity the
        // P-CSCF asserted. The From header field is never turned into one (TS 24.229 §4.4.2,
        // TS 33.203 §Q.2): a missing PAI stays missing.
        if (mmtel != null && initial) {
            mmtel.applyPrivacy(ims, callerIdentity);
        }
        ims.put("X-Elisa-Sip-Call-Id", List.of(e.callId()));
        ims.put("X-Elisa-Cscf-Role", List.of("S"));
        String realm = roles.realm() != null ? roles.realm() : "ims.lab";
        String icid = PChargingVectors.ensureInvite(ims, e.callId(), realm);
        if (icidOverride != null && !icidOverride.isBlank()) {
            String current = PChargingVectors.extractIcidValue(first(PChargingVectors.HEADER, ims));
            if (current == null || current.isBlank()) {
                ims.put(PChargingVectors.HEADER,
                        List.of("icid-value=" + icidOverride + ";orig-ioi=" + realm));
                icid = icidOverride;
            }
        }
        ims.put(PChargingVectors.X_ELISA_ICID, List.of(icid));
        if (initial) {
            if (cxUserData != null && cxUserData.remote()) {
                CxUserData p = cxUserData.find(e.fromUri()).orElse(null);
                if (p != null) {
                    if (p.privateId() != null && !p.privateId().isBlank()) {
                        ims.put("X-Elisa-Impi", List.of(p.privateId()));
                    }
                    if (p.primaryImpu() != null && !p.primaryImpu().isBlank()) {
                        ims.put("X-Elisa-Impu", List.of(p.primaryImpu()));
                    }
                }
            } else if (hss != null) {
                hss.resolveIdentity(e.fromUri()).ifPresent(s -> {
                    if (s.impi != null && !s.impi.isBlank()) {
                        ims.put("X-Elisa-Impi", List.of(s.impi));
                    }
                    if (s.impu != null && !s.impu.isBlank()) {
                        ims.put("X-Elisa-Impu", List.of(s.impu));
                    }
                });
            }
        }
        return ims;
    }

    private String msisdnFor(String caller, String callee) {
        if (cxUserData != null && cxUserData.remote()) {
            return cxUserData.find(caller).flatMap(CxUserData::msisdnOpt).orElse(null);
        }
        if (hss == null) {
            return null;
        }
        return hss.resolveIdentity(caller).map(s -> s.msisdn != null ? s.msisdn : s.directoryUserId())
                .or(() -> hss.resolveIdentity(callee)
                        .map(s -> s.msisdn != null ? s.msisdn : s.directoryUserId()))
                .orElse(null);
    }

    private static String first(String name, Map<String, List<String>> headers) {
        List<String> values = headers == null ? null : headers.get(name);
        return values == null || values.isEmpty() ? null : values.getFirst();
    }

    private static String addrSpec(String uri) {
        String s = uri == null ? "" : uri.trim();
        if (s.isEmpty()) {
            return "<>";
        }
        return s.startsWith("<") ? s : "<" + s + ">";
    }

    private static boolean sameUri(String a, String b) {
        return canonicalUri(a).equalsIgnoreCase(canonicalUri(b));
    }

    private static String canonicalUri(String uri) {
        if (uri == null) {
            return "";
        }
        String s = uri.trim();
        if (s.startsWith("<") && s.endsWith(">")) {
            s = s.substring(1, s.length() - 1);
        }
        int semi = s.indexOf(';');
        if (semi > 0) {
            s = s.substring(0, semi);
        }
        // TS 24.229 §5.4.3.3 step 3: the canonical form also unescapes escaped characters.
        return unescape(s);
    }

    private static String unescape(String s) {
        if (s.indexOf('%') < 0) {
            return s;
        }
        StringBuilder out = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '%' && i + 2 < s.length()) {
                int hi = Character.digit(s.charAt(i + 1), 16);
                int lo = Character.digit(s.charAt(i + 2), 16);
                if (hi >= 0 && lo >= 0) {
                    out.append((char) ((hi << 4) + lo));
                    i += 2;
                    continue;
                }
            }
            out.append(c);
        }
        return out.toString();
    }

    /** Lab MRF: sip:1000@… still ISC to FreeSWITCH. A-B users use registered Contact. */
    static boolean isMrfDestination(String uri) {
        String user = et.elisa.ims.hss.ImsIdentityKeys.userPart(uri);
        return "1000".equals(user);
    }

    /**
     * RFC 3261 §17.2.1: an ACK for a non-2xx final response belongs to the server
     * transaction (the RA absorbs it, {@code DialogRegistry.acksNon2xx}); only the
     * ACK of a 2xx reaches the SBB and it is forwarded with {@link SendAck}.
     */
    void onAck(SipAckEvent e) {
        send(new SendAck(e.callId()));
        // W1-a: checkpoint ACK-time HA (cseq/tags from RA registry) while CONFIRMED.
        ensureCmpLoaded(e.callId());
        if (e.callId() != null && e.callId().equals(getSipCallId())) {
            setUpdatedAtEpochMs(Instant.now().toEpochMilli());
            flushCmp();
        }
    }

    /** Not for this node to answer: the other leg does (see {@link SipRelay}). */
    private void relay(SipEvent e) {
        SipOutboundCommand out = SipRelay.of(e);
        if (out != null) {
            send(out);
        }
    }

    void onBye(SipByeEvent e) {
        ensureCmpLoaded(e.callId());
        if (e.callId() != null && e.callId().equals(getSipCallId())
                && DialogCheckpoint.STATE_TERMINATED.equals(getDialogState())) {
            return; // already relayed, the answer is on its way
        }
        if (cmpStore != null && !inDialog(e.callId())) {
            // RFC 3261 §12.2.2: a BYE that matches no dialog gets 481 and nothing else. Treating it as a
            // call to tear down sent a BYE to the "far leg" — the UA itself — retransmitted on Timer E
            // and re-sent for every retransmission of the stray BYE (BYE ping-pong). A BYE for a dialog
            // that just ended is a retransmission: answer it again, never re-send our BYE.
            boolean retransmission = cmpStore.endedRecently(e.callId());
            send(retransmission
                    ? new SendResponse(e.callId(), 200, "OK")
                    : new SendResponse(e.callId(), 481, "Call/Transaction Does Not Exist"));
            // A BYE for no live dialog leaves nothing to serve: free the stale entity.
            lifecycle.remove();
            return;
        }
        if (metrics != null) {
            metrics.onDialogEnd();
        }
        Integer dur = null;
        Long started = getStartedAtEpochMs();
        if (started != null && started > 0) {
            dur = (int) Math.max(0L, (Instant.now().toEpochMilli() - started) / 1000L);
        }
        if (charging != null) {
            charging.onHangup(null, e.callId(), getMsisdn(), getToUri(), dur);
        }
        emitSipDialogCdr(e.callId(), dur);
        // The stored dialog goes with the 2xx to this BYE (TS 24.229 §5.4.5.2), see onResponse. Until then only
        // this entity knows about the release: if the node dies, the UA's retransmission finds the dialog again.
        setDialogState(DialogCheckpoint.STATE_TERMINATED);
        relay(e);
    }

    /** This entity holds the dialog of {@code callId} and it is not terminated. */
    private boolean inDialog(String callId) {
        return callId != null && callId.equals(getSipCallId())
                && !DialogCheckpoint.STATE_TERMINATED.equals(getDialogState());
    }

    private void emitSipDialogCdr(String callId, Integer dur) {
        if (cdr == null || callId == null) {
            return;
        }
        try {
            String from = getFromUri();
            String to = getToUri();
            String msisdn = getMsisdn();
            String impi = null;
            String impu = null;
            CxUserDataStore store = cxUserData;
            if (store != null && store.remote()) {
                CxUserData p = from == null ? null : store.find(from).orElse(null);
                if (p != null) {
                    impi = p.privateId();
                    impu = p.primaryImpu();
                }
            } else if (hss != null && from != null) {
                ImsSubscriber s = hss.resolveIdentity(from).orElse(null);
                if (s != null) {
                    impi = s.impi;
                    impu = s.impu;
                }
            }
            String icid = PChargingVectors.synthesizeIcid(callId);
            String realm = roles != null && roles.realm() != null ? roles.realm() : "ims.lab";
            String vector = "icid-value=" + icid + ";orig-ioi=" + realm;
            cdr.ingestSipDialogEndAsync(callId, from, to, msisdn, icid, vector, impi, impu, "S", dur);
        } catch (Throwable t) {
            LOG.warn("[S-CSCF] SIP dialog CDR soft-fail callId={}: {}", callId, t.toString());
        }
    }

    /** tel:+E.164 or bare E.164 → BGCF candidate. */
    public static boolean looksLikeBreakout(String uri) {
        if (uri == null || uri.isBlank()) {
            return false;
        }
        String s = uri.trim().toLowerCase(Locale.ROOT);
        if (s.startsWith("tel:")) {
            return true;
        }
        String user = s;
        if (s.startsWith("sip:")) {
            user = s.substring(4);
            int at = user.indexOf('@');
            if (at > 0) {
                user = user.substring(0, at);
            }
        }
        if (user.startsWith("+")) {
            user = user.substring(1);
        }
        if (user.length() < 8 || user.length() > 15) {
            return false;
        }
        for (int i = 0; i < user.length(); i++) {
            if (!Character.isDigit(user.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    void onResponse(SipResponseEvent e) {
        ensureCmpLoaded(e.callId());
        if (getSipCallId() == null) {
            // Dialog already torn down (onBye answered the UE locally and cleared CMP):
            // this is FreeSWITCH's 100/200 to the BYE we sent. Relaying it would hand
            // the UE a stray/duplicate response on its finished BYE transaction.
            LOG.debug("[S-CSCF] RESPONSE {} for ended dialog callId={} absorbed", e.statusCode(), e.callId());
            if (e.isFinal()) {
                // Nothing is left to restore for it: free the entity too.
                lifecycle.remove();
            }
            return;
        }
        String state = getDialogState();
        if ("BYE".equals(e.cseqMethod())) {
            relay(e);
            if (e.isFinal()) { // RFC 3261 §15.1.1: the session is over whatever the final answer is, 408 and 481 included
                forgetDialog(e.callId());
                lifecycle.remove();
            }
            return;
        }
        if ("INVITE".equals(e.cseqMethod()) && !DialogCheckpoint.STATE_CONFIRMED.equals(state)
                && !DialogCheckpoint.STATE_TERMINATED.equals(state)) {
            if (e.isSuccess()) {
                setDialogState(DialogCheckpoint.STATE_CONFIRMED);
                setUpdatedAtEpochMs(Instant.now().toEpochMilli());
                flushCmp();
                if (charging != null) {
                    charging.onConfirmed(null, e.callId(), getMsisdn());
                }
            } else if (e.isFinal()) {
                relay(e);
                forgetDialog(e.callId());
                lifecycle.remove();
                return;
            } else if (e.statusCode() > 100 && !DialogCheckpoint.STATE_EARLY.equals(state)) {
                setDialogState(DialogCheckpoint.STATE_EARLY);
                setUpdatedAtEpochMs(Instant.now().toEpochMilli());
                flushCmp();
            }
        }
        // Everything else (re-INVITE, PRACK, UPDATE, INFO) leaves the dialog as it is, refused or not (§14.1).
        relay(e);
    }

    private void forgetDialog(String callId) {
        if (cmpStore != null) {
            cmpStore.remove(callId);
        }
        if (asDialogs != null) {
            asDialogs.removeByCallId(callId);
        }
        clearLocalCmp();
    }

    /**
     * Simulate SBB death → recreate: wipe local CMP and reload from ISPN/PG.
     * @return true when a live checkpoint was restored
     */
    public boolean recoverAfterFailure(String sipCallId) {
        clearLocalCmp();
        return restoreCmp(sipCallId);
    }

    /** @return true when CMP was populated from durable store */
    public boolean restoreCmp(String sipCallId) {
        if (cmpStore == null || sipCallId == null) {
            return false;
        }
        return cmpStore.load(sipCallId).map(snap -> {
            applyCmp(snap);
            LOG.debug("[S-CSCF] CMP restored callId={} state={}", sipCallId, snap.dialogState());
            return true;
        }).orElse(false);
    }

    public InviteCmpSnapshot snapshotCmp() {
        Long started = getStartedAtEpochMs();
        Long updated = getUpdatedAtEpochMs();
        return new InviteCmpSnapshot(
                getSipCallId(),
                getFsUuid(),
                getMsisdn(),
                getFromUri(),
                getToUri(),
                getTrunkUri(),
                getPeer(),
                getFsNodeId(),
                getElisaNodeId(),
                getDialogState(),
                started == null ? 0L : started,
                updated == null ? 0L : updated);
    }

    void linkFsUuid(String fsUuid, String msisdn) {
        if (fsUuid == null) {
            return;
        }
        setFsUuid(fsUuid);
        if (msisdn != null) {
            setMsisdn(msisdn);
        }
        setUpdatedAtEpochMs(Instant.now().toEpochMilli());
        flushCmp();
    }

    private void ensureCmpLoaded(String callId) {
        if (callId == null) {
            return;
        }
        String current = getSipCallId();
        if (current == null || current.isBlank() || !callId.equals(current)) {
            restoreCmp(callId);
        }
    }

    private void applyCmp(InviteCmpSnapshot snap) {
        if (snap == null) {
            return;
        }
        setSipCallId(snap.sipCallId());
        setFsUuid(snap.fsUuid());
        setMsisdn(snap.msisdn());
        setFromUri(snap.fromUri());
        setToUri(snap.toUri());
        setTrunkUri(snap.trunkUri());
        setPeer(snap.peer());
        setFsNodeId(snap.fsNodeId() != null ? snap.fsNodeId() : fsNodeId);
        setElisaNodeId(snap.elisaNodeId() != null ? snap.elisaNodeId() : nodeId);
        setDialogState(snap.dialogState());
        setStartedAtEpochMs(snap.startedAtEpochMs());
        setUpdatedAtEpochMs(snap.updatedAtEpochMs());
    }

    private void flushCmp() {
        if (cmpStore == null) {
            return;
        }
        String callId = getSipCallId();
        if (callId == null || callId.isBlank()) {
            return;
        }
        cmpStore.save(snapshotCmp());
    }

    private void clearLocalCmp() {
        setSipCallId(null);
        setFsUuid(null);
        setMsisdn(null);
        setFromUri(null);
        setToUri(null);
        setTrunkUri(null);
        setPeer(null);
        setFsNodeId(null);
        setElisaNodeId(null);
        setDialogState(null);
        setStartedAtEpochMs(null);
        setUpdatedAtEpochMs(null);
    }

    private void send(SipOutboundCommand cmd) {
        RaCommandPort p = sipRa;
        if (p != null) {
            p.sendCommand(cmd);
            return;
        }
        LOG.warn("[S-CSCF] sipRa not injected — dropped {}", cmd.getClass().getSimpleName());
    }

    // ── $Concrete (micro-jainslee CMP pattern) ──────────────────────────

    /**
     * The concrete SBB class of this SBB component: the role the SLEE-generated class plays in JAIN SLEE, here
     * written by hand. It implements the CMP accessors and is the type ElisaBootstrap registers, so the container
     * instantiates it for real entities and for the temporary instance of the initial event selector. The abstract
     * class above stays out of reach of the container's auto-deploy (it cannot be instantiated).
     */
    public static final class $Concrete extends ScscfInviteSbb {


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
                // Unit tests / unbound entity — local map is enough; dual store via DialogCmpPersistence.
            }
        }

        private static String cap(String field) {
            return Character.toUpperCase(field.charAt(0)) + field.substring(1);
        }

        private static Method method(String name, Class<?>... params) {
            try {
                return ScscfInviteSbb.class.getMethod(name, params);
            } catch (NoSuchMethodException e) {
                throw new IllegalStateException(e);
            }
        }


        public $Concrete() {
            super();
        }

        public $Concrete(ImsRoleFlags roles, IscAsRouter isc, BindingStore bindings,
                         DialogCmpPersistence cmpStore, SipCpsMetrics metrics, HssLiteService hss,
                         String nodeId, String fsNodeId) {
            super(roles, isc, bindings, cmpStore, metrics, hss, null, null, null, nodeId, fsNodeId);
        }

        public $Concrete(ImsRoleFlags roles, IscAsRouter isc, BindingStore bindings,
                         DialogCmpPersistence cmpStore, SipCpsMetrics metrics, HssLiteService hss,
                         OnlineChargingService charging, String nodeId, String fsNodeId) {
            super(roles, isc, bindings, cmpStore, metrics, hss, charging, null, null, nodeId, fsNodeId);
        }

        public $Concrete(ImsRoleFlags roles, IscAsRouter isc, BindingStore bindings,
                         DialogCmpPersistence cmpStore, SipCpsMetrics metrics, HssLiteService hss,
                         OnlineChargingService charging, MmtelService mmtel, CdrIngestService cdr,
                         String nodeId, String fsNodeId) {
            super(roles, isc, bindings, cmpStore, metrics, hss, charging, mmtel, cdr, nodeId, fsNodeId);
        }

        /** Declared here: the IES dispatcher looks only at the declared methods of the registered type. */
        @Override
        @InitialEventSelect(name = "scscf-dialog")
        public InitialEventSelectResult selectInitialEvent(InitialEventSelectCondition c) {
            return super.selectInitialEvent(c);
        }

        @Override public String getSipCallId() { return str("sipCallId"); }
        @Override public void setSipCallId(String sipCallId) { put("sipCallId", sipCallId); write("setSipCallId", String.class, sipCallId); }
        @Override public String getFsUuid() { return str("fsUuid"); }
        @Override public void setFsUuid(String fsUuid) { put("fsUuid", fsUuid); write("setFsUuid", String.class, fsUuid); }
        @Override public String getMsisdn() { return str("msisdn"); }
        @Override public void setMsisdn(String msisdn) { put("msisdn", msisdn); write("setMsisdn", String.class, msisdn); }
        @Override public String getFromUri() { return str("fromUri"); }
        @Override public void setFromUri(String fromUri) { put("fromUri", fromUri); write("setFromUri", String.class, fromUri); }
        @Override public String getToUri() { return str("toUri"); }
        @Override public void setToUri(String toUri) { put("toUri", toUri); write("setToUri", String.class, toUri); }
        @Override public String getTrunkUri() { return str("trunkUri"); }
        @Override public void setTrunkUri(String trunkUri) { put("trunkUri", trunkUri); write("setTrunkUri", String.class, trunkUri); }
        @Override public String getPeer() { return str("peer"); }
        @Override public void setPeer(String peer) { put("peer", peer); write("setPeer", String.class, peer); }
        @Override public String getFsNodeId() { return str("fsNodeId"); }
        @Override public void setFsNodeId(String fsNodeId) { put("fsNodeId", fsNodeId); write("setFsNodeId", String.class, fsNodeId); }
        @Override public String getElisaNodeId() { return str("elisaNodeId"); }
        @Override public void setElisaNodeId(String elisaNodeId) { put("elisaNodeId", elisaNodeId); write("setElisaNodeId", String.class, elisaNodeId); }
        @Override public String getDialogState() { return str("dialogState"); }
        @Override public void setDialogState(String dialogState) { put("dialogState", dialogState); write("setDialogState", String.class, dialogState); }
        @Override public Long getStartedAtEpochMs() { return lng("startedAtEpochMs"); }
        @Override public void setStartedAtEpochMs(Long startedAtEpochMs) { put("startedAtEpochMs", startedAtEpochMs); write("setStartedAtEpochMs", Long.class, startedAtEpochMs); }
        @Override public Long getUpdatedAtEpochMs() { return lng("updatedAtEpochMs"); }
        @Override public void setUpdatedAtEpochMs(Long updatedAtEpochMs) { put("updatedAtEpochMs", updatedAtEpochMs); write("setUpdatedAtEpochMs", Long.class, updatedAtEpochMs); }
    }
}
