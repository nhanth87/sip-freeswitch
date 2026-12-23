package et.epc.hss.sbbs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.microjainslee.api.OutboundCommand;
import com.microjainslee.api.RaCommandPort;
import com.microjainslee.ra.diameter.avp.DiameterAvp;
import com.microjainslee.ra.diameter.command.SendDiameterAnswer;
import com.microjainslee.ra.diameter.events.DiameterRequestEvent;
import et.epc.api.ApnConfig;
import et.epc.api.Imsi;
import et.epc.api.PlmnId;
import et.epc.api.QosProfile;
import et.epc.api.SubscriberProfile;
import et.epc.crypto.Bytes;
import et.epc.hss.CxAvp;
import et.epc.hss.CxService;
import et.epc.hss.HeapHssRepository;
import et.epc.hss.HeapSecretStore;
import et.epc.hss.HssRepository;
import et.epc.hss.HssService;
import et.epc.hss.S6aAvp;
import et.epc.hss.SubscriberRecord;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * H-R2: a throwing repository, a bad AUTS / missing RAND on S6a AIR, or an unknown S6a
 * command still emits exactly one answer (5012, or 4181 for AUTS on S6a) with the request's
 * hop-by-hop / end-to-end ids.
 */
class HssSbbCatchAllTest {

    private static final Imsi IMSI = new Imsi("001010000000001");
    private static final PlmnId HOME = new PlmnId("001", "01");

    private final List<OutboundCommand> sent = new ArrayList<>();
    private final RaCommandPort recordingPort = sent::add;

    private HeapHssRepository heap;
    private HssSbb.$Concrete sbb;

    @BeforeEach
    void setUp() throws Exception {
        heap = new HeapHssRepository();
        HeapSecretStore secrets = new HeapSecretStore();
        secrets.put(IMSI, Bytes.parseHex("465b5ce8b199b49faa5f0a2ee238a6bc"),
                Bytes.parseHex("cd63cb71954a9f4fd48a2d31a7b7fba1"), Bytes.parseHex("8000"));
        heap.save(new SubscriberRecord(
                new SubscriberProfile(IMSI, "1234567890", true, HOME,
                        List.of(ApnConfig.internet()), "internet", QosProfile.pilotDefault(), 0),
                0));
        sbb = new HssSbb.$Concrete(new HssService(heap, secrets, HOME),
                new CxService(heap, secrets), null);
        injectPort(sbb);
    }

    private void injectPort(HssSbb target) throws Exception {
        Field f = HssSbb.class.getDeclaredField("diameterRa");
        f.setAccessible(true);
        f.set(target, recordingPort);
    }

    /** Repository that throws on vector reservation (JDBC failure oracle). */
    private static HssRepository failingOnReserve(HssRepository delegate) {
        return (HssRepository) Proxy.newProxyInstance(HssSbbCatchAllTest.class.getClassLoader(),
                new Class<?>[] {HssRepository.class}, (proxy, method, args) -> {
                    if (method.getName().equals("reserveSqn")) {
                        throw new RuntimeException("db down");
                    }
                    return method.invoke(delegate, args);
                });
    }

    private static DiameterRequestEvent req(long appId, int cc, Map<Integer, String> avps) {
        return new DiameterRequestEvent("sess-9", appId, cc, 0xAABBL, 0xCCDDL,
                "mme.host", "epc.mno", "hss.epc", "epc.lab", avps);
    }

    private static DiameterRequestEvent reqStructured(long appId, int cc,
                                                      Map<Integer, String> avps,
                                                      List<DiameterAvp> structured) {
        return new DiameterRequestEvent("sess-9", appId, cc, 0xAABBL, 0xCCDDL,
                "mme.host", "epc.mno", "hss.epc", "epc.lab", avps, structured);
    }

    private SendDiameterAnswer last() {
        assertFalse(sent.isEmpty(), "expected exactly one answer");
        assertEquals(1, sent.size());
        return (SendDiameterAnswer) sent.get(0);
    }

    private static HssSbb.$Concrete withRepo(HssSbbCatchAllTest t, HssRepository repo) throws Exception {
        HeapSecretStore secrets = new HeapSecretStore();
        secrets.put(IMSI, Bytes.parseHex("465b5ce8b199b49faa5f0a2ee238a6bc"),
                Bytes.parseHex("cd63cb71954a9f4fd48a2d31a7b7fba1"), Bytes.parseHex("8000"));
        HssSbb.$Concrete failing = new HssSbb.$Concrete(
                new HssService(repo, secrets, HOME), new CxService(repo, secrets), null);
        t.injectPort(failing);
        return failing;
    }

    @Test
    void throwingRepositoryOnAirAnswers5012WithSameIds() throws Exception {
        HssSbb.$Concrete failing = withRepo(this, failingOnReserve(heap));
        failing.onEvent(req(HssSbb.S6A, 318, Map.of(
                S6aAvp.USER_NAME, IMSI.digits(),
                S6aAvp.VISITED_PLMN_ID, Bytes.toHex(HOME.snId()))), null);
        SendDiameterAnswer ans = (SendDiameterAnswer) sent.get(sent.size() - 1);
        assertEquals(5012L, ans.resultCode());
        assertEquals(0xAABBL, ans.hopByHopId());
        assertEquals(0xCCDDL, ans.endToEndId());
        assertEquals(HssSbb.S6A, ans.applicationId());
    }

    @Test
    void badAutsOnAirAnswers4181WithSameIds() {
        sbb.onEvent(req(HssSbb.S6A, 318, Map.of(
                S6aAvp.USER_NAME, IMSI.digits(),
                S6aAvp.RAND, HexFormat.of().formatHex(new byte[16]),
                S6aAvp.RE_SYNCHRONIZATION_INFO, HexFormat.of().formatHex(new byte[14]))), null);
        SendDiameterAnswer ans = last();
        assertEquals(4181L, ans.resultCode());
        assertEquals(0xAABBL, ans.hopByHopId());
        assertEquals(0xCCDDL, ans.endToEndId());
    }

    @Test
    void autsWithoutRandOnAirAnswers4181() {
        sbb.onEvent(req(HssSbb.S6A, 318, Map.of(
                S6aAvp.USER_NAME, IMSI.digits(),
                S6aAvp.RE_SYNCHRONIZATION_INFO, HexFormat.of().formatHex(new byte[14]))), null);
        assertEquals(4181L, last().resultCode());
    }

    @Test
    void throwingRepositoryOnCxMarAnswers5012() throws Exception {
        HssSbb.$Concrete failing = withRepo(this, failingOnReserve(heap));
        sent.clear();
        failing.onEvent(req(HssSbb.CX, 303, Map.of(S6aAvp.USER_NAME, IMSI.digits())), null);
        SendDiameterAnswer ans = (SendDiameterAnswer) sent.get(sent.size() - 1);
        assertEquals(0L, ans.resultCode(),
                "TS 29.229 §6.2: Cx-defined 5012 uses Experimental-Result, not base Result-Code");
        assertEquals(HssSbb.CX, ans.applicationId());
        assertEquals(0xAABBL, ans.hopByHopId());
        assertEquals(0xCCDDL, ans.endToEndId());
        assertTrue(ans.avpsStructured().stream().anyMatch(a -> a.code() == 260),
                "TS 29.229 §6.1 answer requires Vendor-Specific-Application-Id");
        assertTrue(ans.avpsStructured().stream().anyMatch(a -> a.code() == CxAvp.AUTH_SESSION_STATE),
                "TS 29.229 §6.1 answer requires Auth-Session-State");
        long exp = ans.avpsStructured().stream().filter(a -> a.code() == CxAvp.EXPERIMENTAL_RESULT)
                .findFirst().orElseThrow().children().stream()
                .filter(a -> a.code() == CxAvp.EXPERIMENTAL_RESULT_CODE)
                .findFirst().orElseThrow().asUnsigned32();
        assertEquals(5012L, exp,
                "TS 29.229 §6.2.2.12 / §6.2: 5012 is Cx-defined so Experimental-Result (RFC 6733 names same value but Cx §6.2 governs)");
    }

    @Test
    void unknownS6aCommandAnswers5012() {
        sbb.onEvent(req(HssSbb.S6A, 999, Map.of(S6aAvp.USER_NAME, IMSI.digits())), null);
        assertEquals(5012L, last().resultCode());
    }

    @Test
    void cxMarResyncViaStructuredAuthDataItemAnswers2001() {
        byte[] rand = new byte[16];
        for (int i = 0; i < 16; i++) {
            rand[i] = (byte) i;
        }
        byte[] ki = Bytes.parseHex("465b5ce8b199b49faa5f0a2ee238a6bc");
        byte[] opc = Bytes.parseHex("cd63cb71954a9f4fd48a2d31a7b7fba1");
        byte[] amfStar = {0x00, 0x00};
        byte[] sqnMs = Bytes.sqnToBytes(500);
        et.epc.crypto.Milenage.Result aksSource =
                et.epc.crypto.Milenage.compute(ki, opc, rand, new byte[6], amfStar);
        et.epc.crypto.Milenage.Result macSource =
                et.epc.crypto.Milenage.compute(ki, opc, rand, sqnMs, amfStar);
        byte[] auts = Bytes.concat(Bytes.xor(sqnMs, aksSource.aks()), macSource.macS());
        byte[] randAuts = Bytes.concat(rand, auts);
        heap.setImsScscf(IMSI, "sip:scscf.ims.lab:5060");
        List<DiameterAvp> structured = List.of(DiameterAvp.grouped3gpp(CxAvp.SIP_AUTH_DATA_ITEM,
                List.of(DiameterAvp.octets(CxAvp.SIP_AUTHORIZATION, DiameterAvp.VENDOR_3GPP,
                        randAuts, true))));
        sbb.onEvent(reqStructured(HssSbb.CX, 303, Map.of(S6aAvp.USER_NAME, IMSI.digits(),
                CxAvp.SERVER_NAME, "sip:scscf.ims.lab:5060"), structured), null);
        SendDiameterAnswer answer = last();
        assertEquals(2001L, answer.resultCode(), "successful MAA uses base DIAMETER_SUCCESS");
        assertTrue(answer.avpsStructured().stream().anyMatch(a -> a.code() == CxAvp.SIP_AUTH_DATA_ITEM),
                "accepted resynchronization returns fresh authentication vectors");
        assertTrue(answer.avpsStructured().stream().noneMatch(a -> a.code() == CxAvp.EXPERIMENTAL_RESULT));
    }

    @Test
    void cxMarBadAutsAnswersUnableToComply() {
        byte[] bad = new byte[30];
        heap.setImsScscf(IMSI, "sip:scscf.ims.lab:5060");
        List<DiameterAvp> structured = List.of(DiameterAvp.grouped3gpp(CxAvp.SIP_AUTH_DATA_ITEM,
                List.of(DiameterAvp.octets(CxAvp.SIP_AUTHORIZATION, DiameterAvp.VENDOR_3GPP,
                        bad, true))));
        sbb.onEvent(reqStructured(HssSbb.CX, 303, Map.of(S6aAvp.USER_NAME, IMSI.digits(),
                CxAvp.SERVER_NAME, "sip:scscf.ims.lab:5060"), structured), null);
        SendDiameterAnswer ans = last();
        assertEquals(0L, ans.resultCode(),
                "TS 29.229 §6.2: Cx-defined 5012 uses Experimental-Result, not base Result-Code");
        long exp = ans.avpsStructured().stream().filter(a -> a.code() == CxAvp.EXPERIMENTAL_RESULT)
                .findFirst().orElseThrow().children().stream()
                .filter(a -> a.code() == CxAvp.EXPERIMENTAL_RESULT_CODE)
                .findFirst().orElseThrow().asUnsigned32();
        assertEquals(CxAvp.UNABLE_TO_COMPLY, exp,
                "TS 29.228 §6.3.1 resync failure -> 5012; TS 29.229 §6.2.2.12 carries it in Experimental-Result");
        assertTrue(ans.avpsStructured().stream().noneMatch(a -> a.code() == CxAvp.SIP_AUTH_DATA_ITEM
                || a.code() == CxAvp.SIP_AUTHENTICATE || a.code() == CxAvp.SIP_AUTHORIZATION
                || a.code() == CxAvp.CONFIDENTIALITY_KEY || a.code() == CxAvp.INTEGRITY_KEY),
                "failed resynchronization must not leak authentication information");
    }

    /** TS 29.228 §6.1.1.1 lines 938-946 and §6.3.1 lines 2349-2356: wire errors, not success. */
    @Test
    void mismatchedImpiImpuOnUarMarAndSarIsExperimental5002() throws Exception {
        HeapHssRepository records = new HeapHssRepository();
        Imsi bobImsi = new Imsi("001010000000002");
        records.save(new SubscriberRecord(new SubscriberProfile(IMSI, "1111111111", true, HOME,
                List.of(ApnConfig.internet()), "internet", QosProfile.pilotDefault(), 0), 0));
        records.save(new SubscriberRecord(new SubscriberProfile(bobImsi, "2222222222", true, HOME,
                List.of(ApnConfig.internet()), "internet", QosProfile.pilotDefault(), 0), 0));
        records.saveImsIdentity(IMSI, "impi-a@ims.lab", List.of("sip:public-a@ims.lab"), "{}");
        records.saveImsIdentity(bobImsi, "impi-b@ims.lab", List.of("sip:public-b@ims.lab"), "{}");
        HssSbb.$Concrete target = withRepo(this, records);
        Map<Integer, String> pair = Map.of(
                CxAvp.USER_NAME, "impi-a@ims.lab",
                CxAvp.PUBLIC_IDENTITY, "sip:public-b@ims.lab",
                CxAvp.SERVER_NAME, "sip:scscf.ims.lab:5060");

        for (int command : List.of(300, 301, 303)) {
            sent.clear();
            target.onEvent(req(HssSbb.CX, command, pair), null);
            SendDiameterAnswer answer = last();
            assertEquals(command, answer.commandCode());
            assertEquals(0L, answer.resultCode());
            DiameterAvp result = answer.avpsStructured().stream()
                    .filter(a -> a.code() == CxAvp.EXPERIMENTAL_RESULT).findFirst().orElseThrow();
            assertEquals(CxAvp.VENDOR_ID_3GPP, result.children().stream()
                    .filter(a -> a.code() == CxAvp.VENDOR_ID).findFirst().orElseThrow().asUnsigned32());
            assertEquals(CxAvp.ERROR_IDENTITIES_DONT_MATCH, result.children().stream()
                    .filter(a -> a.code() == CxAvp.EXPERIMENTAL_RESULT_CODE)
                    .findFirst().orElseThrow().asUnsigned32());
            assertTrue(answer.avpsStructured().stream().noneMatch(a -> a.code() == CxAvp.SIP_AUTH_DATA_ITEM),
                    "mismatch command " + command + " cannot expose vectors");
        }
    }
}
