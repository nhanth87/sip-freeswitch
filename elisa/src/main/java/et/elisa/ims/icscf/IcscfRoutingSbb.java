package et.elisa.ims.icscf;

import com.microjainslee.ra.sipservlet.events.SipEvent;
import et.elisa.ims.SipRelay;
import com.microjainslee.api.ActivityContextInterface;
import com.microjainslee.api.RaCommandPort;
import com.microjainslee.api.Sbb;
import com.microjainslee.api.SbbContext;
import com.microjainslee.api.SleeEvent;
import com.microjainslee.api.SleeEventHandler;
import com.microjainslee.api.annotations.InitialEventSelect;
import com.microjainslee.api.annotations.InjectRa;
import com.microjainslee.core.ies.InitialEventSelectCondition;
import com.microjainslee.core.ies.InitialEventSelectResult;
import com.microjainslee.ra.sipservlet.command.SendBye;
import com.microjainslee.ra.sipservlet.command.SendProxyRequest;
import com.microjainslee.ra.sipservlet.command.SendRegister;
import com.microjainslee.ra.sipservlet.command.SendResponse;
import com.microjainslee.ra.sipservlet.command.SipOutboundCommand;
import com.microjainslee.ra.sipservlet.events.SipCancelEvent;
import com.microjainslee.ra.sipservlet.events.SipInfoEvent;
import com.microjainslee.ra.sipservlet.events.SipPrackEvent;
import com.microjainslee.ra.sipservlet.events.SipUpdateEvent;
import com.microjainslee.ra.sipservlet.events.SipAckEvent;
import com.microjainslee.ra.sipservlet.events.SipByeEvent;
import com.microjainslee.ra.sipservlet.events.SipInviteEvent;
import com.microjainslee.ra.sipservlet.events.SipRegisterEvent;
import com.microjainslee.ra.sipservlet.events.SipResponseEvent;
import et.elisa.ims.charging.PChargingVectors;
import et.elisa.ims.config.ImsRoleFlags;
import et.elisa.ims.cx.CxClient;
import et.elisa.ims.cx.CxCodec;
import et.elisa.ims.hss.ImsIdentityKeys;
import et.elisa.ims.reg.InboundSipText;
import et.elisa.ims.reg.SipProxyText;
import et.elisa.ims.scscf.AsDialogRegistry;
import et.elisa.sbbs.SbbConvergence;
import et.elisa.sbbs.SbbEntityLifecycle;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * I-CSCF — Cx UAR on REGISTER, LIR on terminating INVITE (TS 24.229 §5.3.2.1).
 *
 * <p>TS 24.229 §4.1 (docs/3gpp/md/TS_24.229.md:4644-4645) "The I-CSCF shall provide the proxy
 * role": the INVITE it locates is forwarded with the RA's {@code SendProxyRequest} (RFC 3261
 * §16), not re-originated. §5.3.2.1 (docs/3gpp/md/TS_24.229.md:15245-15332) fixes the steps
 * used here: the location query for the user "indicated in or derived from the Request-URI"
 * (step 3), "insert the URI received from the HSS as the topmost Route header field"
 * (step 1 of the forward list) and "forward the request based on the topmost Route header
 * field" (step 4).
 */
public final class IcscfRoutingSbb implements Sbb, SleeEventHandler {

    private static final Logger LOG = LogManager.getLogger(IcscfRoutingSbb.class);

    private final ImsRoleFlags roles;
    private final CxClient cx;

    @InjectRa(name = "sip-servlet-ra")
    private volatile RaCommandPort sipRa;

    /** Frees the dialog/registration entity when its transaction is over (§6.3). */
    private final SbbEntityLifecycle lifecycle = new SbbEntityLifecycle();

    /** Text of the received request for proxy forwarding; {@code null} means not wired. */
    private volatile InboundSipText inboundText;

    /**
     * Peers inside the trust domain ({@code sf.ims.trusted-peers}, comma separated host
     * names, domain suffixes or IPv4 prefixes). Default is the own realm, the value of
     * application.properties; the bootstrap passes the configured one.
     */
    private volatile String trustedPeers = "ims.lab";

    /** Trust-domain decision over {@link #trustedPeers}; rebuilt when the setting changes. */
    private volatile TrustDomain trust;

    public IcscfRoutingSbb withInboundText(InboundSipText text) {
        this.inboundText = text;
        return this;
    }

    public IcscfRoutingSbb withTrustedPeers(String peers) {
        this.trustedPeers = peers;
        this.trust = null;
        return this;
    }

    private TrustDomain trust() {
        TrustDomain t = trust;
        if (t == null) {
            t = new TrustDomain(trustedPeers);
            trust = t;
        }
        return t;
    }

    /**
     * Trust-domain check of a request (TS 24.229 §5.3.1.2, §5.3.2.1A). The peer address is the
     * one the RA delivers: the REGISTER source, else the topmost Via of the event or of the
     * received request text.
     *
     * @return true only when the peer is inside the trust domain; an unknown peer fails closed
     */
    private boolean fromTrustedDomain(SleeEvent event, String procedure) {
        String peer = peerHost(event);
        TrustDomain.Decision decision = trust().of(peer);
        if (decision == TrustDomain.Decision.TRUSTED) {
            return true;
        }
        if (decision == TrustDomain.Decision.UNTRUSTED) {
            LOG.warn("[I-CSCF] {} from untrusted peer {} — 403 (TS 24.229 §5.3.1.2/§5.3.2.1A)",
                    procedure, peer);
        } else {
            // TS 24.229 §5.3.1.2 NOTE 1 points to TS 33.210 for identifying the peer; that
            // mechanism is not implemented and the event carries no source address.
            LOG.error("[I-CSCF] {} from an unknown peer (no source address in the event) — 403",
                    procedure);
        }
        return false;
    }

    /** Peer host of an event: REGISTER source address, else the topmost Via sent-by. */
    private String peerHost(SleeEvent event) {
        return switch (event) {
            case SipRegisterEvent r -> r.receivedHost();
            case SipInviteEvent i -> firstNonNull(viaHost(i.viaHeaders()),
                    viaHost(rawHeader(i.callId(), "INVITE", "Via")));
            case SipResponseEvent r -> viaHost(r.viaHeaders());
            case SipEvent s -> viaHost(rawHeader(s.callId(), s.method(), "Via"));
            default -> null;
        };
    }

    private String rawHeader(String callId, String method, String name) {
        InboundSipText text = inboundText;
        String raw = text == null ? null : text.of(callId, method);
        return raw == null ? null : SipProxyText.header(raw, name);
    }

    /** Sent-by of a Via value ("SIP/2.0/UDP host:port;branch=…" → host:port). */
    static String viaHost(List<String> vias) {
        return vias == null || vias.isEmpty() ? null : viaHost(vias.getFirst());
    }

    static String viaHost(String via) {
        if (via == null || via.isBlank()) {
            return null;
        }
        // "SIP/2.0/UDP host:port;branch=…": the sent-by is the second token, its
        // parameters (branch, received, rport, …) start at the first ';'.
        String[] parts = via.trim().split("\\s+");
        if (parts.length < 2) {
            return null;
        }
        String sentBy = parts[1];
        int semi = sentBy.indexOf(';');
        return semi < 0 ? sentBy : sentBy.substring(0, semi);
    }

    private static String firstNonNull(String a, String b) {
        return a != null ? a : b;
    }


    /** Reachability probe of one SIP hop; runs off the SBB event thread. */
    @FunctionalInterface
    interface HopProbe {
        boolean reachable(String sipUri);
    }

    private static final HopProbe DEFAULT_PROBE = IcscfRoutingSbb::sipHopReachable;
    private volatile HopProbe hopProbe = DEFAULT_PROBE;

    public IcscfRoutingSbb() {
        this(null, null);
    }

    public IcscfRoutingSbb(ImsRoleFlags roles, CxClient cx) {
        this.roles = roles;
        this.cx = cx;
    }

    /** Test seam for the asynchronous peer probe; the probe itself never runs on the event thread. */
    IcscfRoutingSbb withHopProbe(HopProbe probe) {
        this.hopProbe = probe != null ? probe : DEFAULT_PROBE;
        return this;
    }

    @Override public void sbbCreate() {}
    @Override public void sbbActivate() {}
    @Override public void sbbPassivate() {}
    @Override public void sbbRemove() {}

    @Override
    public void setSbbContext(SbbContext ctx) {
        lifecycle.bind(ctx);
    }

    @Override
    public void unsetSbbContext() {
        lifecycle.unbind();
    }

    /**
     * One entity per SIP transaction identity: the Call-ID for INVITE and the in-dialog
     * requests (RFC 3261 §12.2.1.1 tags are not on every event), the address-of-record for
     * REGISTER (RFC 3261 §10.2, registrar identity; the UAR continuation keeps no SBB state,
     * so the entity is freed as soon as the request is handled).
     */
    @InitialEventSelect(name = "icscf-routing")
    public InitialEventSelectResult selectInitialEvent(InitialEventSelectCondition c) {
        String sbb = "IcscfRoutingSbb";
        return switch (c.getEvent()) {
            case SipRegisterEvent e -> SbbConvergence.initial(
                    SbbConvergence.key(sbb, SbbConvergence.REGISTRATION, e.toUri()));
            case SipInviteEvent e -> SbbConvergence.initial(
                    SbbConvergence.key(sbb, SbbConvergence.SIP, e.callId()));
            case SipAckEvent e -> SbbConvergence.continuing(
                    SbbConvergence.key(sbb, SbbConvergence.SIP, e.callId()));
            case SipCancelEvent e -> SbbConvergence.continuing(
                    SbbConvergence.key(sbb, SbbConvergence.SIP, e.callId()));
            case SipPrackEvent e -> SbbConvergence.continuing(
                    SbbConvergence.key(sbb, SbbConvergence.SIP, e.callId()));
            case SipUpdateEvent e -> SbbConvergence.continuing(
                    SbbConvergence.key(sbb, SbbConvergence.SIP, e.callId()));
            case SipInfoEvent e -> SbbConvergence.continuing(
                    SbbConvergence.key(sbb, SbbConvergence.SIP, e.callId()));
            case SipByeEvent e -> SbbConvergence.continuing(
                    SbbConvergence.key(sbb, SbbConvergence.SIP, e.callId()));
            // RFC 3261 §16.7: a response with no matching client transaction MUST still be processed (forwarded
            // statelessly), so a response is initial: it joins the dialog entity of its Call-ID when there is one,
            // else gets its own. The REGISTER entity is gone by then (it is keyed by the AOR and terminal after the
            // REGISTER), and a continuing response was dropped: no 401/200 ever went back to the P-CSCF.
            case SipResponseEvent e -> SbbConvergence.initial(
                    SbbConvergence.key(sbb, SbbConvergence.SIP, e.callId()));
            default -> SbbConvergence.drop();
        };
    }

    @Override
    public void onEvent(SleeEvent event, ActivityContextInterface aci) {
        try {
            switch (event) {
                case SipRegisterEvent e -> onRegister(e);
                case SipInviteEvent e -> onInvite(e);
                case SipAckEvent e -> relay(e);
                case SipCancelEvent e -> onCancel(e);
                case SipPrackEvent e -> relay(e);
                case SipUpdateEvent e -> relay(e);
                case SipInfoEvent e -> relay(e);
                case SipByeEvent e -> onBye(e);
                case SipResponseEvent e -> relay(e);
                default -> {}
            }
        } catch (Throwable t) {
            LOG.error("[I-CSCF] onEvent failed: {}", t.toString(), t);
            return;
        }
        if (isTerminal(event)) {
            lifecycle.remove();
        }
    }

    /**
     * Events after which this entity has nothing left to serve. The REGISTER is forwarded from the Cx callback, which
     * keeps no SBB state. A final response ends its transaction (REGISTER, BYE, CANCEL), and for an INVITE every final
     * response ends the I-CSCF's part, 2xx included: the I-CSCF does not insert Record-Route, and RFC 3261 §16.6 step 4
     * keeps on the path of later requests of the dialog only a proxy that does, so neither the ACK nor the BYE comes
     * back here. Keeping the entity until a BYE left one entity behind per answered call (CscfEntityLeakContainerTest).
     */
    static boolean isTerminal(SleeEvent event) {
        return switch (event) {
            case SipRegisterEvent e -> true;
            case SipByeEvent e -> true;
            case SipResponseEvent e -> e.isFinal() && ("INVITE".equalsIgnoreCase(e.cseqMethod())
                    || "REGISTER".equalsIgnoreCase(e.cseqMethod())
                    || "BYE".equalsIgnoreCase(e.cseqMethod())
                    || "CANCEL".equalsIgnoreCase(e.cseqMethod()));
            default -> false;
        };
    }

    void onRegister(SipRegisterEvent e) {
        if (roles == null || !roles.icscf() || cx == null) {
            return;
        }
        // TS 24.229 §5.3.1.2: verify the REGISTER arrived from a trusted domain first, else 403.
        if (!fromTrustedDomain(e, "REGISTER")) {
            send(new Deps(roles, cx, sipRa, inboundText),
                    new SendResponse(e.callId(), 403, "Forbidden"));
            return;
        }
        Deps d = new Deps(roles, cx, sipRa, inboundText);
        // §5.3.1.2: the private identity is the Authorization username, else the To public
        // identity with scheme, port, URI parameters and To parameters removed.
        String impu = ImsIdentityKeys.publicIdentity(e.toUri());
        String impi = ImsIdentityKeys.privateIdentity(e.authorization(), e.toUri());
        // Cx is asynchronous: the answer event continues this REGISTER transaction.
        cx.uar(impi, impu, e.callId() + ":UAR", a -> onUarAnswer(d, e, impi, impu, a));
    }

    private static void onUarAnswer(Deps d, SipRegisterEvent e, String impi, String impu,
                                    CxClient.CxAnswer a) {
        if (!a.available()) {
            // TS 24.229 §5.3.1.3: the user registration status query cannot be completed.
            LOG.debug("[I-CSCF] UAR not completed callId={} — 480", e.callId());
            send(d, new SendResponse(e.callId(), 480, "Temporarily Unavailable"));
            return;
        }
        if (!CxCodec.uaaSuccess(a.avps())) {
            LOG.warn("[I-CSCF] UAR rejected impi={} impu={} result={}", impi, impu,
                    a.avps().get(CxCodec.RESULT_CODE));
            send(d, new SendResponse(e.callId(), 403, "Forbidden"));
            return;
        }
        String scscf = a.avps().getOrDefault(CxCodec.SERVER_NAME, d.roles().scscfUri());
        LOG.debug("[I-CSCF] UAR ok scscf={} callId={}", scscf, e.callId());
        // Co-located S-CSCF owns AKA REGISTER.
        if (d.roles().scscf()) {
            return;
        }
        // I-only service deploy: Mw REGISTER → home S-CSCF.
        Map<String, List<String>> ext = new LinkedHashMap<>();
        if (e.authorization() != null && !e.authorization().isBlank()) {
            ext.put("Authorization", List.of(e.authorization()));
        }
        if (e.pathHeader() != null && !e.pathHeader().isBlank()) {
            ext.put("Path", List.of(e.pathHeader()));
        }
        // Forwarded unchanged (TS 24.229 §5.3.1.2 step 3): the registrar needs the Require
        // option-tags for its 420 (RFC 3261 §8.2.2.3) and the P-Visited-Network-ID the
        // P-CSCF inserted (§5.2.2.1 step 4); dropping them would make both unreachable.
        if (e.requireOptionTags() != null && !e.requireOptionTags().isEmpty()) {
            ext.put("Require", List.copyOf(e.requireOptionTags()));
        }
        if (e.pVisitedNetworkId() != null && !e.pVisitedNetworkId().isBlank()) {
            ext.put("P-Visited-Network-ID", List.of(e.pVisitedNetworkId()));
        }
        LOG.debug("[I-CSCF] REGISTER -> {} callId={}", scscf, e.callId());
        send(d, new SendRegister(e.callId(), scscf, e.fromUri(), e.toUri(), e.contactUri(),
                e.expires(), ext));
    }

    void onInvite(SipInviteEvent e) {
        if (roles == null || !roles.icscf() || cx == null) {
            return;
        }
        if (e.inDialog()) {
            // RFC 3261 §12.2.1.1/§14: continue the dialog on its stored route set;
            // session-timer and charging headers (RFC 4028, TS 24.229 §5.3) go along.
            Map<String, String> headers = flattened(e.imsHeaders());
            // TS 24.229 §5.3.5: a subsequent request that did not arrive from an entity
            // within the trust domain loses every P-Charging-Vector header field.
            if (trust().of(peerHost(e)) == TrustDomain.Decision.UNTRUSTED
                    && headers.containsKey(PChargingVectors.HEADER)) {
                headers.remove(PChargingVectors.HEADER);
                LOG.debug("[I-CSCF] in-dialog INVITE from untrusted peer: P-Charging-Vector removed");
            }
            send(new com.microjainslee.ra.sipservlet.command.SendReinvite(
                    e.callId(), e.sdpBody(), headers, null));
            return;
        }
        // TS 24.229 §5.3.2.1A: for requests from a non trusted domain, answer 403.
        if (!fromTrustedDomain(e, "INVITE")) {
            send(new Deps(roles, cx, sipRa, inboundText),
                    new SendResponse(e.callId(), 403, "Forbidden"));
            return;
        }
        Deps d = new Deps(roles, cx, sipRa, inboundText);
        String raw = d.inboundText() == null ? null : d.inboundText().of(e.callId(), "INVITE");
        if (raw == null) {
            LOG.error("[I-CSCF] no received INVITE text for callId={} — not forwarded", e.callId());
            send(d, new SendResponse(e.callId(), 500, "Server Internal Error"));
            return;
        }
        // RFC 3261 §16.4 (rfc3261.txt:5343-5349, 5388-5389): restore a Request-URI carried
        // by a strict-router upstream, then drop our own topmost Route header field.
        raw = SipProxyText.restoreStrictRoute(raw, roles.icscfUri());
        if (SipProxyText.topRouteIsOwn(raw, roles.icscfUri())) {
            raw = SipProxyText.removeTopRoute(raw);
        }
        String impu = SipProxyText.requestUri(raw);
        if (impu == null) {
            LOG.error("[I-CSCF] received INVITE without a Request-URI callId={}", e.callId());
            send(d, new SendResponse(e.callId(), 400, "Bad Request"));
            return;
        }
        String received = raw;
        // TS 24.229 §5.3.2.1 step 3: the location query is for the user indicated in or
        // derived from the Request-URI, not for the To header field.
        cx.lir(impu, e.callId() + ":LIR", a -> onLirAnswer(d, e, received, a));
    }

    private static void onLirAnswer(Deps d, SipInviteEvent e, String received, CxClient.CxAnswer a) {
        Map<Integer, String> lia = a.avps();
        LOG.debug("[I-CSCF] INVITE LIR impu={} result={} callId={}", SipProxyText.requestUri(received),
                lia.get(CxCodec.RESULT_CODE), e.callId());
        if (!a.available()) {
            timeout(d, e.callId());
            return;
        }
        if (!CxCodec.liaSuccess(lia)) {
            send(d, new SendResponse(e.callId(), 404, "Not Found"));
            return;
        }
        String scscf = lia.getOrDefault(CxCodec.SERVER_NAME, d.roles().scscfUri());
        LOG.debug("[I-CSCF] LIR ok scscf={} callId={}", scscf, e.callId());
        if (!d.roles().scscf()) {
            Map<String, List<String>> ims = PChargingVectors.copyIms(e.imsHeaders());
            // Preserve UE/P vector; mint only if P hop skipped (direct to I).
            PChargingVectors.ensureInvite(ims, e.callId(), d.roles().realm());
            String out = SipProxyText.setHeader(received, PChargingVectors.HEADER,
                    ims.get(PChargingVectors.HEADER));
            out = SipProxyText.setHeader(out, PChargingVectors.X_ELISA_ICID,
                    ims.get(PChargingVectors.X_ELISA_ICID));
            // TS 24.229 §5.3.2.1 forward list step 1: the S-CSCF URI as the topmost Route.
            if (!AsDialogRegistry.isOwnRoute(SipProxyText.topRoute(out), scscf)) {
                out = SipProxyText.pushRoute(out, ensureLr(scscf));
            }
            // RFC 3261 §16.6 item 6: the RA puts the target into the Request-URI, so the
            // original Request-URI travels as the last Route value for the next hop.
            if (!scscf.equals(SipProxyText.requestUri(out))) {
                out = SipProxyText.pushOriginalRequestUri(out);
            }
            send(d, new SendProxyRequest(e.callId(), out, scscf, false));
        }
    }

    private static String ensureLr(String uri) {
        return SipProxyText.hasParam(uri, "lr") ? uri : uri + ";lr";
    }

    /**
     * No answer to the LIR. TS 24.229 §5.3.2.2 does not name a code for this case, so RFC 3261 §21.5.5 applies:
     * 504, no timely response from a server this one had to ask.
     */
    private static void timeout(Deps d, String callId) {
        LOG.debug("[I-CSCF] Cx unavailable callId={} — 504", callId);
        send(d, new SendResponse(callId, 504, "Server Time-out"));
    }

    /** Immutable continuation state: never the pooled SBB object. */
    private record Deps(ImsRoleFlags roles, CxClient cx, RaCommandPort sipRa,
                         InboundSipText inboundText) {}

    /** Multi-value IMS headers in the single-value form of the RA in-dialog commands. */
    static Map<String, String> flattened(Map<String, List<String>> headers) {
        if (headers == null || headers.isEmpty()) {
            return Map.of();
        }
        Map<String, String> out = new LinkedHashMap<>();
        headers.forEach((name, values) -> {
            if (name != null && values != null && !values.isEmpty()) {
                out.put(name, String.join(", ", values));
            }
        });
        // The route set is the RA's dialog state (RFC 3261 §12.2.1.1).
        out.remove("Route");
        return out;
    }

    /** Not for this node to answer: the other leg does (see {@link SipRelay}). */
    void relay(SipEvent e) {
        if (roles == null || !roles.icscf() || roles.scscf()) {
            return;
        }
        SipOutboundCommand out = SipRelay.of(e);
        if (out != null) {
            send(out);
        }
    }

    /**
     * TS 24.229 §5.3.2.2: with the Cx answer still pending nothing was forwarded yet, so the INVITE ends here.
     * RFC 3261 §9.2: the 487 answers the INVITE transaction, never the CANCEL (the RA answers that with 200).
     */
    void onCancel(SipCancelEvent e) {
        if (roles == null || !roles.icscf() || roles.scscf()) {
            return;
        }
        if (cx != null && cx.abandon(e.callId() + ":LIR")) {
            send(new SendResponse(e.callId(), 487, "Request Terminated", Map.of(), null, "INVITE"));
            return;
        }
        relay(e);
    }

    void onBye(SipByeEvent e) {
        if (roles == null || !roles.icscf() || roles.scscf()) {
            return;
        }
        Deps d = new Deps(roles, cx, sipRa, inboundText);
        send(d, new SendBye(e.callId()));
        String peer = roles.scscfPeerUri();
        if (peer == null || peer.isBlank()) {
            return; // default: one BYE, no second destination
        }
        probeAndRetarget(d, e.callId(), roles.scscfUri(), peer);
    }

    /**
     * The reachability probe runs on a virtual thread with immutable captured state, so a slow or dead
     * S-CSCF hop can never hold an SBB event thread (the connect alone may take 200 ms).
     * Only the explicitly configured {@code sf.ims.scscf.peer-uri} can receive the second BYE; a
     * failed or timed-out probe is logged and never invents another destination.
     */
    private void probeAndRetarget(Deps d, String callId, String home, String peer) {
        HopProbe probe = hopProbe;
        Thread.ofVirtual().name("icscf-hop-probe").start(() -> {
            boolean reachable;
            try {
                reachable = probe.reachable(home);
            } catch (RuntimeException ex) {
                LOG.warn("[I-CSCF] S-CSCF hop probe failed home={} callId={}: {}",
                        home, callId, ex.toString());
                reachable = false;
            }
            if (reachable) {
                LOG.debug("[I-CSCF] S-CSCF hop {} reachable, no peer retarget callId={}", home, callId);
                return;
            }
            LOG.info("[I-CSCF] S-CSCF hop {} unreachable; BYE retargeted to configured peer {} callId={}",
                    home, peer, callId);
            send(d, new SendBye(callId, peer));
        });
    }

    /** Default lab Mw probe: TCP connect to the S-CSCF listen address (not a SIP transaction). */
    static boolean sipHopReachable(String sipUri) {
        if (sipUri == null || sipUri.isBlank()) {
            return false;
        }
        try {
            java.net.URI u = java.net.URI.create(sipUri.trim());
            String host = u.getHost();
            int port = u.getPort() > 0 ? u.getPort() : 5060;
            if (host == null) {
                return false;
            }
            try (java.net.Socket s = new java.net.Socket()) {
                s.connect(new java.net.InetSocketAddress(host, port), 200);
                return true;
            }
        } catch (Exception ex) {
            LOG.debug("[I-CSCF] hop probe {} failed: {}", sipUri, ex.toString());
            return false;
        }
    }

    private void send(SipOutboundCommand cmd) {
        send(new Deps(roles, cx, sipRa, inboundText), cmd);
    }

    private static void send(Deps d, SipOutboundCommand cmd) {
        RaCommandPort p = d.sipRa();
        if (p != null) {
            p.sendCommand(cmd);
        }
    }
}
