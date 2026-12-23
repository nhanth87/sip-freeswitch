package et.epc.hss;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.microjainslee.ra.diameter.command.SendDiameterRequest;
import et.epc.api.ApnConfig;
import et.epc.api.Imsi;
import et.epc.api.PlmnId;
import et.epc.api.QosProfile;
import et.epc.api.SubscriberProfile;
import et.epc.crypto.Bytes;
import et.epc.crypto.Milenage;
import et.epc.crypto.Sqn;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Cx model behaviour of the HSS (TS 29.228 §6.3.1 steps 1-5, §6.1.1.1, §6.1.2.1, §8.1.1;
 * TS 33.102 §6.3.5): IMPI/IMPU association, S-CSCF name + Origin-Host route storage, and
 * the resynchronisation sequence-number rule.
 */
class CxServiceRegistrationModelTest {

    static final Imsi ALICE = new Imsi("001010000000001");
    static final Imsi BOB = new Imsi("001010000000002");
    static final String ALICE_IMPI = "alice@ims.lab";
    static final String ALICE_IMPU = "sip:alice@ims.lab";
    static final String BOB_IMPI = "bob@ims.lab";
    static final String BOB_IMPU = "sip:bob@ims.lab";
    static final String NAME_A = "sip:scscf-a.ims.lab:5060";
    static final String NAME_B = "sip:scscf-b.ims.lab:5060";
    /** Origin-Host of the S-CSCF peer; deliberately not the host of the Server-Name. */
    static final String ORIGIN_A = "scscf-a-peer.ims.lab";
    static final String ORIGIN_B = "scscf-b-peer.ims.lab";

    static final byte[] KI = Bytes.parseHex("465b5ce8b199b49faa5f0a2ee238a6bc");
    static final byte[] OPC = Bytes.parseHex("cd63cb71954a9f4fd48a2d31a7b7fba1");

    HeapHssRepository repo;
    HeapSecretStore secrets;
    CxService cx;

    @BeforeEach
    void setUp() {
        repo = new HeapHssRepository();
        repo.save(new SubscriberRecord(profile(ALICE), 0));
        repo.save(new SubscriberRecord(profile(BOB), 0));
        repo.saveImsIdentity(ALICE, ALICE_IMPI, List.of(ALICE_IMPU), "{}");
        repo.saveImsIdentity(BOB, BOB_IMPI, List.of(BOB_IMPU), "{}");
        secrets = new HeapSecretStore();
        secrets.put(ALICE, KI, OPC, Bytes.parseHex("8000"));
        secrets.put(BOB, KI, OPC, Bytes.parseHex("8000"));
        cx = new CxService(repo, secrets);
    }

    private static SubscriberProfile profile(Imsi imsi) {
        return new SubscriberProfile(imsi, imsi.digits(), true, new PlmnId("001", "01"),
                List.of(ApnConfig.internet()), "internet", QosProfile.pilotDefault(), 0);
    }

    /** Real Milenage AUTS for SQN_MS (TS 33.102 §6.3.3): (SQN_MS ⊕ AK*) ‖ MAC-S. */
    private static byte[] autsFor(byte[] rand, long sqnMs) {
        byte[] amfStar = {0x00, 0x00};
        byte[] sqn6 = Bytes.sqnToBytes(sqnMs);
        Milenage.Result aks = Milenage.compute(KI, OPC, rand, new byte[6], amfStar);
        Milenage.Result mac = Milenage.compute(KI, OPC, rand, sqn6, amfStar);
        return Bytes.concat(Bytes.xor(sqn6, aks.aks()), mac.macS());
    }

    private static byte[] rand() {
        byte[] b = new byte[16];
        for (int i = 0; i < b.length; i++) {
            b[i] = (byte) (i + 1);
        }
        return b;
    }

    // ---------------------------------------------------------------- S-CSCF name + route (P1-26)

    @Test
    void marStoresTheScscfNameAndTheDialogueOriginAsRoute() {
        CxService.CxResult r = cx.mar(ALICE_IMPI, ALICE_IMPU, NAME_A, ORIGIN_A, "ims.lab", 1, null, null);
        assertEquals(CxAvp.SUCCESS, r.resultCode());

        SubscriberRecord rec = repo.find(ALICE).orElseThrow();
        assertEquals(NAME_A, rec.imsScscfUri(), "TS 29.228 §6.3.1 step 5: HSS stores the S-CSCF name");
        assertEquals(ORIGIN_A, rec.scscfOriginHost(), "the route is the peer Origin-Host, not the Server-Name host");
        assertEquals("ims.lab", rec.scscfOriginRealm());

        SendDiameterRequest rtr = cx.rtrRequest(ALICE_IMPI, ALICE_IMPU, 0);
        assertEquals(ORIGIN_A, rtr.destinationHost(), "RTR goes to the S-CSCF that owns the dialogue");
        assertEquals("ims.lab", rtr.destinationRealm());

        SendDiameterRequest ppr = cx.pprRequest(ALICE_IMPI, ALICE_IMPU, "<IMSSubscription/>");
        assertEquals(ORIGIN_A, ppr.destinationHost());
    }

    @Test
    void twoScscfNamesAreKeptPerSubscriber() {
        cx.mar(ALICE_IMPI, ALICE_IMPU, NAME_A, ORIGIN_A, "realm-a", 1, null, null);
        cx.mar(BOB_IMPI, BOB_IMPU, NAME_B, ORIGIN_B, "realm-b", 1, null, null);

        assertEquals(NAME_A, repo.find(ALICE).orElseThrow().imsScscfUri());
        assertEquals(ORIGIN_A, repo.find(ALICE).orElseThrow().scscfOriginHost());
        assertEquals(NAME_B, repo.find(BOB).orElseThrow().imsScscfUri());
        assertEquals(ORIGIN_B, repo.find(BOB).orElseThrow().scscfOriginHost());
        assertEquals("realm-b", repo.find(BOB).orElseThrow().scscfOriginRealm());
    }

    @Test
    void aChangedRegistrationOverwritesNameAndRoute() {
        cx.mar(ALICE_IMPI, ALICE_IMPU, NAME_A, ORIGIN_A, "ims.lab", 1, null, null);
        cx.mar(ALICE_IMPI, ALICE_IMPU, NAME_B, ORIGIN_B, "ims.lab", 1, null, null);

        SubscriberRecord rec = repo.find(ALICE).orElseThrow();
        assertEquals(NAME_B, rec.imsScscfUri());
        assertEquals(ORIGIN_B, rec.scscfOriginHost());
    }

    /** A restarted HSS process (new service instance, same stored row) still compares the name. */
    @Test
    void aRestartedServiceStillFindsTheStoredNameForResync() {
        cx.mar(ALICE_IMPI, ALICE_IMPU, NAME_A, ORIGIN_A, "ims.lab", 1, null, null);
        CxService restarted = new CxService(repo, secrets);
        byte[] rand = rand();

        assertEquals(CxAvp.SUCCESS, restarted.mar(ALICE_IMPI, ALICE_IMPU, NAME_A, ORIGIN_A,
                "ims.lab", 1, rand, autsFor(rand, 1000)).resultCode());
        assertEquals(CxAvp.UNABLE_TO_COMPLY, restarted.mar(ALICE_IMPI, ALICE_IMPU, NAME_B, ORIGIN_B,
                "ims.lab", 1, rand, autsFor(rand, 1000)).resultCode());
    }

    @Test
    void unknownIdentityStoresNothing() {
        assertEquals(CxAvp.ERROR_USER_UNKNOWN,
                cx.mar("ghost@ims.lab", "sip:ghost@ims.lab", NAME_A, ORIGIN_A, "ims.lab", 1, null, null)
                        .resultCode());
        assertEquals(2, repo.size(), "no subscriber created for an unknown identity");
        assertTrue(repo.scscfRoute(BOB).isEmpty());
    }

    // ---------------------------------------------------------------- IMPI/IMPU association (F1)

    @Test
    void associatedIdentitiesSucceed() {
        assertEquals(CxAvp.SUCCESS, cx.mar(ALICE_IMPI, ALICE_IMPU, NAME_A, ORIGIN_A, "ims.lab", 1, null, null)
                .resultCode());
        // The MAR above already stored an S-CSCF, so the UAA is a subsequent registration.
        assertEquals(CxAvp.SUBSEQUENT_REGISTRATION, cx.uar(ALICE_IMPI, ALICE_IMPU).resultCode());
    }

    @Test
    void unrelatedIdentitiesSelectIdentitiesDontMatch() {
        assertEquals(CxAvp.ERROR_IDENTITIES_DONT_MATCH,
                cx.mar(ALICE_IMPI, BOB_IMPU, NAME_A, ORIGIN_A, "ims.lab", 1, null, null).resultCode(),
                "TS 29.228 §6.3.1 step 3");
        assertEquals(CxAvp.ERROR_IDENTITIES_DONT_MATCH, cx.uar(ALICE_IMPI, BOB_IMPU).resultCode(),
                "§6.1.1.1 step 3");
        assertEquals(CxAvp.ERROR_IDENTITIES_DONT_MATCH,
                cx.sar(ALICE_IMPI, BOB_IMPU, NAME_A, CxAvp.SAT_REGISTRATION).resultCode(),
                "§6.1.2.1 step 2");
    }

    @Test
    void unknownPrivateIdentityIsUserUnknownEvenWhenThePublicIdentityExists() {
        assertEquals(CxAvp.ERROR_USER_UNKNOWN,
                cx.mar("ghost@ims.lab", BOB_IMPU, NAME_A, ORIGIN_A, "ims.lab", 1, null, null).resultCode(),
                "never resolve by IMPI OR IMPU, first hit wins");
        assertEquals(CxAvp.ERROR_USER_UNKNOWN, cx.uar("ghost@ims.lab", BOB_IMPU).resultCode());
    }

    @Test
    void unknownPublicIdentityIsUserUnknown() {
        assertEquals(CxAvp.ERROR_USER_UNKNOWN,
                cx.mar(ALICE_IMPI, "sip:ghost@ims.lab", NAME_A, ORIGIN_A, "ims.lab", 1, null, null).resultCode());
    }

    // ---------------------------------------------------------------- resync (F10, TS 33.102 §6.3.5)

    @Test
    void resyncFromAnotherScscfNameIsRefusedWithoutAVector() {
        cx.mar(ALICE_IMPI, ALICE_IMPU, NAME_A, ORIGIN_A, "ims.lab", 1, null, null);
        byte[] rand = rand();
        CxService.CxResult r = cx.mar(ALICE_IMPI, ALICE_IMPU, NAME_B, ORIGIN_B, "ims.lab", 1,
                rand, autsFor(rand, 1000));
        assertEquals(CxAvp.UNABLE_TO_COMPLY, r.resultCode(), "TS 29.228 §6.3.1 step 4 error case");
        assertNull(r.avps().get(CxAvp.SIP_AUTHENTICATE), "no authentication information on the error");
    }

    @Test
    void resyncComparesScscfNamesAsSipUris() {
        cx.mar(ALICE_IMPI, ALICE_IMPU, "sip:scscf.ims.lab:5060", ORIGIN_A, "ims.lab", 1, null, null);
        byte[] rand = rand();
        // Same URI: scheme/host case and the default port do not matter (RFC 3261 §19.1.4).
        CxService.CxResult r = cx.mar(ALICE_IMPI, ALICE_IMPU, "SIP:SCSCF.IMS.LAB", ORIGIN_A, "ims.lab", 1,
                rand, autsFor(rand, 1000));
        assertEquals(CxAvp.SUCCESS, r.resultCode());
        assertNotNull(r.avps().get(CxAvp.SIP_AUTHENTICATE));
    }

    @Test
    void sipUriComparisonFollowsRfc3261() {
        assertTrue(CxService.sameScscfName("sip:a.ims.lab", "SIP:A.IMS.LAB"));
        assertTrue(CxService.sameScscfName("sip:a.ims.lab", "sip:a.ims.lab:5060"));
        assertTrue(CxService.sameScscfName("sip:a.ims.lab:5060;transport=UDP",
                "sip:a.ims.lab:5060;transport=udp"));
        assertFalse(CxService.sameScscfName("sip:a.ims.lab", "sip:b.ims.lab"));
        assertFalse(CxService.sameScscfName("sip:a.ims.lab:5070", "sip:a.ims.lab"));
        assertFalse(CxService.sameScscfName("sips:a.ims.lab", "sip:a.ims.lab"));
    }

    @Test
    void nextSqnInUsimRangeSkipsAutsVerification() {
        // TS 33.102 §6.3.5 step 2/3: next SQN_HE would be accepted by the USIM → step 6, no
        // AUTS verification and no SQN reset. A corrupted MAC-S proves the branch.
        repo.forceSqn(ALICE, Sqn.of(100, 1));
        cx.mar(ALICE_IMPI, ALICE_IMPU, NAME_A, ORIGIN_A, "ims.lab", 1, null, null);
        long sqnBefore = repo.find(ALICE).orElseThrow().sqn();
        byte[] rand = rand();
        byte[] auts = autsFor(rand, sqnBefore);
        auts[13] ^= 0x01;

        CxService.CxResult r = cx.mar(ALICE_IMPI, ALICE_IMPU, NAME_A, ORIGIN_A, "ims.lab", 1,
                rand, auts);
        assertEquals(CxAvp.SUCCESS, r.resultCode());
        assertEquals(Sqn.next(sqnBefore), repo.find(ALICE).orElseThrow().sqn());
    }

    @Test
    void verifiedAutsResetsTheCounterExactlyEvenDownwards() {
        // TS 33.102 §6.3.5 step 5: SQN_HE := SQN_MS (assignment). The HE is far ahead, outside
        // the USIM range of Annex C.2, so the exact rule lowers it; a maximum would not.
        long sqnMs = Sqn.of(100, 1);
        repo.forceSqn(ALICE, Sqn.of(100 + CxService.DELTA + 10, 1));
        cx.mar(ALICE_IMPI, ALICE_IMPU, NAME_A, ORIGIN_A, "ims.lab", 1, null, null);
        byte[] rand = rand();

        CxService.CxResult r = cx.mar(ALICE_IMPI, ALICE_IMPU, NAME_A, ORIGIN_A, "ims.lab", 1,
                rand, autsFor(rand, sqnMs));
        assertEquals(CxAvp.SUCCESS, r.resultCode());
        assertEquals(Sqn.next(sqnMs), repo.find(ALICE).orElseThrow().sqn(),
                "the verified SQN_MS replaced the far-ahead HE value, then one vector reserved");
    }
}
