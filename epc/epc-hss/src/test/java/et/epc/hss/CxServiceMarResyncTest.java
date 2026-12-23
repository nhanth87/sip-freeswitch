package et.epc.hss;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.microjainslee.ra.diameter.avp.DiameterAvp;
import et.epc.api.ApnConfig;
import et.epc.api.Imsi;
import et.epc.api.PlmnId;
import et.epc.api.QosProfile;
import et.epc.api.SubscriberProfile;
import et.epc.crypto.Bytes;
import et.epc.crypto.Milenage;
import et.epc.crypto.Sqn;
import java.security.SecureRandom;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * H-R10 (a): Cx MAR AUTS resync (TS 29.228 §6.3.3, TS 33.203) with real Milenage values;
 * H-R10 (b): MAR honors SIP-Number-Auth-Items (cap {@link CxService#MAX_AUTH_ITEMS}).
 */
class CxServiceMarResyncTest {

    private static final Imsi IMSI = new Imsi("001010000000001");
    private static final String NAME = "sip:scscf.ims.lab:5060";
    private static final String ORIGIN_HOST = "scscf-peer.ims.lab";
    private static final String ORIGIN_REALM = "ims.lab";
    private static final SecureRandom RNG = new SecureRandom();

    private HeapHssRepository repo;
    private CxService cx;

    @BeforeEach
    void setUp() {
        repo = new HeapHssRepository();
        repo.save(new SubscriberRecord(new SubscriberProfile(IMSI, "1234567890", true,
                new PlmnId("001", "01"), List.of(ApnConfig.internet()), "internet",
                QosProfile.pilotDefault(), 0), 0));
        HeapSecretStore secrets = new HeapSecretStore();
        secrets.put(IMSI, Bytes.parseHex("465b5ce8b199b49faa5f0a2ee238a6bc"),
                Bytes.parseHex("cd63cb71954a9f4fd48a2d31a7b7fba1"), Bytes.parseHex("8000"));
        cx = new CxService(repo, secrets);
    }

    /** Real Milenage AUTS for SQN_MS (TS 33.102 §6.3.5): (SQN_MS ⊕ AK*) ‖ MAC-S. */
    private static byte[] autsFor(byte[] ki, byte[] opc, byte[] rand, long sqnMs) {
        byte[] amfStar = {0x00, 0x00};
        byte[] sqn6 = Bytes.sqnToBytes(sqnMs);
        Milenage.Result aksSource = Milenage.compute(ki, opc, rand, new byte[6], amfStar);
        Milenage.Result macSource = Milenage.compute(ki, opc, rand, sqn6, amfStar);
        return Bytes.concat(Bytes.xor(sqn6, aksSource.aks()), macSource.macS());
    }

    private static byte[] random16() {
        byte[] b = new byte[16];
        RNG.nextBytes(b);
        return b;
    }

    @Test
    void marResyncWithValidAutsAdoptsSqnMsAndReturnsFreshVector() {
        byte[] rand = random16();
        byte[] ki = Bytes.parseHex("465b5ce8b199b49faa5f0a2ee238a6bc");
        byte[] opc = Bytes.parseHex("cd63cb71954a9f4fd48a2d31a7b7fba1");
        byte[] auts = autsFor(ki, opc, rand, 1000);
        repo.setImsScscf(IMSI, NAME);

        CxService.CxResult r = cx.mar(IMSI.digits(), null, NAME, ORIGIN_HOST, ORIGIN_REALM, 1, rand, auts);
        assertEquals(CxAvp.SUCCESS, r.resultCode());
        assertNotNull(r.avps().get(CxAvp.SIP_AUTHENTICATE));
        // HE adopted SQN_MS=1000 (ahead of 0) and reserved the next SQN for the vector.
        assertEquals(Sqn.next(1000), repo.find(IMSI).orElseThrow().sqn());
    }

    @Test
    void marResyncWithBadMacSAnswersUnableToComplyWithNoSqnConsumed() {
        byte[] rand = random16();
        byte[] ki = Bytes.parseHex("465b5ce8b199b49faa5f0a2ee238a6bc");
        byte[] opc = Bytes.parseHex("cd63cb71954a9f4fd48a2d31a7b7fba1");
        byte[] auts = autsFor(ki, opc, rand, 1000);
        auts[13] ^= 0x01;
        repo.setImsScscf(IMSI, NAME);

        CxService.CxResult r = cx.mar(IMSI.digits(), null, NAME, ORIGIN_HOST, ORIGIN_REALM, 1, rand, auts);
        assertEquals(CxAvp.UNABLE_TO_COMPLY, r.resultCode());
        assertEquals(0, repo.find(IMSI).orElseThrow().sqn());
    }

    @Test
    void marResyncOfWrongLengthAnswersUnableToComply() {
        repo.setImsScscf(IMSI, NAME);
        byte[] auts = new byte[14];
        CxService.CxResult r = cx.mar(IMSI.digits(), null, NAME, ORIGIN_HOST, ORIGIN_REALM, 1, null, auts);
        assertEquals(CxAvp.UNABLE_TO_COMPLY, r.resultCode());
        assertEquals(0, repo.find(IMSI).orElseThrow().sqn());
    }

    /**
     * TS 29.229 §6.2.2.12 + §6.2: a Cx-defined 5012 is carried in
     * Experimental-Result, not as base Result-Code; RFC 6733 §7.1 names the same value
     * as base DIAMETER_UNABLE_TO_COMPUTE, but Cx §6.2 governs this Cx answer.
     */
    @Test
    void unableToComplyIsExperimentalResultForCxCommand() {
        var answer = CxService.CxResult.error(CxAvp.UNABLE_TO_COMPLY).toAnswer("s", 303, 1, 2);
        assertEquals(0L, answer.resultCode(),
                "TS 29.229 §6.2: Cx-defined 5012 uses Experimental-Result, not base Result-Code");
        long exp = answer.avpsStructured().stream()
                .filter(a -> a.code() == CxAvp.EXPERIMENTAL_RESULT)
                .findFirst().orElseThrow().children().stream()
                .filter(a -> a.code() == CxAvp.EXPERIMENTAL_RESULT_CODE)
                .findFirst().orElseThrow().asUnsigned32();
        assertEquals(CxAvp.UNABLE_TO_COMPLY, exp,
                "TS 29.229 §6.2.2.12 / §6.2: 5012 is Cx-defined so Experimental-Result");
    }

    @Test
    void marReturnsUpToNItemsWithDistinctRand() {
        CxService.CxResult r = cx.mar(IMSI.digits(), null, 3, null, null);
        assertEquals(CxAvp.SUCCESS, r.resultCode());
        assertEquals("3", r.avps().get(CxAvp.SIP_NUMBER_AUTH_ITEMS));
        List<DiameterAvp> items = r.structuredAvps().stream()
                .filter(a -> a.code() == CxAvp.SIP_AUTH_DATA_ITEM).toList();
        assertEquals(3, items.size());
        Set<String> challenges = new HashSet<>();
        for (DiameterAvp item : items) {
            byte[] auth = item.children().stream()
                    .filter(c -> c.code() == CxAvp.SIP_AUTHENTICATE).findFirst()
                    .orElseThrow().asOctets();
            assertEquals(32, auth.length, "SIP-Authenticate = RAND ‖ AUTN, binary (TS 29.229 §6.3.10)");
            assertTrue(challenges.add(Bytes.toHex(auth).substring(0, 32)), "each item needs its own RAND");
        }
        assertEquals(Sqn.next(Sqn.next(Sqn.next(0))), repo.find(IMSI).orElseThrow().sqn());
    }

    @Test
    void marCapsItemsAtFive() {
        CxService.CxResult r = cx.mar(IMSI.digits(), null, 9, null, null);
        assertEquals(5, r.structuredAvps().stream()
                .filter(a -> a.code() == CxAvp.SIP_AUTH_DATA_ITEM).toList().size());
        assertEquals("5", r.avps().get(CxAvp.SIP_NUMBER_AUTH_ITEMS));
    }

    @Test
    void marSingleItemKeepsLegacyShape() {
        CxService.CxResult r = cx.mar(IMSI.digits(), null);
        assertEquals("1", r.avps().get(CxAvp.SIP_NUMBER_AUTH_ITEMS));
        assertEquals(1, r.structuredAvps().stream()
                .filter(a -> a.code() == CxAvp.SIP_AUTH_DATA_ITEM).toList().size());
        assertNull(r.structuredAvps().stream()
                .filter(a -> a.code() == CxAvp.SIP_AUTH_DATA_ITEM).findFirst().orElseThrow()
                .children().stream().filter(c -> c.code() == CxAvp.SIP_ITEM_NUMBER)
                .findFirst().orElse(null));
    }
}
