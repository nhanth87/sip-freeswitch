package et.epc.hss;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.microjainslee.api.OutboundCommand;
import com.microjainslee.ra.diameter.avp.DiameterAvp;
import com.microjainslee.ra.diameter.command.SendDiameterRequest;
import et.epc.api.ApnConfig;
import et.epc.api.Imsi;
import et.epc.api.PlmnId;
import et.epc.api.QosProfile;
import et.epc.api.SubscriberProfile;
import et.epc.crypto.Bytes;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Server-initiated S6a (CLR / PUR / IDR) and Cx (RTR / PPR) emission: HSS/Cx build
 * {@link SendDiameterRequest} and push them through {@link DiameterSenderPort} (the
 * Diameter RA command-port seam). Structures asserted without a container.
 */
class S6aServerInitTest {

    private static final Imsi IMSI = new Imsi("001010000000001");
    private static final PlmnId HOME = new PlmnId("001", "01");
    private static final String IMPI = "impi@001.01";
    private static final String IMPU = "sip:user001@001.01";
    private static final String SCSCF_NAME = "sip:scscf.ims.lab:5060";
    private static final String SCSCF_ORIGIN_HOST = "scscf-peer.ims.lab";
    private static final String SCSCF_ORIGIN_REALM = "peer.ims.lab";

    private final List<OutboundCommand> sent = new ArrayList<>();
    private HeapHssRepository repo;
    private CxService cx;

    @BeforeEach
    void setUp() {
        repo = new HeapHssRepository();
        HeapSecretStore secrets = new HeapSecretStore();
        secrets.put(IMSI, Bytes.parseHex("465b5ce8b199b49faa5f0a2ee238a6bc"),
                Bytes.parseHex("cd63cb71954a9f4fd48a2d31a7b7fba1"), Bytes.parseHex("8000"));
        repo.save(subscriber(IMSI));
        repo.saveImsIdentity(IMSI, IMPI, List.of(IMPU), "{}");
        cx = new CxService(repo, secrets).withSender(sent::add);
    }

    private void storeCxDialogue() {
        assertEquals(CxAvp.SUCCESS, cx.mar(IMPI, IMPU, SCSCF_NAME, SCSCF_ORIGIN_HOST,
                SCSCF_ORIGIN_REALM, 1, null, null).resultCode());
    }

    private static SubscriberRecord subscriber(Imsi imsi) {
        SubscriberRecord rec = new SubscriberRecord(new SubscriberProfile(
                imsi, "1234567890", true, HOME,
                List.of(ApnConfig.internet()), "internet", QosProfile.pilotDefault(), 0), 0);
        rec.setImpi("impi@001.01");
        rec.setImpus(List.of("sip:user001@001.01"));
        return rec;
    }

    private HssService hssBoundToMme() {
        HssService hss = new HssService(repo, new HeapSecretStore(), HOME)
                .withSender(sent::add);
        hss.handle(S6aMessage.builder(S6aCommand.ULR, true)
                .putUtf8(S6aAvp.USER_NAME, IMSI.digits())
                .putUtf8(S6aAvp.ORIGIN_HOST, "mme.eps.mnc001.mcc001")
                .build());
        return hss;
    }

    @Test
    void clrRequestTargetsServingMmeAndCarriesCancellationType() {
        SendDiameterRequest clr = hssBoundToMme().clrRequest(IMSI);
        assertEquals(S6aCommand.APP_ID, clr.applicationId());
        assertEquals(S6aCommand.CLR.code, clr.commandCode());
        assertEquals("mme.eps.mnc001.mcc001", clr.destinationHost());
        assertEquals("mme.epc.lab", clr.destinationRealm());
        assertEquals(IMSI.digits(), clr.avps().get(S6aAvp.USER_NAME));
        assertNotNull(clr.avps().get(S6aAvp.CANCELLATION_TYPE));
    }

    @Test
    void pushClrEmitsThroughSeam() {
        hssBoundToMme().pushClr(IMSI);
        SendDiameterRequest clr = last();
        assertEquals(S6aCommand.CLR.code, clr.commandCode());
        assertEquals("mme.eps.mnc001.mcc001", clr.destinationHost());
    }

    @Test
    void purRequestTargetsServingMme() {
        SendDiameterRequest pur = hssBoundToMme().purRequest(IMSI);
        assertEquals(S6aCommand.APP_ID, pur.applicationId());
        assertEquals(S6aCommand.PUR.code, pur.commandCode());
        assertEquals("mme.eps.mnc001.mcc001", pur.destinationHost());
        assertEquals(IMSI.digits(), pur.avps().get(S6aAvp.USER_NAME));
    }

    @Test
    void pushPurEmitsThroughSeam() {
        hssBoundToMme().pushPur(IMSI);
        assertEquals(S6aCommand.PUR.code, last().commandCode());
    }

    @Test
    void idrRequestCarriesStructuredSubscriptionData() {
        SendDiameterRequest idr = hssBoundToMme().idrRequest(IMSI);
        assertEquals(S6aCommand.APP_ID, idr.applicationId());
        assertEquals(S6aCommand.IDR.code, idr.commandCode());
        assertEquals("mme.eps.mnc001.mcc001", idr.destinationHost());
        assertEquals(IMSI.digits(), idr.avps().get(S6aAvp.USER_NAME));
        assertTrue(hasStructured(idr, S6aAvp.SUBSCRIPTION_DATA), "IDR must carry grouped Subscription-Data");
    }

    @Test
    void pushIdrEmitsThroughSeam() {
        hssBoundToMme().pushIdr(IMSI);
        assertEquals(S6aCommand.IDR.code, last().commandCode());
    }

    @Test
    void rtrRequestTargetsStoredDiameterOrigin() {
        storeCxDialogue();
        SendDiameterRequest rtr = cx.rtrRequest(IMPI, IMPU, 0);
        assertEquals(CxAvp.APPLICATION_ID, rtr.applicationId());
        assertEquals(CxAvp.RTR, rtr.commandCode());
        assertEquals(SCSCF_ORIGIN_HOST, rtr.destinationHost(),
                "TS 29.228 §8.1.1: Destination-Host is stored Origin-Host, never the SIP Server-Name host");
        assertEquals(SCSCF_ORIGIN_REALM, rtr.destinationRealm());
        // TS 29.229 §6.1.9, §6.3.16 lines 1666-1677: Deregistration-Reason is Grouped.
        assertTrue(rtr.avps().isEmpty());
        assertEquals(java.util.List.of(260, 277, CxAvp.USER_NAME, CxAvp.PUBLIC_IDENTITY, CxAvp.DEREGISTRATION_REASON),
                rtr.avpsStructured().stream().map(a -> a.code()).toList());
        var grouped = rtr.avpsStructured().get(4);
        assertEquals(DiameterAvp.Type.GROUPED, grouped.type());
        assertEquals(CxAvp.VENDOR_ID_3GPP, grouped.vendorId());
        var reason = grouped.children().get(0);
        assertEquals(CxAvp.REASON_CODE, reason.code());
        assertEquals(0L, reason.asUnsigned32());
    }

    @Test
    void pushRtrEmitsThroughSeam() {
        storeCxDialogue();
        assertEquals(CxAvp.SUCCESS, cx.sar(IMPI, IMPU, SCSCF_NAME, CxAvp.SAT_REGISTRATION).resultCode());
        cx.pushRtr(IMPI, IMPU, 2);
        SendDiameterRequest rtr = last();
        assertEquals(CxAvp.RTR, rtr.commandCode());
        assertEquals(SCSCF_ORIGIN_HOST, rtr.destinationHost());
        assertTrue(rtr.sessionId() != null && !rtr.sessionId().isBlank());
        assertEquals(CxService.STATE_NOT_REGISTERED, repo.find(IMSI).orElseThrow().impuRegState());
    }

    @Test
    void pprRequestCarriesUserDataStructured() {
        storeCxDialogue();
        SendDiameterRequest ppr = cx.pprRequest(IMPI, IMPU, "<IMSSubscription/>");
        assertEquals(CxAvp.APPLICATION_ID, ppr.applicationId());
        assertEquals(CxAvp.PPR, ppr.commandCode());
        assertEquals(SCSCF_ORIGIN_HOST, ppr.destinationHost());
        assertEquals(SCSCF_ORIGIN_REALM, ppr.destinationRealm());
        assertTrue(ppr.avps().isEmpty());
        // TS 29.229 §6.1.11 lines 1119-1143: no Public-Identity in a PPR.
        assertEquals(java.util.List.of(260, 277, CxAvp.USER_NAME, CxAvp.USER_DATA),
                ppr.avpsStructured().stream().map(a -> a.code()).toList());
        assertTrue(ppr.avpsStructured().stream().filter(a -> a.code() == CxAvp.USER_DATA)
                .findFirst().orElseThrow().asOctets().length > 0);
    }

    @Test
    void pushPprEmitsThroughSeam() {
        storeCxDialogue();
        cx.pushPpr(IMPI, IMPU, "<IMSSubscription/>");
        SendDiameterRequest ppr = last();
        assertEquals(CxAvp.PPR, ppr.commandCode());
        assertEquals(SCSCF_ORIGIN_HOST, ppr.destinationHost());
        assertTrue(ppr.sessionId() != null && !ppr.sessionId().isBlank());
    }

    @Test
    void serverInitiatedPushRefusesMissingStoredDiameterRoute() {
        cx.assignScscf(IMSI, SCSCF_NAME);
        assertEquals(CxAvp.SUCCESS, cx.sar(IMPI, IMPU, SCSCF_NAME, CxAvp.SAT_REGISTRATION).resultCode());
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
                () -> cx.pushRtr(IMPI, IMPU, 0),
                "a SIP Server-Name host must never be used as the missing Diameter Origin-Host");
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
                () -> cx.pushPpr(IMPI, IMPU, "<IMSSubscription/>") );
        assertTrue(sent.isEmpty());
        assertEquals(CxService.STATE_REGISTERED, repo.find(IMSI).orElseThrow().impuRegState());
    }

    @Test
    void pushPprWithoutSenderFailsVisibly() {
        storeCxDialogue();
        CxService unbound = new CxService(repo);
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
                () -> unbound.pushPpr(IMPI, IMPU, "<IMSSubscription/>") );
    }

    private SendDiameterRequest last() {
        assertFalse(sent.isEmpty(), "expected at least one emitted SendDiameterRequest");
        OutboundCommand c = sent.get(sent.size() - 1);
        assertTrue(c instanceof SendDiameterRequest, "expected SendDiameterRequest, got " + c.getClass());
        return (SendDiameterRequest) c;
    }

    private static boolean hasStructured(SendDiameterRequest r, int code) {
        List<DiameterAvp> raw = r.avpsStructured();
        if (raw == null) {
            return false;
        }
        for (DiameterAvp a : raw) {
            if (a.code() == code) {
                return true;
            }
        }
        return false;
    }
}
