package et.elisa.ims.pcscf;

import com.microjainslee.ra.diameter.events.DiameterAnswerEvent;
import com.microjainslee.ra.diameter.events.DiameterEvent;
import com.microjainslee.ra.diameter.events.DiameterRequestEvent;
import com.microjainslee.ra.diameter.events.DiameterTimeoutEvent;
import com.microjainslee.ra.sipservlet.events.SipEvent;
import et.elisa.ims.SipRelay;
import et.elisa.ims.rx.RxCallCoordinator;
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
import com.microjainslee.ra.sipservlet.command.SendInvite;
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
import et.elisa.ims.aka.AkaMd5;
import et.elisa.ims.charging.PChargingVectors;
import et.elisa.ims.config.ImsRoleFlags;
import et.elisa.ims.digest.SipDigestAuth;
import et.elisa.ims.gm.GmSecurityService;
import et.elisa.ims.hss.ImsIdentityKeys;
import et.elisa.ims.reg.BindingStore;
import et.elisa.ims.reg.InboundSipText;
import et.elisa.ims.reg.SipProxyText;
import et.elisa.ims.scscf.AsDialogRegistry;
import et.elisa.logging.SleeEventTrace;
import et.elisa.metrics.SipCpsMetrics;
import et.elisa.persist.ImsBinding;
import et.elisa.sbbs.SbbConvergence;
import et.elisa.sbbs.SbbEntityLifecycle;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.UnaryOperator;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * P-CSCF Gm — proxy behaviour of TS 24.229 §5.2: Path on REGISTER; P-Asserted-Identity,
 * P-Charging-Vector and Route toward I/S on INVITE.
 *
 * <p>Requests the P-CSCF only has to pass on are forwarded as a proxy with the RA's
 * {@code SendProxyRequest} (RFC 3261 §16: the received request, our Via added, no new
 * dialog leg), not re-originated: {@code SendInvite} would mint a new From tag, Contact and
 * CSeq and end the dialog at this node, which is the UA role, while TS 24.229 §4.1
 * (docs/3gpp/md/TS_24.229.md:4626-4627) says "The P-CSCF shall provide the proxy role".
 * The dialog path stays where a P-CSCF function needs the responses (Rx, TS 29.214
 * Annex A.1) or the next hop cannot be expressed separately from the Request-URI
 * (RFC 3261 §16.5): both are named in the code.
 *
 * <p>Lab soft-fail for sec-agree / IPsec (TS 33.203 full later).
 */
public final class PcscfProxySbb implements Sbb, SleeEventHandler {

    private static final Logger LOG = LogManager.getLogger(PcscfProxySbb.class);

    private final ImsRoleFlags roles;
    private final SipCpsMetrics metrics;
    private final BindingStore bindings;
    private final RxCallCoordinator rx;

    /**
     * Gm IPsec sec-agree (TS 33.203 clause 7 / RFC 3329), wired only on a split P-CSCF;
     * {@code null} means {@code sf.ims.gm.security=off} (today's REGISTER behaviour,
     * byte-identical). The service itself carries the {@code required|optional|off} mode.
     */
    private volatile GmSecurityService gmSecurity;

    /** Text of the received request for proxy forwarding; {@code null} means not wired. */
    private volatile InboundSipText inboundText;

    /** Bounded like the RA's own transaction table: entries die with the INVITE transaction. */
    private static final int PROXIED_MAX = 100_000;
    /** Longer than Timer B of an INVITE client transaction, 64*T1 = 32 s (RFC 3261 §17.1.1.2). */
    private static final long PROXIED_TTL_MS = 64_000;

    /**
     * Calls whose initial INVITE this node forwarded as a proxy: Call-ID → next hop.
     * The RA proxy engine keeps transaction state only (no dialog state), so the CANCEL of
     * such an INVITE is matched here (RFC 3261 §9.1: it carries the same branch). JVM-local,
     * like the RA's own transaction state: after a node failure the CANCEL falls back to the
     * dialog relay. Not a second dialog registry.
     */
    private final Map<String, Proxied> proxiedCalls = new ConcurrentHashMap<>();

    private record Proxied(String target, long atEpochMs) {}

    @InjectRa(name = "sip-servlet-ra")
    private volatile RaCommandPort sipRa;

    /** Frees the dialog/registration entity when its transaction is over (§6.3). */
    private final SbbEntityLifecycle lifecycle = new SbbEntityLifecycle();

    public PcscfProxySbb() {
        this(null, null, null);
    }

    public PcscfProxySbb(ImsRoleFlags roles) {
        this(roles, null, null);
    }

    public PcscfProxySbb(ImsRoleFlags roles, SipCpsMetrics metrics) {
        this(roles, metrics, null);
    }

    public PcscfProxySbb(ImsRoleFlags roles, SipCpsMetrics metrics, BindingStore bindings) {
        this(roles, metrics, bindings, null);
    }

    public PcscfProxySbb(ImsRoleFlags roles, SipCpsMetrics metrics, BindingStore bindings,
                         RxCallCoordinator rx) {
        this(roles, metrics, bindings, rx, null);
    }

    public PcscfProxySbb(ImsRoleFlags roles, SipCpsMetrics metrics, BindingStore bindings,
                         RxCallCoordinator rx, GmSecurityService gmSecurity) {
        this.roles = roles;
        this.metrics = metrics;
        this.bindings = bindings;
        this.rx = rx;
        this.gmSecurity = gmSecurity;
    }

    /** Text of the received request, for the proxy path (see {@link InboundSipText}). */
    public PcscfProxySbb withInboundText(InboundSipText text) {
        this.inboundText = text;
        return this;
    }

    /** Gm IPsec sec-agree service ({@code null} = {@code sf.ims.gm.security=off}). */
    public PcscfProxySbb withGmSecurity(GmSecurityService gmSecurity) {
        this.gmSecurity = gmSecurity;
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
     * SIP events converge on the Call-ID. REGISTER has no dialog (RFC 3261 §10.2), but its
     * response must reach the same entity to update the bindings, and {@code SipResponseEvent}
     * carries only the Call-ID (§8.2.6: the response matches the request by Via, not by AoR),
     * so the registration transaction uses the same identity. The INVITE starts a dialog,
     * every other request/response continues it. Diameter events converge on their session id
     * and are one-shot (an answer may be the first event seen).
     */
    @InitialEventSelect(name = "pcscf-sip")
    public InitialEventSelectResult selectInitialEvent(InitialEventSelectCondition c) {
        String sbb = "PcscfProxySbb";
        return switch (c.getEvent()) {
            case SipRegisterEvent e -> SbbConvergence.initial(
                    SbbConvergence.key(sbb, SbbConvergence.SIP, e.callId()));
            case SipInviteEvent e -> SbbConvergence.initial(
                    SbbConvergence.key(sbb, SbbConvergence.SIP, e.callId()));
            case SipAckEvent e -> SbbConvergence.continuing(
                    SbbConvergence.key(sbb, SbbConvergence.SIP, e.callId()));
            case SipByeEvent e -> SbbConvergence.continuing(
                    SbbConvergence.key(sbb, SbbConvergence.SIP, e.callId()));
            case SipCancelEvent e -> SbbConvergence.continuing(
                    SbbConvergence.key(sbb, SbbConvergence.SIP, e.callId()));
            case SipPrackEvent e -> SbbConvergence.continuing(
                    SbbConvergence.key(sbb, SbbConvergence.SIP, e.callId()));
            case SipUpdateEvent e -> SbbConvergence.continuing(
                    SbbConvergence.key(sbb, SbbConvergence.SIP, e.callId()));
            case SipInfoEvent e -> SbbConvergence.continuing(
                    SbbConvergence.key(sbb, SbbConvergence.SIP, e.callId()));
            // RFC 3261 §16.7: a response with no matching client transaction MUST still be processed (forwarded
            // statelessly): initial, so it joins the entity of its Call-ID or gets its own instead of being dropped.
            case SipResponseEvent e -> SbbConvergence.initial(
                    SbbConvergence.key(sbb, SbbConvergence.SIP, e.callId()));
            case DiameterEvent e -> SbbConvergence.initial(
                    SbbConvergence.key(sbb, SbbConvergence.DIAMETER, e.sessionId()));
            default -> SbbConvergence.drop();
        };
    }

    @Override
    public void onEvent(SleeEvent event, ActivityContextInterface aci) {
        try {
            SleeEventTrace.inSbb("PcscfProxySbb", event);
            switch (event) {
                case SipRegisterEvent e -> onRegister(e);
                case SipInviteEvent e -> onInvite(e);
                case SipAckEvent e -> onAck(e);
                case SipByeEvent e -> onBye(e);
                case SipCancelEvent e -> onCancel(e);
                case SipPrackEvent e -> onPrack(e);
                case SipUpdateEvent e -> onUpdate(e);
                case SipInfoEvent e -> onInfo(e);
                case SipResponseEvent e -> onResponse(e);
                case DiameterRequestEvent e -> onDiameterRequest(e);
                case DiameterAnswerEvent e -> onDiameterAnswer(e);
                case DiameterTimeoutEvent e -> onDiameterTimeout(e);
                default -> {}
            }
            if (isTerminal(event)) {
                lifecycle.remove();
            }
            SleeEventTrace.outSbb("PcscfProxySbb", event, null);
        } catch (Throwable t) {
            LOG.error("[P-CSCF] onEvent failed: {}", t.toString(), t);
            SleeEventTrace.outSbb("PcscfProxySbb", event, "error=" + t.getClass().getSimpleName());
        }
    }

    void onRegister(SipRegisterEvent e) {
        if (roles == null || !roles.pcscf()) {
            return;
        }
        // Gm IPsec sec-agree (TS 33.203 clause 7 / RFC 3329). Only on a split P-CSCF: in a
        // combined node the S-CSCF owns REGISTER and its 401/200 (the event never reaches
        // this SBB), so there is no P-CSCF relay to inject Security-Server into.
        boolean secAgreeActive = false;
        if (!roles.scscf() && !roles.icscf() && gmSecurity != null && gmSecurity.enabled()) {
            GmSecurityService.Decision d = gmSecurity.onRegister(e.callId(), e.fromUri(),
                    e.contactUri(), e.receivedHost(), e.expires(),
                    e.securityClient(), e.securityVerify(),
                    e.requireOptionTags(), e.proxyRequireOptionTags());
            if (d.refused()) {
                LOG.warn("[P-CSCF] REGISTER callId={} refused by Gm sec-agree: {} {}",
                        e.callId(), d.status(), d.reason());
                send(new SendResponse(e.callId(), d.status(), d.reason(), d.headers(), null, "REGISTER"));
                return;
            }
            secAgreeActive = d.secAgreeActive();
        }
        // TS 24.229 §5.2.2.2 step 1 / §5.2.2.3 step 1: "yes" ("ip-assoc-yes") only when the
        // REGISTER was received protected by an association created earlier. There is no
        // IPsec association in this implementation (F3, not this package): the flow this
        // edge proxy stored at a previous REGISTER for the same contact is the only
        // registration state available, everything else is "no" / "ip-assoc-pending".
        boolean knownFlow = bindings != null && bindings.knownFlow(e.contactUri());
        // RFC 5626 §3.4 (rfc5626.txt:571-584): put a flow-unique identifier in the user
        // portion of the Path URI so a future request routed to it maps back to this flow,
        // not merely to the Contact alias.
        String flowToken = null;
        if (bindings != null) {
            flowToken = bindings.rememberFlow(e.contactUri(), e.receivedHost(), e.receivedPort(),
                    e.receivedTransport());
            // The 200 (OK) of this REGISTER carries the registered identities (§5.2.2.1 step 4).
            bindings.rememberRegister(e.callId(), e.contactUri(), e.toUri(), e.expires());
        }
        String pathUri = flowToken == null ? roles.pcscfUri()
                : AsDialogRegistry.withUserPart(roles.pcscfUri(), flowToken);
        String path = "<" + pathUri + ";lr;ob>";
        LOG.debug("[P-CSCF] REGISTER Path={} callId={} (sec-agree soft-fail)", path, e.callId());
        // Co-located I/S: ScscfRegisterSbb owns AKA; Path stamped on 200 by S-CSCF.
        if (roles.scscf() || roles.icscf()) {
            return;
        }
        // P-only service deploy: Mw REGISTER → I-CSCF (same Call-ID; relay responses).
        countSip();
        String next = roles.icscfUri();
        Map<String, List<String>> ext = new java.util.LinkedHashMap<>();
        // RFC 3327 §5.2 (rfc3327.txt:260-264): the proxy "inserts a URI for that proxy as the
        // topmost value in the Path header field", so ours goes first, before received values.
        ext.put("Path", List.of(e.pathHeader() == null || e.pathHeader().isBlank()
                ? path : path + "," + e.pathHeader()));
        if (e.authorization() != null && !e.authorization().isBlank()) {
            // §5.2.2.1 step 4B removes the UE's value, then our own is inserted.
            ext.put("Authorization", List.of(integrityProtected(e.authorization(), knownFlow)));
        }
        // §5.2.2.1 step 2: Require: path. Any Require option-tag the UE wrote is kept so the
        // registrar can still reject an unknown one (RFC 3261 §8.2.2.3), never silently dropped.
        // RFC 3329 §2.3.1 (rfc3329.txt:425-427): once the agreement is handled, the proxy
        // removes "sec-agree" from Require/Proxy-Require before forwarding.
        List<String> require = new java.util.ArrayList<>();
        require.add("path");
        for (String tag : e.requireOptionTags() == null ? List.<String>of() : e.requireOptionTags()) {
            if (tag != null && !tag.isBlank() && !"path".equalsIgnoreCase(tag.trim())
                    && !(secAgreeActive && "sec-agree".equalsIgnoreCase(tag.trim()))
                    && !require.contains(tag)) {
                require.add(tag);
            }
        }
        ext.put("Require", require);
        // §5.2.2.1 step 3: our own P-Charging-Vector (icid-value + type-1 orig-ioi). The UE's
        // vector is removed and never kept (TS 24.229 §5.2.1 step 1).
        PChargingVectors.insertNetwork(ext, e.callId(), roles.realm());
        // §5.2.2.1 step 4: P-Visited-Network-ID (the home-network identifier; the realm here).
        ext.put("P-Visited-Network-ID", List.of(roles.realm() == null ? "ims.lab" : roles.realm()));
        LOG.debug("[P-CSCF] REGISTER -> {} callId={}", next, e.callId());
        send(new SendRegister(e.callId(), next, e.fromUri(), e.toUri(), e.contactUri(),
                e.expires(), ext));
    }

    /**
     * TS 24.229 §5.2.2.1 step 4B (remove what the UE wrote) then §5.2.2.2 step 1 or
     * §5.2.2.3 step 1 (insert our value):
     * <ul>
     *   <li>IMS AKA: "yes" when received protected on an association and carrying a challenge
     *       response, else "no";</li>
     *   <li>SIP digest: "ip-assoc-yes" when it maps to an existing IP association,
     *       "ip-assoc-pending" for a challenge response without one, absent otherwise.</li>
     * </ul>
     * No Authorization header, nothing to do.
     */
    static String integrityProtected(String authorization, boolean knownFlow) {
        if (authorization == null || authorization.isBlank()) {
            return authorization;
        }
        String without = removeAuthParam(authorization, "integrity-protected");
        // A challenge response is a non-blank "response" parameter (§5.2.2.3 step 1a:
        // no IP association and no challenge response → no integrity-protected
        // parameter). An empty response="" (the initial REGISTER template) is none.
        boolean response = AkaMd5.hasResponse(authorization);
        String value;
        if (SipDigestAuth.isAka(authorization)) {
            value = knownFlow && response ? "yes" : "no";
        } else if (knownFlow) {
            value = "ip-assoc-yes";
        } else {
            value = response ? "ip-assoc-pending" : null;
        }
        return value == null ? without : without + ", integrity-protected=" + value;
    }

    /** Removes one Digest auth-param (RFC 3261 §22.4 / RFC 2617 §3.2.1), quoted or token. */
    static String removeAuthParam(String header, String name) {
        if (header == null || name == null) {
            return header;
        }
        List<String> parts = splitAuthParams(header);
        List<String> kept = new java.util.ArrayList<>();
        for (String part : parts) {
            String p = part.trim();
            int eq = p.indexOf('=');
            String key = (eq < 0 ? p : p.substring(0, eq)).trim();
            if (!key.equalsIgnoreCase(name)) {
                kept.add(p);
            }
        }
        return String.join(", ", kept);
    }

    /** Splits a Digest header on commas outside quoted strings. */
    private static List<String> splitAuthParams(String header) {
        List<String> out = new java.util.ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean quoted = false;
        for (int i = 0; i < header.length(); i++) {
            char c = header.charAt(i);
            if (c == '"') {
                quoted = !quoted;
            }
            if (c == ',' && !quoted) {
                out.add(cur.toString());
                cur.setLength(0);
                continue;
            }
            cur.append(c);
        }
        out.add(cur.toString());
        return out;
    }

    void onInvite(SipInviteEvent e) {
        if (roles == null || !roles.pcscf()) {
            return;
        }
        // Co-located I or S owns session SM — avoid double SendInvite.
        if (roles.scscf() || roles.icscf()) {
            LOG.debug("[P-CSCF] INVITE observed (co-located) callId={}", e.callId());
            return;
        }
        if (e.inDialog()) {
            if (rx != null) {
                rx.onReinvite(e);
            }
            // RFC 3261 §12.2.1.1/§14: continue the existing dialog. A dialog this node
            // forwards as a proxy continues as a proxy (§16.6, same route set).
            if (proxyInDialog(e.callId(), "INVITE") != null) {
                return;
            }
            // The IMS headers (RFC 4028 Session-Expires/Min-SE, P-Charging-Vector) go with it.
            Map<String, String> headers = flattened(e.imsHeaders());
            if (!headers.isEmpty()) {
                // Trust-domain boundary (TS 24.229 §4.4.2: the entity at the boundary decides on the
                // removal of P-Asserted-Identity): an identity the UE
                // wrote is never forwarded; §5.2.6.3.5 has no step that inserts our own.
                headers.remove("P-Asserted-Identity");
                headers.remove("P-Preferred-Identity");
            }
            countSip();
            send(new com.microjainslee.ra.sipservlet.command.SendReinvite(
                    e.callId(), e.sdpBody(), headers, null));
            return;
        }
        if (metrics != null) {
            metrics.onInvite();
        }
        Map<String, List<String>> ims = PChargingVectors.copyIms(e.imsHeaders());
        // TS 24.229 §5.2.6.4.3: a terminating request whose topmost Route is our own Path
        // URI is addressed to this edge proxy. Route it to the UE (Request-URI / stored
        // flow) and do not push our own URI again as if the UE had sent it.
        boolean ownPath = AsDialogRegistry.isOwnRoute(
                AsDialogRegistry.topRoute(e.route()), roles.pcscfUri());
        String flowHop = mtFlowNextHop(e);
        if (rx != null) {
            // TS 29.214 Annex A.1: keep the offer; AAR is sent only when the
            // corresponding SDP answer arrives, never from the offer alone.
            // Terminating = own Path topmost Route or a stored MT flow, so the
            // offer is recorded on BOTH the ownPath and the flow branches below
            // (merge resolution turn 8: w8's ownPath handling kept, w12's Rx
            // hook kept, neither drops the other).
            rx.onInitialInvite(e, !ownPath && flowHop == null);
        }
        if (ownPath) {
            List<String> rest = AsDialogRegistry.dropTopRoute(e.route());
            if (rest.isEmpty()) {
                ims.remove("Route");
            } else {
                ims.put("Route", rest);
            }
            // RFC 5626 §3.4: the flow-unique identifier in our own Path Route is the primary
            // flow key; fall back to the P-Called-Party-ID lookup and then the Request-URI.
            String hop = flowByIdentifier(e);
            if (hop == null) {
                hop = flowHop;
            }
            if (hop == null) {
                hop = e.toUri();
            }
            LOG.debug("[P-CSCF] MT INVITE (own Path) callId={} to={} hop={}", e.callId(), e.toUri(), hop);
            // The proxy slice hands one target URI to the RA (§16.5), so it can serve this
            // hop only when the next hop IS the Request-URI (§16.6 items 2 and 7). A stored
            // flow that differs from the registered contact (RFC 5626 §3.4) cannot be
            // expressed: SendInvite keeps Request-URI = contact and next hop = flow.
            if (rx == null && hop.equals(e.toUri())) {
                if (proxyRequest(e.callId(), "INVITE", hop, true, null)) {
                    rememberProxied(e.callId(), hop);
                    return;
                }
                send(new SendResponse(e.callId(), 500, "Server Internal Error"));
                return;
            }
            send(new SendInvite(e.callId(), e.toUri(), e.fromUri(), e.sdpBody(), ims, hop));
            return;
        }
        if (flowHop != null) {
            LOG.debug("[P-CSCF] MT INVITE callId={} to={} flow={}", e.callId(), e.toUri(), flowHop);
            send(new SendInvite(e.callId(), e.toUri(), e.fromUri(), e.sdpBody(), ims, flowHop));
            return;
        }
        ims.put("Route", List.of("<" + roles.icscfUri() + ";lr>"));
        PChargingVectors.insertNetwork(ims, e.callId(), roles.realm());
        String next = roles.icscfUri();
        LOG.debug("[P-CSCF] INVITE callId={} to={} next={}", e.callId(), e.toUri(), next);
        if (rx == null) {
            // TS 24.229 §5.2.6.3.3: forwarded as a proxy with the §16 additions of the RA.
            String[] failure = new String[1];
            if (proxyRequest(e.callId(), "INVITE", next, true, raw -> {
                String edited = originatingEdits(raw, e);
                if (edited == null) {
                    failure[0] = "identity";
                }
                return edited;
            })) {
                rememberProxied(e.callId(), next);
                return;
            }
            send(new SendResponse(e.callId(), failure[0] == null ? 500 : 403,
                    failure[0] == null ? "Server Internal Error" : "Forbidden"));
            return;
        }
        // TS 29.214 Annex A.1: the AAR/AAA exchange is driven by the SDP answer, so the
        // P-CSCF must stay on the response path; the RA proxy forwards responses itself
        // (§16.7). Recorded as a deviation, not hidden: the dialog path stays.
        LOG.debug("[P-CSCF] Rx bound: INVITE keeps the dialog path callId={}", e.callId());
        String originator = originator(e.contactUri(), rawHeaders(e.callId(), "INVITE", "P-Preferred-Identity"));
        if (originator == null) {
            // §5.2.6.3.1 identifies the originator from the registration context; without it
            // no identity may be asserted and a UE-supplied one is never forwarded.
            LOG.error("[P-CSCF] no registered identity for contact {} callId={} — 403",
                    e.contactUri(), e.callId());
            send(new SendResponse(e.callId(), 403, "Forbidden"));
            return;
        }
        ims.put("P-Asserted-Identity", List.of(originator));
        send(new SendInvite(e.callId(), e.toUri(), e.fromUri(), e.sdpBody(), ims, next));
    }

    /**
     * TS 24.229 §5.2.6.3.3 edits of the received request before it is forwarded:
     * step 2 (I-CSCF topmost Route), step 6 (P-Asserted-Identity) and step 7
     * (P-Charging-Vector).
     *
     * @return the edited request, or {@code null} when no originator could be identified
     *         from the registration context (the caller then answers 403, §5.2.6.3.2A)
     */
    private String originatingEdits(String raw, SipInviteEvent e) {
        String out = raw;
        // step 1/2: our own URI is not the top of the Route list any more (already dropped
        // by proxyRequest, §16.4) and the selected I-CSCF becomes the topmost Route.
        if (!AsDialogRegistry.isOwnRoute(SipProxyText.topRoute(out), roles.icscfUri())) {
            out = SipProxyText.pushRoute(out, ensureLr(roles.icscfUri()));
        }
        // step 6: remove P-Preferred-Identity / P-Asserted-Identity, insert our own.
        String originator = originator(e.contactUri(), SipProxyText.headers(raw, "P-Preferred-Identity"));
        if (originator == null) {
            return null;
        }
        out = SipProxyText.removeHeader(out, "P-Preferred-Identity");
        out = SipProxyText.removeHeader(out, "P-Asserted-Identity");
        out = SipProxyText.setHeader(out, "P-Asserted-Identity", List.of(addrSpec(originator)));
        // step 7: P-Charging-Vector with our own icid-value and type 1 orig-ioi (§5.2.6.3.3 step 7;
        // the UE's vector was already removed, never kept, TS 24.229 §5.2.1 step 1).
        Map<String, List<String>> ims = PChargingVectors.copyIms(e.imsHeaders());
        PChargingVectors.insertNetwork(ims, e.callId(), roles.realm());
        out = SipProxyText.setHeader(out, PChargingVectors.HEADER, ims.get(PChargingVectors.HEADER));
        out = SipProxyText.setHeader(out, PChargingVectors.X_ELISA_ICID,
                ims.get(PChargingVectors.X_ELISA_ICID));
        return out;
    }

    /**
     * Originator of a request from the UE, TS 24.229 §5.2.6.3.1: the first P-Preferred-Identity
     * value that matches a registered public user identity of the contact, else the default
     * public user identity (first of the registered list). The From header field is never
     * consulted (NOTE 3).
     *
     * @return the identity to assert, or {@code null} when no registration context is known
     */
    private String originator(String contact, List<String> preferred) {
        List<String> registered = bindings == null ? List.of() : bindings.registeredIdentities(contact);
        if (registered.isEmpty()) {
            return null;
        }
        for (String raw : preferred == null ? List.<String>of() : preferred) {
            String candidate = ImsIdentityKeys.publicIdentity(raw);
            for (String identity : registered) {
                if (candidate != null && candidate.equalsIgnoreCase(identity)) {
                    return identity;
                }
            }
        }
        return registered.getFirst();
    }

    /** Header values of the received request text, or an empty list when it is not available. */
    private List<String> rawHeaders(String callId, String method, String name) {
        InboundSipText text = inboundText;
        String raw = text == null ? null : text.of(callId, method);
        return SipProxyText.headers(raw, name);
    }

    private static String ensureLr(String uri) {
        return SipProxyText.hasParam(uri, "lr") ? uri : uri + ";lr";
    }

    private static String addrSpec(String uri) {
        if (uri == null || uri.isBlank()) {
            return uri;
        }
        String s = uri.trim();
        return s.startsWith("<") ? s : "<" + s + ">";
    }

    /**
     * Forwards the received request as a proxy (RFC 3261 §16.2/§16.6) with the route
     * preprocessing of §16.4 and the target of §16.5.
     *
     * @param edit header changes of the proxy core before forwarding, or {@code null}
     * @return true when the request was handed to the RA
     */
    private boolean proxyRequest(String callId, String method, String target, boolean recordRoute,
                                 UnaryOperator<String> edit) {
        String raw = inboundText == null ? null : inboundText.of(callId, method);
        if (raw == null || SipProxyText.requestUri(raw) == null) {
            LOG.error("[P-CSCF] no received {} request text for callId={} — not forwarded", method, callId);
            return false;
        }
        if (target == null || target.isBlank()) {
            // RFC 3261 §16.5 (rfc3261.txt:5502-5504): the target set is empty.
            LOG.error("[P-CSCF] no next hop for {} callId={} — not forwarded", method, callId);
            return false;
        }
        // §16.4 (rfc3261.txt:5343-5349, 5388-5389): strict-router restore, then drop our own
        // topmost Route.
        raw = SipProxyText.restoreStrictRoute(raw, roles.pcscfUri());
        if (SipProxyText.topRouteIsOwn(raw, roles.pcscfUri())) {
            raw = SipProxyText.removeTopRoute(raw);
        }
        if (edit != null) {
            raw = edit.apply(raw);
            if (raw == null) {
                // The edit refused the request (e.g. no originator to assert): never forward
                // a request whose identity could not be established.
                return false;
            }
        }
        if (recordRoute) {
            // §16.6 item 4 (rfc3261.txt:5607-5613): our value before existing ones. The
            // parameter marks a dialog this node forwards as a proxy.
            raw = SipProxyText.pushHeader(raw, "Record-Route",
                    "<" + roles.pcscfUri() + ";lr;" + SipProxyText.PROXY_ROUTE_PARAM + ">");
        }
        // §16.6 item 6 (rfc3261.txt:5775-5788): the RA puts the target into the Request-URI
        // (§16.6 item 2), so the Request-URI is carried as the last Route value whenever the
        // next hop is not the Request-URI itself.
        if (target != null && !target.equals(SipProxyText.requestUri(raw))) {
            raw = SipProxyText.pushOriginalRequestUri(raw);
        }
        if (!method.equalsIgnoreCase(SipProxyText.method(raw))) {
            LOG.error("[P-CSCF] stored request is {} not {} for callId={} — not forwarded",
                    SipProxyText.method(raw), method, callId);
            return false;
        }
        countSip();
        LOG.debug("[P-CSCF] proxy {} callId={} target={} rr={}", method, callId, target, recordRoute);
        // §16.6 item 4 (rfc3261.txt:5607-5634): exactly one Record-Route value per proxy.
        // When recordRoute is set this SBB already inserted its marked value into raw
        // above, so the RA must not insert a second one; when it is not set, neither
        // side inserts. (REVIEW-20261221-1704 finding 2 / P1-58(c), wire-proven turn 96.)
        send(new SendProxyRequest(callId, raw, target, false));
        return true;
    }

    /**
     * Forwards an in-dialog request of a dialog this node created as a proxy: the topmost
     * Route is our own marked Record-Route value.
     *
     * @return the next hop when forwarded, {@code null} when this is not a proxy dialog
     */
    private String proxyInDialog(String callId, String method) {
        String raw = inboundText == null ? null : inboundText.of(callId, method);
        if (raw == null) {
            return null;
        }
        if (!method.equalsIgnoreCase(SipProxyText.method(raw))) {
            // The RA's stored request is not this message (a later request of the same call
            // replaced it): forwarding it would send the wrong method. Never guess.
            LOG.error("[P-CSCF] stored request is {} not {} for callId={} — not forwarded",
                    SipProxyText.method(raw), method, callId);
            return null;
        }
        if (!SipProxyText.topRouteHasParam(raw, SipProxyText.PROXY_ROUTE_PARAM)
                || !SipProxyText.topRouteIsOwn(raw, roles.pcscfUri())) {
            return null;
        }
        String forward = SipProxyText.removeTopRoute(raw);
        // Trust-domain boundary (TS 24.229 §4.4.2: the entity at the boundary decides on the
        // removal of P-Asserted-Identity): a P-Asserted-Identity or
        // P-Preferred-Identity written by the UE is never forwarded. §5.2.6.3.9 and §5.2.6.3.5
        // (subsequent and target refresh requests) have no step that inserts one of our own.
        forward = SipProxyText.removeHeader(forward, "P-Preferred-Identity");
        forward = SipProxyText.removeHeader(forward, "P-Asserted-Identity");
        String target = SipProxyText.topRoute(forward);
        if (target == null) {
            target = SipProxyText.requestUri(forward);
        }
        if (target == null) {
            LOG.error("[P-CSCF] in-dialog {} without a next hop callId={} — not forwarded", method, callId);
            return null;
        }
        if (AsDialogRegistry.isOwnRoute(target, roles.pcscfUri())) {
            // RFC 3261 §16.3 item 4: the request would come back to this proxy. The dialog
            // relay handles it (the RA's near/far leg model), the proxy path does not.
            LOG.warn("[P-CSCF] in-dialog {} next hop is this P-CSCF callId={} — dialog relay",
                    method, callId);
            return null;
        }
        countSip();
        LOG.debug("[P-CSCF] proxy in-dialog {} callId={} target={}", method, callId, target);
        // RFC 3261 §16.12.1.1 (rfc3261.txt:6671-6677): with a loose Route value still
        // remaining, this proxy does not change the Request-URI and forwards to the
        // topmost Route (§16.6 item 7). requestUri carries the received Request-URI
        // so the RA sends to target without replacing it (P1-58(a)).
        send(new SendProxyRequest(callId, forward, target, false, SipProxyText.requestUri(forward)));
        return target;
    }

    private void onAck(SipAckEvent e) {
        // RFC 3261 §17.2.1: the ACK of a non-2xx is part of the server transaction (the RA
        // absorbs it); only the ACK of a 2xx is a request of its own and is forwarded.
        if (proxyInDialog(e.callId(), "ACK") != null) {
            return;
        }
        relay(e);
    }

    private void onPrack(SipPrackEvent e) {
        if (proxyInDialog(e.callId(), "PRACK") != null) {
            return;
        }
        relay(e);
    }

    private void onInfo(SipInfoEvent e) {
        if (proxyInDialog(e.callId(), "INFO") != null) {
            return;
        }
        relay(e);
    }

    private void onUpdate(SipUpdateEvent e) {
        if (rx != null) {
            rx.onUpdate(e);
        }
        if (proxyInDialog(e.callId(), "UPDATE") != null) {
            return;
        }
        relay(e);
    }

    /**
     * TS 24.229 §5.2.2.1 step 4: the registered public user identities are the ones of the
     * P-Associated-URI header field of the 200 (OK) to REGISTER, bound to the contact address
     * and the flow. Only a successful answer populates them; a failed one clears them.
     */
    private void onRegisterResponse(SipResponseEvent e) {
        if (bindings == null || e.callId() == null || !"REGISTER".equalsIgnoreCase(e.cseqMethod())) {
            return;
        }
        BindingStore.PendingRegister pending = bindings.takeRegister(e.callId());
        if (pending == null) {
            return;
        }
        if (e.statusCode() >= 200) {
            if (e.isSuccess()) {
                if (pending.expiresSec() == 0) {
                    bindings.forgetRegisteredIdentities(pending.contact());
                } else {
                    List<String> associated = associatedUris(e.extraHeaders());
                    bindings.rememberRegisteredIdentities(pending.contact(),
                            associated.isEmpty() ? List.of(pending.impu()) : associated);
                }
            } else {
                bindings.forgetRegisteredIdentities(pending.contact());
            }
            return;
        }
        // Provisional answer: the transaction is still open.
        bindings.rememberRegister(e.callId(), pending.contact(), pending.impu(), pending.expiresSec());
    }

    /** P-Associated-URI values of a response (TS 24.229 §5.2.2.1 step 2), in order. */
    static List<String> associatedUris(Map<String, String> extraHeaders) {
        if (extraHeaders == null || extraHeaders.isEmpty()) {
            return List.of();
        }
        String raw = null;
        for (Map.Entry<String, String> h : extraHeaders.entrySet()) {
            if (h.getKey() != null && h.getKey().equalsIgnoreCase("P-Associated-URI")) {
                raw = h.getValue();
                break;
            }
        }
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        List<String> out = new java.util.ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean inAngle = false;
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '<') {
                inAngle = true;
            } else if (c == '>') {
                inAngle = false;
            }
            if (c == ',' && !inAngle) {
                addIdentity(out, cur);
                continue;
            }
            cur.append(c);
        }
        addIdentity(out, cur);
        return List.copyOf(out);
    }

    private static void addIdentity(List<String> out, StringBuilder cur) {
        String s = ImsIdentityKeys.publicIdentity(cur.toString());
        if (s != null && !s.isBlank()) {
            out.add(s);
        }
        cur.setLength(0);
    }

    private void onResponse(SipResponseEvent e) {
        onRegisterResponse(e);
        if (e.statusCode() >= 200 && e.callId() != null) {
            Proxied pending = proxiedCalls.get(e.callId());
            String target = pending == null ? null : pending.target();
            if (target != null && isProxyRejection(e.statusCode())) {
                // The RA rejected the forward (RFC 3261 §16.3 item 3/4: 483/482, §16.5: 480,
                // §16.9: 503, malformed: 400). The answer is relayed upstream and nothing is
                // forwarded downstream a second time.
                proxiedCalls.remove(e.callId());
                LOG.debug("[P-CSCF] proxy forward rejected callId={} status={} target={}",
                        e.callId(), e.statusCode(), target);
            } else if (target != null) {
                proxiedCalls.remove(e.callId());
            }
        }
        // A response carrying an SDP answer can be held while the asynchronous
        // AAR/AAA completes; every other response keeps the existing relay path.
        if (rx != null && rx.onResponse(e, sipRa)) {
            return;
        }
        relayRegisterResponse(e);
    }

    /**
     * Relays a REGISTER response, applying the Gm sec-agree steps of TS 24.229 §5.2.2.2
     * that this P-CSCF owns:
     * <ul>
     *   <li>401 path step 2 (TS_24.229.md:11723-11730): remove the {@code ck}/{@code ik}
     *       WWW-Authenticate parameters; forward only once removed;</li>
     *   <li>401 path step 3 (TS_24.229.md:11732-11737): insert {@code Security-Server};</li>
     *   <li>200 path steps 1-2 (TS_24.229.md:11761-11771) and de-registration
     *       (TS 33.203 §7.4): update or delete the SA lifetime.</li>
     * </ul>
     * Every other response — and every response when the service is off/absent — relays
     * byte-identically to today.
     */
    private void relayRegisterResponse(SipResponseEvent e) {
        if (gmSecurity == null || !gmSecurity.enabled()
                || !"REGISTER".equalsIgnoreCase(e.cseqMethod())) {
            relay(e);
            return;
        }
        if (e.statusCode() == 401) {
            Map<String, String> headers = new java.util.LinkedHashMap<>(
                    e.extraHeaders() == null ? Map.of() : e.extraHeaders());
            String wwwName = headerName(headers, "WWW-Authenticate");
            boolean hadCkIk = wwwName != null
                    && (hasAuthParam(headers.get(wwwName), "ck")
                        || hasAuthParam(headers.get(wwwName), "ik"));
            if (!removeCkIk(headers)) {
                LOG.error("[P-CSCF] REGISTER 401 callId={} still carries ck/ik — not forwarded", e.callId());
                send(new SendResponse(e.callId(), 500, "Server Internal Error", Map.of(), null, "REGISTER"));
                return;
            }
            Map<String, String> add = gmSecurity.responseHeaders(e.callId(), 401);
            if (!hadCkIk && add.isEmpty()) {
                relay(e);
                return;
            }
            headers.putAll(add);
            countSip();
            send(new SendResponse(e.callId(), e.statusCode(), e.reasonPhrase(), headers,
                    e.sdpBody(), e.cseqMethod()));
            return;
        }
        if (e.statusCode() >= 200) {
            if (e.isSuccess()) {
                gmSecurity.onRegistrationSuccess(e.callId());
            } else {
                gmSecurity.onRegistrationFailure(e.callId());
            }
        }
        relay(e);
    }

    /**
     * TS 24.229 §5.2.2.2 401 path step 2: the {@code ck}/{@code ik} parameters of
     * WWW-Authenticate are removed (they are bound to the P-CSCF's temporary SA) and must
     * never reach the UE.
     *
     * @return true when no {@code ck}/{@code ik} parameter remains (nothing to remove is
     *         also true), false when one could not be removed
     */
    static boolean removeCkIk(Map<String, String> headers) {
        String name = headerName(headers, "WWW-Authenticate");
        if (name == null) {
            return true;
        }
        String value = headers.get(name);
        if (!hasAuthParam(value, "ck") && !hasAuthParam(value, "ik")) {
            return true; // nothing to remove: the header stays byte-identical
        }
        String without = removeAuthParam(removeAuthParam(value, "ck"), "ik");
        if (hasAuthParam(without, "ck") || hasAuthParam(without, "ik")) {
            return false;
        }
        if (without == null || without.isBlank()) {
            headers.remove(name);
        } else {
            headers.put(name, without);
        }
        return true;
    }

    /** The key of {@code headers} that equals {@code wanted} ignoring case, or null. */
    private static String headerName(Map<String, String> headers, String wanted) {
        for (String h : headers.keySet()) {
            if (h != null && h.equalsIgnoreCase(wanted)) {
                return h;
            }
        }
        return null;
    }

    /** True when the auth-param list carries {@code name} (RFC 3261 §22.4). */
    private static boolean hasAuthParam(String header, String name) {
        if (header == null) {
            return false;
        }
        for (String part : splitAuthParams(header)) {
            String p = part.trim();
            int eq = p.indexOf('=');
            String key = (eq < 0 ? p : p.substring(0, eq)).trim();
            if (key.equalsIgnoreCase(name)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isProxyRejection(int status) {
        return status == 400 || status == 480 || status == 482 || status == 483 || status == 500
                || status == 503;
    }

    private void onBye(SipByeEvent e) {
        if (rx != null) {
            rx.endCall(e.callId());
        }
        takeProxied(e.callId());
        if (proxyInDialog(e.callId(), "BYE") != null) {
            return;
        }
        relay(e);
    }

    private void onCancel(SipCancelEvent e) {
        if (rx != null) {
            rx.endCall(e.callId());
        }
        String target = takeProxied(e.callId());
        if (target != null) {
            if (proxyRequest(e.callId(), "CANCEL", target, false, null)) {
                // RFC 3261 §16.10: the RA matches the cancelled request by the branch of
                // the CANCEL's top Via (§9.1: same branch as the request it cancels) and
                // answers the CANCEL itself; the 487 of the INVITE comes from the next hop.
                return;
            }
            send(new SendResponse(e.callId(), 500, "Server Internal Error", Map.of(), null, "CANCEL"));
            return;
        }
        relay(e);
    }

    private void rememberProxied(String callId, String target) {
        long now = System.currentTimeMillis();
        if (proxiedCalls.size() >= PROXIED_MAX) {
            proxiedCalls.values().removeIf(c -> now - c.atEpochMs() > PROXIED_TTL_MS);
        }
        proxiedCalls.put(callId, new Proxied(target, now));
    }

    private String takeProxied(String callId) {
        Proxied p = callId == null ? null : proxiedCalls.remove(callId);
        return p == null ? null : p.target();
    }

    private void onDiameterRequest(DiameterRequestEvent e) {
        if (rx != null) {
            rx.onDiameterRequest(e);
        }
    }

    private void onDiameterAnswer(DiameterAnswerEvent e) {
        if (rx != null) {
            rx.onDiameterAnswer(e);
        }
    }

    private void onDiameterTimeout(DiameterTimeoutEvent e) {
        if (rx != null) {
            rx.onDiameterTimeout(e);
        }
    }

    /**
     * Events after which the entity has nothing left to serve: every Diameter transaction (request answered, answer
     * consumed, timeout), and the final SIP response of a REGISTER, BYE, CANCEL or of a failed INVITE
     * (RFC 3261 §13.2.2.3). A 2xx INVITE keeps the dialog. A BYE is not terminal: its final response still has to be
     * relayed through this entity (RFC 3261 §15.1.1 ends the session on that response). Removing the entity on the
     * BYE dropped the callee's 200 to the network's BYE, and FreeSWITCH retransmitted the BYE (P1 run 2026-12-22 23:48).
     */
    static boolean isTerminal(SleeEvent event) {
        return switch (event) {
            case DiameterRequestEvent e -> true;
            case DiameterAnswerEvent e -> true;
            case DiameterTimeoutEvent e -> true;
            case SipResponseEvent e -> {
                if (!e.isFinal()) {
                    yield false;
                }
                String cseq = e.cseqMethod();
                if ("REGISTER".equalsIgnoreCase(cseq) || "BYE".equalsIgnoreCase(cseq)
                        || "CANCEL".equalsIgnoreCase(cseq)) {
                    yield true;
                }
                yield "INVITE".equalsIgnoreCase(cseq) && e.statusCode() >= 300;
            }
            default -> false;
        };
    }

    /**
     * Terminating INVITE toward UE: Request-URI is a Contact/IP, not an IMPU domain.
     * Send on the REGISTER flow of this edge proxy, not Contact 172.21.0.1 (RFC 5626).
     * The shared binding row is only a fallback: another CSCF may have written its
     * previous hop there, and that is not a flow to the UE (P1-37, TS 24.229
     * §5.4.3.3 step 10 d).
     */
    private String mtFlowNextHop(SipInviteEvent e) {
        if (bindings == null || e == null) {
            return null;
        }
        String hop = null;
        String calledParty = pCalledPartyId(e);
        ImsBinding live = null;
        if (calledParty != null) {
            live = bindings.findLive(calledParty).orElse(null);
        } else if (ImsBinding.looksLikeIpHost(e.toUri())) {
            live = bindings.findLive(e.toUri())
                    .filter(ImsBinding::flowDiffersFromContact)
                    .orElse(null);
        }
        if (live != null) {
            hop = bindings.ownFlowNextHop(live.contact, live.impu);
            if (hop == null && live.hasReceivedFlow()) {
                hop = live.flowNextHopUri();
            }
        }
        if (hop != null && AsDialogRegistry.isOwnRoute(hop, roles.pcscfUri())) {
            // The saved flow is this P-CSCF itself (e.g. REGISTER received from an upstream
            // proxy): sending there would loop. Fall back to the Request-URI.
            LOG.warn("[P-CSCF] stored flow points at this P-CSCF, ignored callId={}", e.callId());
            return null;
        }
        return hop;
    }

    /**
     * RFC 5626 §3.4: resolve the flow-unique identifier in the user portion of our own Path
     * Route back to its flow, or {@code null} when the topmost Route carries no identifier.
     */
    private String flowByIdentifier(SipInviteEvent e) {
        if (bindings == null) {
            return null;
        }
        String user = AsDialogRegistry.userOf(AsDialogRegistry.topRoute(e.route()));
        return bindings.flowByIdentifier(user);
    }

    /** Multi-value IMS headers in the single-value form of the RA in-dialog commands. */
    static Map<String, String> flattened(Map<String, List<String>> headers) {
        if (headers == null || headers.isEmpty()) {
            return Map.of();
        }
        Map<String, String> out = new java.util.LinkedHashMap<>();
        headers.forEach((name, values) -> {
            if (name != null && values != null && !values.isEmpty()) {
                out.put(name, String.join(", ", values));
            }
        });
        // The route set is the RA's dialog state (RFC 3261 §12.2.1.1).
        out.remove("Route");
        return out;
    }

    /** P-Called-Party-ID set by the S-CSCF (TS 24.229 §5.4.3.3 step 10 c), as a bare URI. */
    private static String pCalledPartyId(SipInviteEvent e) {
        List<String> values = e.imsHeaders() == null ? null : e.imsHeaders().get("P-Called-Party-ID");
        if (values == null || values.isEmpty()) {
            return null;
        }
        String s = values.getFirst().trim();
        if (s.startsWith("<")) {
            int end = s.indexOf('>');
            s = end > 0 ? s.substring(1, end) : s.substring(1);
        }
        int semi = s.indexOf(';');
        return (semi > 0 ? s.substring(0, semi) : s).trim();
    }

    /** Not for this node to answer: the other leg does (see {@link SipRelay}). */
    void relay(SipEvent e) {
        if (roles == null || !roles.pcscf() || roles.scscf() || roles.icscf()) {
            return;
        }
        SipOutboundCommand out = SipRelay.of(e);
        if (out != null) {
            countSip();
            send(out);
        }
    }

    private void countSip() {
        if (metrics != null) {
            metrics.onSipMessage();
        }
    }

    private void send(SipOutboundCommand cmd) {
        RaCommandPort p = sipRa;
        if (p != null) {
            p.sendCommand(cmd);
        }
    }
}
