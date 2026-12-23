package et.epc.host.sbb;

import com.microjainslee.api.RaCommandPort;
import com.microjainslee.ra.diameter.events.DiameterAnswerEvent;
import com.microjainslee.ra.diameter.events.DiameterTimeoutEvent;
import com.microjainslee.ra.gtpv2c.Gtpv2Ie;
import com.microjainslee.ra.gtpv2c.Gtpv2Ies;
import com.microjainslee.ra.gtpv2c.Gtpv2Message;
import com.microjainslee.ra.gtpv2c.Gtpv2MessageType;
import com.microjainslee.ra.gtpv2c.command.SendGtpv2Message;
import et.epc.api.ApnConfig;
import et.epc.api.Fteid;
import et.epc.api.Imsi;
import et.epc.api.QosProfile;
import et.epc.api.diameter.GxAvp;
import et.epc.pcef.PolicyDecision;
import et.epc.pgwc.CreateSessionResult;
import et.epc.pgwc.PgwControl;
import et.epc.pgwc.WirePcrfClient;
import et.epc.sgwc.GtpcShapes;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * PGW-C side of S5-C Create Session with the Gx IP-CAN session establishment and
 * the Sxb PFCP establishment in between (TS 23.401 §5.3.2.1 steps 13-15,
 * TS 29.212 §4.5.1, TS 29.244 §7.5.2), as a two-phase micro-jainslee procedure:
 *
 * <pre>
 *  S5-C Create Session Request  (GtpGatewaySbb)      → allocate UE IP / TEIDs / Charging-Id,
 *                                                       CCR-I, return
 *  Gx CCA                       (DiameterGatewaySbb) → Sxb Establishment, return
 *  Tx timeout                   (DiameterGatewaySbb) → release, S5-C Response cause 73
 *                                                       (or local policy if EPC_PCRF_NO_ANSWER=local)
 *  CCA Result-Code ≠ 2001 / send failure               → release, S5-C Response cause 73
 *  Sxb Establishment Response    (GtpGatewaySbb)      → Cause 1: S5-C Response accepted
 *  Sxb timer / Cause ≠ 1         (PgwControl)          → release everything, S5-C Response cause 73
 * </pre>
 *
 * No step blocks a SLEE thread. Without a wire PCRF configured the session
 * reaches the Sxb phase at once with the synchronous policy; a wire PCRF that is
 * not CEA-ready is treated like one that does not answer. The pending maps are in-flight state of this node only: if the node
 * dies mid-procedure the SGW-C's T3/N3 retransmission reaches whichever node
 * owns the service address next.
 */
public final class PgwS5cProcedure {

    private static final Logger LOG = LogManager.getLogger(PgwS5cProcedure.class);

    /** TS 29.274 §8.4 cause 73 "No resources available" for a PCRF/PFCP rejection. */
    static final int CAUSE_PCRF_REJECTED = 73;

    private record Pending(PgwControl.Allocation alloc, Imsi imsi, ApnConfig apn, Gtpv2Message req,
                           InetSocketAddress peer, Fteid sgwS5c, Fteid sgwS5u, int ebi) {}

    private final PgwControl pgw;
    private final java.util.function.Supplier<WirePcrfClient> gxClient;
    private final RaCommandPort gtp;
    /** Gx session-id → procedure waiting for the CCA (phase 1). */
    private final Map<String, Pending> pendingByGx = new ConcurrentHashMap<>();
    /** Sxb CP SEID → procedure waiting for the PFCP Establishment Response (phase 1 done). */
    private final Map<Long, Pending> pendingBySxb = new ConcurrentHashMap<>();

    public PgwS5cProcedure(PgwControl pgw, WirePcrfClient gx, RaCommandPort gtp) {
        this(pgw, () -> gx, gtp);
    }

    /** The Gx client is wired after the SBBs (Diameter RA bootstrap); read it per procedure. */
    public PgwS5cProcedure(PgwControl pgw, java.util.function.Supplier<WirePcrfClient> gx, RaCommandPort gtp) {
        this.pgw = Objects.requireNonNull(pgw);
        this.gxClient = Objects.requireNonNull(gx);
        this.gtp = Objects.requireNonNull(gtp);
        // The PGW-C procedure owns the Gx seam of this node (CCR-I here, CCR-U from PgwControl).
        pgw.setGxPort(gx);
        // Sxb completions (PFCP response event and response timer) land here.
        pgw.addEstablishListener(this::onEstablishOutcome);
    }

    /** Phase 1, on the S5-C Create Session Request event. */
    public void begin(Gtpv2Message req, InetSocketAddress peer, Imsi imsi, ApnConfig apn,
                      Fteid sgwS5c, Fteid sgwS5u, int ebi) {
        if (hasPending(imsi, ebi)) {
            // Retransmission while the first attempt's phases still run: the
            // gtpv2c-ra cached response answers it once the first completes.
            LOG.debug("PgwS5cProcedure duplicate Create Session ignored imsi={} ebi={}",
                    imsi.digits(), ebi);
            return;
        }
        // UE re-attached without a Delete Session: terminate the old Gx session
        // of this PDN connection (CCR-T); PgwControl.allocate releases the old
        // PFCP session/checkpoint of [IMSI, EBI].
        long oldCharging = pgw.chargingId(imsi, ebi);
        if (oldCharging > 0) {
            terminate(imsi, apn.apn(), oldCharging);
        }
        WirePcrfClient gx = gxClient.get();
        boolean pcrfDown = gx != null && gx.wire() && !gx.canSend();
        if (pcrfDown && !gx.localPolicyOnNoAnswer()) {
            LOG.warn("PCRF not connected: S5-C Create Session rejected imsi={} apn={}", imsi.digits(), apn.apn());
            send(reject(new Pending(null, imsi, apn, req, peer, sgwS5c, sgwS5u, ebi)), peer);
            return;
        }
        if (pcrfDown) {
            LOG.warn("PCRF not connected: local policy used imsi={} apn={} (EPC_PCRF_NO_ANSWER=local)",
                    imsi.digits(), apn.apn());
        }
        if (gx == null || !gx.canSend()) {
            try {
                pgw.beginCreate(imsi, apn, ebi, sgwS5u,
                        alloc -> pendingBySxb.put(alloc.seid(), new Pending(alloc, imsi, apn, req, peer,
                                sgwS5c, sgwS5u, ebi)));
            } catch (RuntimeException e) {
                LOG.warn("PGW-C beginCreate failed: {}", e.toString());
                Pending p = new Pending(null, imsi, apn, req, peer, sgwS5c, sgwS5u, ebi);
                send(reject(p), peer);
            }
            return;
        }
        PgwControl.Allocation a = pgw.allocate(imsi, apn, ebi);
        String sid = gx.sessionIdFor(a.charging().value());
        Pending p = new Pending(a, imsi, apn, req, peer, sgwS5c, sgwS5u, ebi);
        pendingByGx.put(sid, p);
        String ueIpv4 = a.ue().ipv4() == null ? null : a.ue().ipv4().getHostAddress();
        String ueIpv6 = a.ue().ipv6Prefix() == null ? null : a.ue().ipv6Prefix().getHostAddress();
        // Keep the Gx session (event-trigger subscriptions, request number) before the CCR leaves.
        pgw.registerGxSession(sid, imsi, apn.apn(), ueIpv4, a.charging().value(), ebi);
        if (gx.sendCcr(imsi, apn.apn(), ueIpv4, ueIpv6, a.charging().value(),
                GxAvp.REQUEST_INITIAL, 0).isEmpty()) {
            if (pendingByGx.remove(sid) != null) {
                pgw.endGxSession(a.charging().value());
                noPolicy(p, sid, gx.localPolicyOnNoAnswer());
            }
        }
    }

    /** The CCR got no answer: reject the PDN connection, or take the local policy when configured so. */
    private void noPolicy(Pending p, String sid, boolean local) {
        if (local) {
            LOG.warn("Gx no answer sid={}: local policy used (EPC_PCRF_NO_ANSWER=local)", sid);
            finish(p, localPolicy(p.apn().apn()));
            return;
        }
        LOG.warn("Gx no answer sid={}: S5-C Create Session rejected", sid);
        if (p.alloc() != null) {
            pgw.endGxSession(p.alloc().charging().value());
            pgw.release(p.alloc());
        }
        send(reject(p), p.peer());
    }

    /** Phase 2, on the Gx CCA event. @return false when the answer is not one of ours. */
    public boolean onCca(DiameterAnswerEvent cca) {
        if (!WirePcrfClient.isCca(cca)) {
            return false;
        }
        Pending p = pendingByGx.remove(cca.sessionId());
        if (p == null) {
            // Not an INITIAL answer: a CCA-U of a bearer-loss CCR-U (or a late duplicate).
            return pgw.onGxAnswer(cca);
        }
        PolicyDecision policy = gxClient.get().decision(p.apn().apn(), cca);
        if (policy == null) {
            LOG.warn("Gx CCA rc={} sid={} — S5-C Create Session rejected", cca.resultCode(), cca.sessionId());
            pgw.endGxSession(p.alloc().charging().value());
            pgw.release(p.alloc());
            send(reject(p), p.peer());
            return true;
        }
        // PCRF subscription set (Event-Trigger), installed rules and default bearer QoS.
        pgw.onGxInitialAnswer(cca.sessionId(), p.apn().apn(), cca);
        LOG.info("Gx CCA sid={} qci={} apn-ambr={}/{} rules={}", cca.sessionId(), policy.qos().qci(),
                policy.qos().apnAmbrUlBps(), policy.qos().apnAmbrDlBps(), policy.rules().size());
        finish(p, policy);
        return true;
    }

    /** Phase 2 when the PCRF stays silent past the Tx timer. */
    public boolean onTimeout(DiameterTimeoutEvent t) {
        if (t.applicationId() != GxAvp.APP_ID || t.commandCode() != GxAvp.CC_CMD) {
            return false;
        }
        Pending p = pendingByGx.remove(t.sessionId());
        if (p == null) {
            // The CCR-U's Tx timer: the Gx session is marked failed, the S5 procedure is untouched.
            return pgw.onGxTimeout(t);
        }
        noPolicy(p, t.sessionId(), gxClient.get().localPolicyOnNoAnswer());
        return true;
    }

    /**
     * Sxb phase completion (PFCP Establishment Response or the PgwControl
     * response timer), delivered by {@link PgwControl} to its listeners.
     * Cause 1 answers the S5-C Create Session accepted; anything else was
     * already released by PgwControl and is answered with cause 73.
     *
     * @return false when the SEID is not one of ours (another consumer owns it)
     */
    public boolean onEstablishOutcome(PgwControl.EstablishOutcome outcome) {
        Pending p = pendingBySxb.remove(outcome.seid());
        if (p == null) {
            return false;
        }
        if (outcome.accepted()) {
            answer(p, outcome.result());
        } else {
            LOG.warn("Sxb establishment failed seid={} pfcpCause={} — S5-C Create Session rejected",
                    outcome.seid(), outcome.pfcpCause());
            if (p.alloc() != null) {
                pgw.endGxSession(p.alloc().charging().value());
            }
            send(reject(p), p.peer());
        }
        return true;
    }

    /** CCR-T for a PDN connection that went (fire-and-forget; the CCA is only logged). */
    public void terminate(Imsi imsi, String apn, long chargingId) {
        WirePcrfClient gx = gxClient.get();
        var session = pgw.gxSessionByChargingId(chargingId);
        if (gx != null && chargingId > 0 && session.isPresent()) {
            long requestNumber = session.get().nextRequestNumber();
            if (pgw.endGxSession(chargingId)) {
                gx.sendCcrTermination(imsi, apn, chargingId, requestNumber);
            }
        }
    }

    public int pendingCount() {
        return pendingByGx.size() + pendingBySxb.size();
    }

    private boolean hasPending(Imsi imsi, int ebi) {
        for (Pending p : pendingByGx.values()) {
            if (p.imsi().equals(imsi) && p.ebi() == ebi) {
                return true;
            }
        }
        for (Pending p : pendingBySxb.values()) {
            if (p.imsi().equals(imsi) && p.ebi() == ebi) {
                return true;
            }
        }
        return false;
    }

    /** Move to the Sxb phase: send the establishment, answer on its outcome. */
    private void finish(Pending p, PolicyDecision policy) {
        pendingBySxb.put(p.alloc().seid(), p);
        try {
            pgw.beginEstablish(p.alloc(), p.sgwS5u(), policy);
        } catch (RuntimeException e) {
            pendingBySxb.remove(p.alloc().seid());
            LOG.warn("PGW-C beginEstablish failed: {}", e.toString());
            send(reject(p), p.peer());
        }
    }

    private void answer(Pending p, CreateSessionResult r) {
        pgw.registerS5c(r.pgwS5c().teid(),
                new PgwControl.S5cPeer(p.imsi(), p.apn().apn(), p.ebi(), p.sgwS5c()));
        send(response(p.req(), p.sgwS5c(), p.ebi(), r), p.peer());
    }

    private PolicyDecision localPolicy(String apn) {
        return "ims".equalsIgnoreCase(apn) ? PolicyDecision.ims() : PolicyDecision.staticDefault();
    }

    private void send(Gtpv2Message msg, InetSocketAddress peer) {
        gtp.sendCommand(new SendGtpv2Message(msg, peer));
    }

    private static Gtpv2Message reject(Pending p) {
        return new Gtpv2Message(Gtpv2MessageType.CREATE_SESSION_RESPONSE, p.sgwS5c().teid(), p.req().sequence(),
                p.req().recovery(), List.of(Gtpv2Ies.cause(CAUSE_PCRF_REJECTED)));
    }

    /**
     * S5-C Create Session Response (TS 29.274 Table 7.2.2-1, S5/S8): Cause, PGW S5/S8 F-TEID for
     * the GTP-based control plane interface (instance 1 — the "Sender F-TEID for Control Plane" at
     * instance 0 is the S11/S4 shape, not S5/S8, Table 7.2.2-1), PAA, APN-AMBR, Bearer Context
     * {EBI, Cause, S5/S8-U PGW F-TEID, Bearer QoS from the policy, Charging-Id}, PCO. Header TEID =
     * the SGW-C's S5-C TEID (§5.5.2).
     */
    static Gtpv2Message response(Gtpv2Message req, Fteid sgwS5c, int ebi, CreateSessionResult r) {
        List<Gtpv2Ie> ies = new ArrayList<>();
        ies.add(Gtpv2Ies.causeAccepted());
        ies.add(GtpcShapes.fteid(1, r.pgwS5c()));
        if (r.ue().ipv4() != null) {
            ies.add(new Gtpv2Ie(Gtpv2Ie.PDN_ADDRESS, 0, Gtpv2Ies.encodePaa(r.ue().ipv4())));
        }
        QosProfile q = r.policy().qos();
        ies.add(new Gtpv2Ie(GtpcShapes.AMBR, 0, ambr(q.apnAmbrUlBps(), q.apnAmbrDlBps())));
        List<Gtpv2Ie> bearer = new ArrayList<>();
        bearer.add(GtpcShapes.fteid(2, r.pgwS5u()));
        bearer.add(new Gtpv2Ie(GtpcShapes.BEARER_QOS, 0, bearerQos(q)));
        bearer.add(new Gtpv2Ie(Gtpv2Ie.CHARGING_ID, 0, ByteBuffer.allocate(4)
                .putInt((int) r.chargingId().value()).array()));
        ies.add(GtpcShapes.bearerContext(ebi, GtpcShapes.CAUSE_ACCEPTED, bearer));
        if (!r.pco().isEmpty()) {
            ies.add(Gtpv2Ies.pco(r.pco()));
        }
        return new Gtpv2Message(Gtpv2MessageType.CREATE_SESSION_RESPONSE,
                sgwS5c.teid(), req.sequence(), req.recovery(), ies);
    }

    /** §8.7 AMBR: UL then DL, kbps, 4 octets each. */
    static byte[] ambr(long ulBps, long dlBps) {
        return ByteBuffer.allocate(8).putInt((int) (ulBps / 1000)).putInt((int) (dlBps / 1000)).array();
    }

    /**
     * §8.15 Bearer QoS (22 octets): PCI/PL/PVI, QCI, MBR UL/DL and GBR UL/DL (5 octets each, kbps).
     * Default bearer: no MBR/GBR. PCI bit = 1 means "may NOT pre-empt" (inverse of capability).
     */
    static byte[] bearerQos(QosProfile q) {
        byte[] v = new byte[22];
        int pci = q.preemptionCapability() ? 0 : 1;
        int pvi = q.preemptionVulnerability() ? 0 : 1;
        v[0] = (byte) ((pci << 6) | ((q.arpPriority() & 0x0f) << 2) | pvi);
        v[1] = (byte) q.qci();
        return v;
    }
}
