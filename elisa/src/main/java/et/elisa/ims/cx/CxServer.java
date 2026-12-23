package et.elisa.ims.cx;

import com.microjainslee.api.RaCommandPort;
import com.microjainslee.ra.diameter.command.SendDiameterAnswer;
import com.microjainslee.ra.diameter.events.DiameterRequestEvent;
import et.elisa.ims.config.ImsRoleFlags;
import et.elisa.ims.hss.HssLiteService;
import et.elisa.ims.reg.BindingStore;
import et.elisa.ims.reg.RegEventService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * Cx server side of the Diameter application (TS 29.229).
 *
 * <p>When this JVM is the HSS ({@code sf.ims.role.hss}) it answers UAR / MAR / SAR / LIR.
 * The S-CSCF side answers the server-initiated RTR (304) and PPR (305) after acting on
 * them (network deregistration / profile update).</p>
 */
@ApplicationScoped
public class CxServer {

    private static final Logger LOG = LogManager.getLogger(CxServer.class);

    @Inject ImsRoleFlags roles;
    @Inject HssLiteService hss;
    @Inject BindingStore bindings;
    @Inject CxUserDataStore userData;
    @Inject RegEventService regEvent;

    private volatile RaCommandPort diameterRa;

    public void bindDiameter(RaCommandPort port) {
        this.diameterRa = port;
    }

    public void onRequest(DiameterRequestEvent req) {
        if (req == null || req.applicationId() != CxCodec.CX_APP_ID) {
            return;
        }
        Map<Integer, String> avps = req.avps() == null ? Map.of() : req.avps();
        switch (req.commandCode()) {
            case CxCodec.RTR -> {
                handleRtr(req, avps);
                return;
            }
            case CxCodec.PPR -> {
                handlePpr(req, avps);
                return;
            }
            default -> { }
        }
        if (!roles.hss()) {
            return;
        }
        String impi = avps.getOrDefault(CxCodec.USER_NAME, "");
        String impu = avps.getOrDefault(CxCodec.PUBLIC_IDENTITY, "");
        Map<Integer, String> ans = switch (req.commandCode()) {
            case CxCodec.UAR -> hss.handleUar(impi, impu);
            case CxCodec.MAR -> hss.handleMar(impi, impu, avps.get(CxCodec.SERVER_NAME),
                    req.originHost(), req.originRealm(), req.sessionId(),
                    avps.get(CxCodec.SIP_AUTHORIZATION));
            case CxCodec.SAR -> {
                int type = assignmentType(avps);
                if (type < 0) {
                    LOG.warn("Cx SAR with invalid Server-Assignment-Type={} session={}",
                            avps.get(CxCodec.SERVER_ASSIGNMENT_TYPE), req.sessionId());
                    List<com.microjainslee.ra.diameter.avp.DiameterAvp> received = req.avpsStructured();
                    com.microjainslee.ra.diameter.avp.DiameterAvp offending = received == null ? null
                            : received.stream()
                                    .filter(a -> a.code() == CxCodec.SERVER_ASSIGNMENT_TYPE
                                            && a.vendorId() == CxCodec.VENDOR_3GPP)
                                    .findFirst().orElse(null);
                    if (offending == null) {
                        // Coordinator fix (turn 85): RFC 6733 section 7 bullets (:4946-4948) +
                        // section 7.1.5 Permanent Failures (:5176-5180) still require the
                        // 5004 answer; synthesize the offending AVP from the received string
                        // value instead of sending no answer at all.
                        LOG.warn("Cx SAR invalid Server-Assignment-Type lacks structured AVP 614; "
                                + "synthesizing Failed-AVP from the received value session={}", req.sessionId());
                        offending = com.microjainslee.ra.diameter.avp.DiameterAvp.utf8(
                                CxCodec.SERVER_ASSIGNMENT_TYPE, CxCodec.VENDOR_3GPP,
                                String.valueOf(avps.get(CxCodec.SERVER_ASSIGNMENT_TYPE)), true);
                    }
                    // RFC 6733 §7 bullets (lines 4946-4948) + §7.1.5 Permanent
                    // Failures (lines 5176-5180) require the offending AVP inside
                    // Failed-AVP. §7.5 (lines 5352, 5397-5399)
                    // defines code 279 as Grouped; its AVP flag table (line 3152) requires M
                    // and forbids V. TS 29.229 Table 6.3.1 (line 1308) assigns AVP 614 type
                    // Enumerated and requires M,V; §6.3.15 (lines 1558-1560) defines it. Copy
                    // the received AVP object so Failed-AVP preserves its exact type, flags and
                    // value. This is RFC base 5004 INVALID_AVP_VALUE, not Cx roaming error 5004;
                    // RFC §7 bullets + §7.1.5 govern this malformed-value response.
                    sendAnswer(req, 5004, Map.of(),
                            com.microjainslee.ra.diameter.avp.DiameterAvp.grouped(
                                    279, 0L, true, List.of(offending)));
                    yield null;
                }
                yield hss.handleSar(impi, impu, type);
            }
            case CxCodec.LIR -> hss.handleLir(impu);
            default -> Map.of(CxCodec.RESULT_CODE, "3001");
        };
        if (ans != null) {
            answer(req, parseResult(ans), ans);
        }
    }

    /**
     * RTR (TS 29.229 §6.1.10): the HSS terminates the registration. Drop every
     * IMPU binding and the cached user profile, then answer RTA.
     */
    private void handleRtr(DiameterRequestEvent req, Map<Integer, String> avps) {
        String impi = avps.get(CxCodec.USER_NAME);
        List<String> impus = identities(avps.get(CxCodec.PUBLIC_IDENTITY));
        if (impus.isEmpty() && userData != null) {
            impus = userData.impusForPrivateId(impi);
        }
        boolean matched = false;
        for (String impu : impus) {
            if (userData != null && userData.find(impu).isPresent()) {
                matched = true;
            }
            if (bindings != null && bindings.remove(impu) > 0) {
                matched = true;
            }
            if (userData != null) {
                userData.removeSubscription(impu);
            }
            // TS 24.229 §5.4.1.5: one NOTIFY to every subscriber of the reg event package
            // (the contact element carries no <uri> here — the RTR names the IMPU, not a contact).
            if (regEvent != null) {
                regEvent.notifyDeregistered(impu, null);
            }
        }
        if (!matched) {
            LOG.warn("Cx RTR for unknown subscription impi={} impus={} — answering USER_UNKNOWN",
                    impi, impus);
            answer(req, CxCodec.ERROR_USER_UNKNOWN, Map.of());
            return;
        }
        LOG.info("Cx RTR deregistered impi={} impus={} reason={}", impi, impus,
                avps.get(CxCodec.DEREGISTRATION_REASON));
        answer(req, CxCodec.SUCCESS, Map.of());
    }

    /**
     * PPR (TS 29.229 §6.1.11): new User-Data for a registered subscription. A profile
     * that cannot be parsed is refused with DIAMETER_ERROR_NOT_SUPPORTED_USER_DATA.
     */
    private void handlePpr(DiameterRequestEvent req, Map<Integer, String> avps) {
        String impi = avps.get(CxCodec.USER_NAME);
        String xml = avps.get(CxCodec.USER_DATA);
        try {
            CxUserData data = CxUserData.parse(xml);
            if (userData != null) {
                userData.put(data);
            }
            LOG.info("Cx PPR profile updated impi={} impus={}", impi, data.impus());
            answer(req, CxCodec.SUCCESS, Map.of());
        } catch (RuntimeException ex) {
            LOG.error("Cx PPR refused impi={} session={}: {}", impi, req.sessionId(), ex.toString());
            answer(req, CxCodec.NOT_SUPPORTED_USER_DATA, Map.of());
        }
    }

    private void answer(DiameterRequestEvent req, long resultCode, Map<Integer, String> avps) {
        if (!CxCodec.experimental(req.commandCode(), resultCode)) {
            sendAnswer(req, resultCode, avps);
            return;
        }
        sendAnswer(req, 0, avps, com.microjainslee.ra.diameter.avp.DiameterAvp.grouped(297, 0L, true, List.of(
                com.microjainslee.ra.diameter.avp.DiameterAvp.u32(266, 0L, CxCodec.VENDOR_3GPP, true),
                com.microjainslee.ra.diameter.avp.DiameterAvp.u32(298, 0L, resultCode, true))));
    }

    private void sendAnswer(DiameterRequestEvent req, long resultCode, Map<Integer, String> avps,
                            com.microjainslee.ra.diameter.avp.DiameterAvp... more) {
        RaCommandPort port = diameterRa;
        if (port == null) {
            LOG.warn("CxServer: diameter-ra unbound, cannot answer cmd={} session={}",
                    req.commandCode(), req.sessionId());
            return;
        }
        long rc = resultCode;
        java.util.List<com.microjainslee.ra.diameter.avp.DiameterAvp> wire;
        boolean unencodable = false;
        try {
            wire = CxCodec.toAnswerWire(avps);
        } catch (RuntimeException ex) {
            LOG.error("Cx answer encoding failed cmd={} session={}: {}",
                    req.commandCode(), req.sessionId(), ex.toString(), ex);
            unencodable = true;
            rc = 0;
            wire = CxCodec.toAnswerWire(Map.of());
        }
        if (unencodable) {
            // TS 29.229 §6.2 (:1167-1170): a result code defined in this specification travels in
            // Experimental-Result with Result-Code absent. 5012 (§6.2.2.12) is Cx-defined, so the
            // fallback is wrapped too, and the AVPs that could not be encoded are dropped rather
            // than mixed with a different Experimental-Result from `more`.
            if (CxCodec.experimental(req.commandCode(), 5012)) {
                wire.add(com.microjainslee.ra.diameter.avp.DiameterAvp.grouped(297, 0L, true, List.of(
                        com.microjainslee.ra.diameter.avp.DiameterAvp.u32(266, 0L, CxCodec.VENDOR_3GPP, true),
                        com.microjainslee.ra.diameter.avp.DiameterAvp.u32(298, 0L, 5012, true))));
            } else {
                rc = 5012; // RFC 6733 §7.1 base DIAMETER_UNABLE_TO_COMPLY
            }
        } else {
            wire.addAll(List.of(more));
        }
        port.sendCommand(new SendDiameterAnswer(req.sessionId(), CxCodec.CX_APP_ID,
                req.commandCode(), rc, req.hopByHopId(), req.endToEndId(),
                Map.of(), wire));
    }

    /** @return the TS 29.228 Server-Assignment-Type, or -1 when the AVP is malformed */
    private static int assignmentType(Map<Integer, String> avps) {
        String raw = avps.get(CxCodec.SERVER_ASSIGNMENT_TYPE);
        if (raw == null || raw.isBlank()) {
            return CxCodec.SAT_REGISTRATION;
        }
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /** One or more Public-Identity values (comma separated is tolerated). */
    static List<String> identities(String raw) {
        List<String> out = new ArrayList<>();
        if (raw == null || raw.isBlank()) {
            return out;
        }
        for (String part : raw.split(",")) {
            String s = part.trim();
            if (!s.isEmpty()) {
                out.add(s);
            }
        }
        return out;
    }

    private static long parseResult(Map<Integer, String> ans) {
        try {
            return Long.parseLong(ans.getOrDefault(CxCodec.RESULT_CODE, "2001"));
        } catch (NumberFormatException e) {
            return 2001;
        }
    }
}
