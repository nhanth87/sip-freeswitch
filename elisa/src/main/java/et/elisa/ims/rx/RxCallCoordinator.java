package et.elisa.ims.rx;

import com.microjainslee.api.RaCommandPort;
import com.microjainslee.ra.diameter.avp.DiameterAvp;
import com.microjainslee.ra.diameter.events.DiameterAnswerEvent;
import com.microjainslee.ra.diameter.events.DiameterRequestEvent;
import com.microjainslee.ra.diameter.events.DiameterTimeoutEvent;
import com.microjainslee.ra.sipservlet.command.SendBye;
import com.microjainslee.ra.sipservlet.command.SendResponse;
import com.microjainslee.ra.sipservlet.events.SipInviteEvent;
import com.microjainslee.ra.sipservlet.events.SipResponseEvent;
import com.microjainslee.ra.sipservlet.events.SipUpdateEvent;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.BooleanSupplier;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * P-CSCF glue between SIP dialogs and the Rx AF client (TS 29.214 Annex A.1).
 *
 * <p>One AAR is sent for every SIP message that carries an SDP answer, pairing the
 * last offer with that answer. Responses with an answer are held until the
 * corresponding AAA arrives; nothing here blocks an SBB thread. The dialog key is
 * the SIP Call-ID. An ASR from the PCRF ends the call with a BYE, and an RAR
 * reporting bearer loss/release does the same (TS 29.214 §§5.3.13, 5.6.7).</p>
 *
 * <p>This class is only constructed when {@code sf.ims.rx.enabled=true}; the
 * P-CSCF keeps working without Rx when it is absent.</p>
 */
public final class RxCallCoordinator implements AutoCloseable {

    private static final Logger LOG = LogManager.getLogger(RxCallCoordinator.class);

    /** INDICATION_OF_LOSS_OF_BEARER / INDICATION_OF_RELEASE_OF_BEARER (TS 29.214 §5.3.13). */
    private static final int SPECIFIC_ACTION_LOSS_OF_BEARER = 2;
    private static final int SPECIFIC_ACTION_RELEASE_OF_BEARER = 4;
    /** INDICATION_OF_FAILED_RESOURCES_ALLOCATION (TS 29.214 §5.3.13 line 2736). */
    private static final int SPECIFIC_ACTION_FAILED_RESOURCES_ALLOCATION = 9;

    /** Wiring settings (sf.ims.rx.*). */
    public record Config(
            String originHost,
            String destinationHost,
            String destinationRealm,
            long requestTimeoutMs,
            String noAnswerPolicy,
            /**
             * Operator-specific Max-Requested-Bandwidth (bit/s) for an SDP that has neither
             * b=AS nor a supported b=TIAS (TS 29.213 §6.2 Table 6.2.1). The property that
             * feeds it is historical; null keeps the visible refusal.
             */
            Long operatorDefaultBandwidthBps) {

        public Config {
            originHost = originHost == null || originHost.isBlank()
                    ? "elisa.ims.lab" : originHost.trim();
            destinationHost = destinationHost == null || destinationHost.isBlank()
                    ? null : destinationHost.trim();
            destinationRealm = destinationRealm == null || destinationRealm.isBlank()
                    ? "ims.lab" : destinationRealm.trim();
            if (requestTimeoutMs <= 0) {
                throw new IllegalArgumentException("requestTimeoutMs must be positive");
            }
            noAnswerPolicy = noAnswerPolicy == null || noAnswerPolicy.isBlank()
                    ? RxNoAnswerPolicy.RELEASE.name() : noAnswerPolicy.trim();
            if (operatorDefaultBandwidthBps != null && operatorDefaultBandwidthBps <= 0) {
                throw new IllegalArgumentException("operatorDefaultBandwidthBps must be positive");
            }
        }

        RxNoAnswerPolicy policy() {
            try {
                return RxNoAnswerPolicy.valueOf(noAnswerPolicy.toUpperCase(java.util.Locale.ROOT));
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException(
                        "sf.ims.rx.no-answer must be RELEASE or CONTINUE: " + noAnswerPolicy, e);
            }
        }
    }

    private record HeldResponse(SipResponseEvent event) {}

    private static final class Call {
        private final String callId;
        private final String afSessionId;
        private String diameterSessionId;
        private String ueUri;
        private RxSdpSource pendingOfferSource = RxSdpSource.UPLINK;
        private String pendingOffer;
        private boolean initialAarStarted;
        private boolean established;
        private boolean terminating;
        private boolean originating;
        private final Deque<HeldResponse> held = new ArrayDeque<>();

        private Call(String callId) {
            this.callId = callId;
            // Stable across the whole dialog, so a retransmitted answer maps to the same Rx session.
            this.afSessionId = "af-" + callId;
        }
    }

    private final Config config;
    private final RxClientConfig clientConfig;
    private final Map<String, Call> calls = new HashMap<>();

    private volatile RaCommandPort sip;
    private volatile RxClient rx;

    public RxCallCoordinator(Config config) {
        this.config = Objects.requireNonNull(config);
        this.clientConfig = new RxClientConfig(true, config.originHost(),
                config.destinationHost(), config.destinationRealm(),
                Duration.ofMillis(config.requestTimeoutMs()), config.policy(), 1024);
    }

    /** SIP port used for held responses and PCRF-initiated call release. */
    public void bindSip(RaCommandPort sip) {
        this.sip = sip;
    }

    /** Diameter port and peer-live source; link-down is reported, never treated as success. */
    public void bindDiameter(RaCommandPort diameter, BooleanSupplier linkReady) {
        Objects.requireNonNull(diameter, "diameter");
        Objects.requireNonNull(linkReady, "linkReady");
        RxClient client = new RxClient(diameter, clientConfig, linkReady,
                this::onPcrfRelease, this::onPcrfNotification);
        RxClient previous = rx;
        rx = client;
        if (previous != null) {
            previous.close();
        }
    }

    // --- SIP events -------------------------------------------------------

    /** Initial INVITE: remember the offer; AAR waits for the answer (Annex A.1). */
    public void onInitialInvite(SipInviteEvent event, boolean originating) {
        if (event == null || blank(event.sdpBody())) {
            return;
        }
        synchronized (calls) {
            Call call = calls.computeIfAbsent(event.callId(), Call::new);
            call.ueUri = originating ? event.fromUri() : event.toUri();
            call.originating = originating;
            call.pendingOffer = event.sdpBody();
            call.pendingOfferSource = originating ? RxSdpSource.UPLINK : RxSdpSource.DOWNLINK;
        }
    }

    /** In-dialog re-INVITE: a new offer is paired with the answer in the response. */
    public void onReinvite(SipInviteEvent event) {
        rememberOffer(event == null ? null : event.callId(), event == null ? null : event.fromUri(),
                event == null ? null : event.sdpBody());
    }

    /** UPDATE offer (RFC 3311): same offer/answer pairing as a re-INVITE. */
    public void onUpdate(SipUpdateEvent event) {
        rememberOffer(event == null ? null : event.callId(), event == null ? null : event.fromUri(),
                event == null ? null : event.sdpBody());
    }

    private void rememberOffer(String callId, String fromUri, String sdp) {
        if (blank(callId) || blank(sdp)) {
            return;
        }
        synchronized (calls) {
            Call call = calls.get(callId);
            if (call == null) {
                return;
            }
            call.pendingOffer = sdp;
            call.pendingOfferSource = fromUri != null && fromUri.equals(call.ueUri)
                    ? RxSdpSource.UPLINK : RxSdpSource.DOWNLINK;
        }
    }

    /**
     * Response carrying an SDP answer: start/queue the AAR and hold the response.
     *
     * @return true when the response was taken over (it must not be relayed by the caller)
     */
    public boolean onResponse(SipResponseEvent event, RaCommandPort sipPort) {
        if (event == null || blank(event.sdpBody()) || sipPort == null) {
            return false;
        }
        RxClient client = rx;
        if (client == null) {
            return false;
        }
        String callId = event.callId();
        String offer;
        RxSdpSource offerSource;
        boolean initial;
        synchronized (calls) {
            Call call = calls.get(callId);
            if (call == null) {
                return false;
            }
            if (event.isSuccess() || event.isProvisional()) {
                offer = call.pendingOffer;
                offerSource = call.pendingOfferSource;
                if (offer == null) {
                    return false;
                }
                initial = !call.initialAarStarted;
                if (initial) {
                    call.initialAarStarted = true;
                }
                call.held.addLast(new HeldResponse(event));
            } else {
                // A final error answer ends the pending offer exchange.
                call.pendingOffer = null;
                return false;
            }
        }
        RxSdpSource answerSource = offerSource == RxSdpSource.UPLINK
                ? RxSdpSource.DOWNLINK : RxSdpSource.UPLINK;
        List<DiameterAvp> media;
        java.net.InetAddress ueAddress;
        try {
            media = RxSdpMapper.mapFinalServiceInformation(
                    offer, event.sdpBody(), offerSource, answerSource,
                    config.operatorDefaultBandwidthBps());
            ueAddress = ueAddress(offerSource == RxSdpSource.UPLINK ? offer : event.sdpBody());
        } catch (RxProtocolException e) {
            // Coordinator fix (turn 8): an unmappable SDP answer must not silently
            // relay without policy when Rx is explicitly enabled. The initial
            // answer follows the same explicit sf.ims.rx.no-answer policy as a
            // timed-out AAA: RELEASE answers 503, CONTINUE relays. This is a
            // local failure (no AAA and no IP-CAN indication was ever received),
            // so TS 24.229 §5.2.7.2 does not cover it; the RELEASE policy is
            // the recorded option there.
            // A failed update keeps relaying (the AAA-refusal path does the same;
            // the old policy stays in force).
            synchronized (calls) {
                Call call = calls.get(callId);
                if (call != null) {
                    call.held.pollLast();
                    if (initial) {
                        call.initialAarStarted = false;
                    }
                }
            }
            if (initial && config.policy() == RxNoAnswerPolicy.RELEASE) {
                LOG.warn("[P-CSCF] Rx mapping failed for callId={} ({}): sf.ims.rx.no-answer=RELEASE, answering 503",
                        callId, e.getMessage());
                send(new SendResponse(callId, 503, "Service Unavailable"));
                endCall(callId);
                return true;
            }
            LOG.warn("[P-CSCF] Rx mapping failed for callId={} ({}): relaying without a new policy (sf.ims.rx.no-answer={})",
                    callId, e.getMessage(), config.policy());
            return false;
        }
        if (initial) {
            client.initial(afSessionId(callId), ueAddress, media, this::onAarResult);
        } else {
            client.update(afSessionId(callId), media, this::onAarResult);
        }
        // Remember the generated Diameter Session-Id: the ASR release listener runs after the
        // Rx client has already forgotten the session, so it cannot look it up there.
        client.diameterSessionId(afSessionId(callId)).ifPresent(sid -> {
            synchronized (calls) {
                Call call = calls.get(callId);
                if (call != null) {
                    call.diameterSessionId = sid;
                }
            }
        });
        return true;
    }

    /**
     * UE address for Framed-IP-Address (TS 29.214 §4.4.1). The first {@code c=} line of the
     * SDP received from the UE side is used; a media-level override is not needed for the
     * address the PCRF binds the IP-CAN session with.
     */
    private static java.net.InetAddress ueAddress(String ueSdp) throws RxProtocolException {
        for (String raw : ueSdp.split("\\r\\n|\\n|\\r")) {
            String line = raw.trim();
            if (!line.startsWith("c=")) {
                continue;
            }
            String[] parts = line.substring(2).trim().split("\\s+");
            if (parts.length != 3 || !"IN".equalsIgnoreCase(parts[0])) {
                throw new RxProtocolException("Unsupported UE c= line: " + line);
            }
            try {
                return java.net.InetAddress.getByName(parts[2]);
            } catch (java.net.UnknownHostException e) {
                throw new RxProtocolException("Malformed UE address in SDP c= line", e);
            }
        }
        throw new RxProtocolException("No UE address in the SDP c= line");
    }

    /** BYE/CANCEL: end the AF session (STR) if one is still open. */
    public void endCall(String callId) {
        if (blank(callId)) {
            return;
        }
        RxClient client = rx;
        Call call;
        synchronized (calls) {
            call = calls.get(callId);
            if (call == null || call.terminating) {
                return;
            }
            call.terminating = true;
        }
        if (client == null || !call.initialAarStarted) {
            remove(callId);
            return;
        }
        client.terminate(call.afSessionId, result -> {
            if (!result.successful()) {
                LOG.info("[P-CSCF] Rx termination callId={} outcome={} code={}",
                        callId, result.outcome(), result.resultCode());
            }
            remove(callId);
        });
    }

    // --- Diameter events --------------------------------------------------

    public void onDiameterRequest(DiameterRequestEvent event) {
        RxClient client = rx;
        if (client != null) {
            client.onRequest(event);
        }
    }

    public void onDiameterAnswer(DiameterAnswerEvent event) {
        RxClient client = rx;
        if (client != null) {
            client.onAnswer(event);
        }
    }

    public void onDiameterTimeout(DiameterTimeoutEvent event) {
        RxClient client = rx;
        if (client != null) {
            client.onTimeout(event);
        }
    }

    // --- continuations ----------------------------------------------------

    private void onAarResult(RxClient.RxResult result) {
        String callId = result.afSessionId().substring("af-".length());
        HeldResponse held;
        boolean initial;
        boolean originating;
        synchronized (calls) {
            Call call = calls.get(callId);
            if (call == null) {
                LOG.warn("[P-CSCF] Rx result for unknown callId={}", callId);
                return;
            }
            held = call.held.pollFirst();
            originating = call.originating;
            initial = !call.established;
            if (result.successful()) {
                call.established = true;
            }
        }
        if (held == null) {
            LOG.warn("[P-CSCF] Rx result without a held response callId={} outcome={}",
                    callId, result.outcome());
            return;
        }
        if (!result.successful()) {
            LOG.warn("[P-CSCF] Rx {} for callId={} outcome={} code={}",
                    result.requestType(), callId, result.outcome(), result.resultCode());
            if (initial && result.shouldRelease()) {
                int status = refusalStatus(result, originating);
                send(new SendResponse(callId, status,
                        status == 500 ? "Server Internal Error" : "Service Unavailable"));
                endCall(callId);
                return;
            }
        }
        send(SendResponse.relay(held.event()));
    }

    /**
     * SIP status for a refused initial AAR (REVIEW-20261219-0727 finding 1).
     *
     * <p>TS 24.229 §5.2.7.2 (UE-originating case): when the P-CSCF receives an
     * indication from the IP-CAN (via the PCRF) that the requested resources
     * cannot be granted and the indication carries no acceptable bandwidth, it
     * shall return 503 only when the P-CSCF is overloaded by SIP requests, and
     * 500 otherwise. This coordinator has no SIP-overload signal, so a received
     * AAA refusal ({@code REFUSED}) on a UE-originating INVITE takes 500. That
     * is the only outcome §5.2.7.2 covers: timeouts/link-down/send-failure and
     * aborts are local failures with no indication received, governed by the
     * {@code sf.ims.rx.no-answer} policy, and keep 503 under RELEASE.</p>
     *
     * <p>Terminating refusals keep 503: no clause in the tree maps them, and
     * TS 29.214 Annex A.22 only recommends ("should") 503 for the terminating
     * P-CSCF health-monitoring case — the tension with §5.2.7.2's "shall" is
     * recorded in the w12 report and as OPEN-ISSUES P1-34.</p>
     */
    private static int refusalStatus(RxClient.RxResult result, boolean originating) {
        return refusalStatus(originating, result.outcome());
    }

    private static int refusalStatus(boolean originating, RxClient.RxOutcome outcome) {
        if (originating && outcome == RxClient.RxOutcome.REFUSED) {
            return 500;
        }
        return 503;
    }

    private void onPcrfRelease(RxClient.RxRelease release) {
        if (!release.asaSent()) {
            LOG.error("[P-CSCF] ASA could not be sent for Rx session={}", release.diameterSessionId());
        }
        String callId = callIdFor(release.diameterSessionId());
        if (callId == null) {
            LOG.warn("[P-CSCF] PCRF abort for unknown Rx session={}", release.diameterSessionId());
            return;
        }
        LOG.info("[P-CSCF] PCRF abort session={} cause={}: ending callId={}",
                release.diameterSessionId(), release.abortCause(), callId);
        send(new SendBye(callId));
        remove(callId);
    }

    private void onPcrfNotification(RxClient.RxNotification notification) {
        if (!notification.raaSent()) {
            LOG.error("[P-CSCF] RAA could not be sent for Rx session={}",
                    notification.diameterSessionId());
        }
        boolean bearerGone = notification.specificActions().stream().anyMatch(
                a -> a == SPECIFIC_ACTION_LOSS_OF_BEARER || a == SPECIFIC_ACTION_RELEASE_OF_BEARER);
        boolean allocationFailed = notification.specificActions().stream()
                .anyMatch(a -> a == SPECIFIC_ACTION_FAILED_RESOURCES_ALLOCATION);
        LOG.info("[P-CSCF] PCRF RAR session={} actions={} abort={} bearerGone={} allocationFailed={}",
                notification.diameterSessionId(), notification.specificActions(),
                notification.abortCause(), bearerGone, allocationFailed);
        if (bearerGone) {
            String callId = callIdFor(notification.diameterSessionId());
            if (callId != null) {
                send(new SendBye(callId));
                remove(callId);
            }
        } else if (allocationFailed) {
            onFailedResourcesAllocation(notification.diameterSessionId());
        }
    }

    /**
     * TS 29.214 §4.4.1 line 1012 / §5.3.13 lines 2736-2739: the resources provisioned for
     * the media could not be allocated. While the SIP session is still being set up the held
     * response is answered as for a received refusal (TS 24.229 §5.2.7.2: UE-originating 500
     * because this P-CSCF has no SIP-overload signal; terminating 503 as the Annex A.22
     * option). An established call has no resources left, so it is released.
     */
    private void onFailedResourcesAllocation(String diameterSessionId) {
        String callId = callIdFor(diameterSessionId);
        if (callId == null) {
            LOG.warn("[P-CSCF] failed-resources RAR for unknown Rx session={}", diameterSessionId);
            return;
        }
        HeldResponse held;
        boolean originating;
        synchronized (calls) {
            Call call = calls.get(callId);
            if (call == null) {
                return;
            }
            originating = call.originating;
            held = call.held.pollFirst();
        }
        if (held == null) {
            LOG.warn("[P-CSCF] resources could not be allocated for established callId={}:"
                    + " releasing it", callId);
            send(new SendBye(callId));
            endCall(callId);
            return;
        }
        int status = refusalStatus(originating, RxClient.RxOutcome.REFUSED);
        send(new SendResponse(callId, status,
                status == 500 ? "Server Internal Error" : "Service Unavailable"));
        endCall(callId);
    }

    // --- helpers ----------------------------------------------------------

    private String afSessionId(String callId) {
        return "af-" + callId;
    }

    private String callIdFor(String diameterSessionId) {
        synchronized (calls) {
            for (Call call : calls.values()) {
                if (diameterSessionId.equals(call.diameterSessionId)) {
                    return call.callId;
                }
            }
        }
        RxClient client = rx;
        if (client == null) {
            return null;
        }
        synchronized (calls) {
            for (Call call : calls.values()) {
                Optional<String> sid = client.diameterSessionId(afSessionId(call.callId));
                if (sid.isPresent() && sid.get().equals(diameterSessionId)) {
                    return call.callId;
                }
            }
        }
        return null;
    }

    private void remove(String callId) {
        List<HeldResponse> held;
        synchronized (calls) {
            Call call = calls.remove(callId);
            held = call == null ? List.of() : List.copyOf(call.held);
        }
        // Never drop an in-flight SIP response: the far end still waits for it.
        for (HeldResponse response : held) {
            send(SendResponse.relay(response.event()));
        }
    }

    private void send(com.microjainslee.ra.sipservlet.command.SipOutboundCommand command) {
        RaCommandPort port = sip;
        if (port == null) {
            LOG.warn("[P-CSCF] SIP command {} dropped: sip port not bound", command);
            return;
        }
        port.sendCommand(command);
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }

    @Override
    public void close() {
        RxClient client = rx;
        rx = null;
        if (client != null) {
            client.close();
        }
        synchronized (calls) {
            calls.clear();
        }
    }
}
