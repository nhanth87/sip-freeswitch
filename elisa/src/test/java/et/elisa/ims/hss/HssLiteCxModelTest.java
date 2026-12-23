package et.elisa.ims.hss;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import et.elisa.ims.cx.CxCodec;
import et.elisa.persist.ImsSubscriber;
import et.elisa.security.ImsSecretStore;
import et.epc.crypto.Bytes;
import et.epc.crypto.Milenage;
import et.epc.crypto.Sqn;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * HSS-lite model of the Cx S-CSCF name/route (TS 29.228 §6.3.1 steps 4-5, §8.1.1), the
 * IMPI/IMPU association (steps 1-3) and the TS 33.102 §6.3.5 resynchronisation rule.
 * No database: the entity lookups and the SQN reservation are the seams.
 */
class HssLiteCxModelTest {

    static final String ALICE_IMPI = "alice@ims.lab";
    static final String ALICE_IMPU = "sip:alice@ims.lab";
    static final String BOB_IMPI = "bob@ims.lab";
    static final String BOB_IMPU = "sip:bob@ims.lab";
    static final String NAME_A = "sip:scscf-a.ims.lab:5060";
    static final String NAME_B = "sip:scscf-b.ims.lab:5060";
    static final String ORIGIN_A = "scscf-a-peer.ims.lab";
    static final byte[] KI = Bytes.parseHex("465b5ce8b199b49faa5f0a2ee238a6bc");
    static final byte[] OPC = Bytes.parseHex("cd63cb71954a9f4fd48a2d31a7b7fba1");

    /** In-memory stand-in for the durable store; a second service instance shares it (= reload). */
    static final class MemoryRoutes implements ScscfRouteStore {
        final Map<String, ScscfRoute> rows = new ConcurrentHashMap<>();

        private static String key(String impi, String impu) {
            return JdbcScscfRouteStore.key(impi) + "|" + JdbcScscfRouteStore.key(impu);
        }

        @Override public void save(String impi, String impu, ScscfRoute route) {
            rows.put(key(impi, impu), route);
        }

        @Override public Optional<ScscfRoute> find(String impi, String impu) {
            return Optional.ofNullable(rows.get(key(impi, impu)));
        }

        @Override public Optional<ScscfRoute> findByImpi(String impi) {
            String prefix = JdbcScscfRouteStore.key(impi) + "|";
            return rows.entrySet().stream()
                    .filter(e -> e.getKey().startsWith(prefix))
                    .map(Map.Entry::getValue)
                    .findFirst();
        }

        @Override public void clear(String impi, String impu) {
            rows.remove(key(impi, impu));
        }
    }

    static final class TestSecrets extends ImsSecretStore {
        final Map<String, StoredSecret> rows = new HashMap<>();

        @Override public Optional<StoredSecret> find(String impi) {
            return Optional.ofNullable(rows.get(impi));
        }
    }

    /** Entity lookup + SQN seams of {@link HssLiteService}, over plain objects. */
    static final class TestHss extends HssLiteService {
        final Map<String, ImsSubscriber> byImpi = new HashMap<>();
        final Map<String, ImsSubscriber> byImpu = new HashMap<>();
        long nextSqn = 1000;
        Long resetTo;
        ImsSubscriber resolveFallback;

        @Override public Optional<ImsSubscriber> findByImpi(String impi) {
            return Optional.ofNullable(byImpi.get(impi));
        }

        @Override public Optional<ImsSubscriber> findByImpu(String impu) {
            return Optional.ofNullable(byImpu.get(impu));
        }

        @Override public Optional<ImsSubscriber> resolveIdentity(String raw) {
            return Optional.ofNullable(resolveFallback);
        }

        @Override long reserveSqn(String impi) {
            return nextSqn++;
        }

        @Override void resetSqnTo(String impi, long sqnMs) {
            resetTo = sqnMs;
        }
    }

    MemoryRoutes routes;
    TestSecrets secrets;
    TestHss hss;
    ImsSubscriber alice;
    ImsSubscriber bob;

    @BeforeEach
    void setUp() {
        routes = new MemoryRoutes();
        secrets = new TestSecrets();
        hss = newHss();
        alice = subscriber(1L, ALICE_IMPI, ALICE_IMPU);
        bob = subscriber(2L, BOB_IMPI, BOB_IMPU);
        hss.byImpi.put(ALICE_IMPI, alice);
        hss.byImpu.put(ALICE_IMPU, alice);
        hss.byImpi.put(BOB_IMPI, bob);
        hss.byImpu.put(BOB_IMPU, bob);
        secrets.rows.put(ALICE_IMPI, new ImsSecretStore.StoredSecret(KI, OPC));
        secrets.rows.put(BOB_IMPI, new ImsSecretStore.StoredSecret(KI, OPC));
    }

    /** A fresh service instance over the same durable store: what a restart sees. */
    private TestHss newHss() {
        TestHss s = new TestHss();
        s.secrets = secrets;
        s.scscfRoutes = routes;
        return s;
    }

    private static ImsSubscriber subscriber(Long id, String impi, String impu) {
        ImsSubscriber s = new ImsSubscriber();
        s.id = id;
        s.impi = impi;
        s.impu = impu;
        s.amf = "8000";
        s.sqn = 0;
        s.enabled = true;
        return s;
    }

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

    private static String randAutsHex(byte[] rand, byte[] auts) {
        return java.util.HexFormat.of().formatHex(Bytes.concat(rand, auts));
    }

    // ---------------------------------------------------------------- name + route

    @Test
    void marStoresTheScscfNameAndTheDialogueOrigin() {
        Map<Integer, String> maa = hss.handleMar(ALICE_IMPI, ALICE_IMPU, NAME_A, ORIGIN_A,
                "ims.lab", "call-1", null);
        assertEquals("2001", maa.get(CxCodec.RESULT_CODE));

        ScscfRoute route = routes.find(ALICE_IMPI, ALICE_IMPU).orElseThrow();
        assertEquals(NAME_A, route.scscfName());
        assertEquals(ORIGIN_A, route.destinationHost(), "the peer Origin-Host, not the Server-Name host");
        assertEquals("ims.lab", route.destinationRealm());
    }

    @Test
    void twoScscfNamesAreKeptPerSubscriberAndARegistrationChangeOverwrites() {
        hss.handleMar(ALICE_IMPI, ALICE_IMPU, NAME_A, ORIGIN_A, "realm-a", "c1", null);
        hss.handleMar(BOB_IMPI, BOB_IMPU, NAME_B, "scscf-b-peer.ims.lab", "realm-b", "c2", null);
        assertEquals(NAME_A, routes.find(ALICE_IMPI, ALICE_IMPU).orElseThrow().scscfName());
        assertEquals(NAME_B, routes.find(BOB_IMPI, BOB_IMPU).orElseThrow().scscfName());

        hss.handleMar(ALICE_IMPI, ALICE_IMPU, NAME_B, "scscf-b-peer.ims.lab", "realm-b", "c3", null);
        assertEquals(NAME_B, routes.find(ALICE_IMPI, ALICE_IMPU).orElseThrow().scscfName());
        assertEquals("scscf-b-peer.ims.lab",
                routes.find(ALICE_IMPI, ALICE_IMPU).orElseThrow().destinationHost());
    }

    @Test
    void aRestartedServiceStillSeesTheStoredRoute() {
        hss.handleMar(ALICE_IMPI, ALICE_IMPU, NAME_A, ORIGIN_A, "ims.lab", "c1", null);
        TestHss restarted = newHss();
        restarted.byImpi.put(ALICE_IMPI, alice);
        restarted.byImpu.put(ALICE_IMPU, alice);
        byte[] rand = rand();

        Map<Integer, String> resync = restarted.handleMar(ALICE_IMPI, ALICE_IMPU, NAME_A, ORIGIN_A,
                "ims.lab", "c2", randAutsHex(rand, autsFor(rand, 1000)));
        assertEquals("2001", resync.get(CxCodec.RESULT_CODE),
                "the restarted node still knows the S-CSCF name stored at the last MAR");
    }

    @Test
    void resyncFromAnotherScscfNameIsRefused() {
        hss.handleMar(ALICE_IMPI, ALICE_IMPU, NAME_A, ORIGIN_A, "ims.lab", "c1", null);
        byte[] rand = rand();
        Map<Integer, String> maa = hss.handleMar(ALICE_IMPI, ALICE_IMPU, NAME_B, ORIGIN_A,
                "ims.lab", "c2", randAutsHex(rand, autsFor(rand, 1000)));
        assertEquals("5012", maa.get(CxCodec.RESULT_CODE), "TS 29.228 §6.3.1 step 4 error case");
        assertNull(maa.get(CxCodec.SIP_AUTHENTICATE));
    }

    /** TS 29.228 §6.3.1 (last paragraph): a failed AUTS verification is DIAMETER_UNABLE_TO_COMPLY. */
    @Test
    void invalidAutsAnswersUnableToComply() {
        hss.handleMar(ALICE_IMPI, ALICE_IMPU, NAME_A, ORIGIN_A, "ims.lab", "c1", null);
        byte[] rand = rand();
        byte[] auts = autsFor(rand, 1000);
        auts[13] ^= 0x01;
        assertEquals("5012", hss.handleMar(ALICE_IMPI, ALICE_IMPU, NAME_A, ORIGIN_A,
                "ims.lab", "c2", randAutsHex(rand, auts)).get(CxCodec.RESULT_CODE));
        assertNull(hss.resetTo, "no SQN is adopted from an unverified AUTS");
    }

    /** TS 29.228 §6.3.1 step 5 / §6.5.1.2: a full deregistration ends the stored S-CSCF name. */
    @Test
    void sarDeregistrationClearsTheStoredRouteButStoreServerNameKeepsIt() {
        hss.handleMar(ALICE_IMPI, ALICE_IMPU, NAME_A, ORIGIN_A, "ims.lab", "c1", null);
        hss.handleSar(ALICE_IMPI, ALICE_IMPU, CxCodec.SAT_USER_DEREGISTRATION_STORE_SERVER_NAME);
        assertTrue(routes.find(ALICE_IMPI, ALICE_IMPU).isPresent(), "the S-CSCF name is kept on purpose");

        hss.handleSar(ALICE_IMPI, ALICE_IMPU, CxCodec.SAT_USER_DEREGISTRATION);
        assertTrue(routes.find(ALICE_IMPI, ALICE_IMPU).isEmpty());
    }

    /** The durable store is keyed by (IMPI, IMPU); resync still finds the subscription's route. */
    @Test
    void routeLookupFallsBackToThePrivateIdentity() {
        routes.save(ALICE_IMPI, ALICE_IMPU, new ScscfRoute(NAME_A, ORIGIN_A, "ims.lab"));
        assertEquals(NAME_A, routes.findByImpi(ALICE_IMPI).orElseThrow().scscfName());
        assertTrue(routes.findByImpi(BOB_IMPI).isEmpty());
    }

    /**
     * TS 29.228 §6.3.1 steps 4-5: the S-CSCF name belongs to the IMS subscription. A resync
     * carrying another associated IMPU finds the route stored for a different IMPU.
     */
    @Test
    void resyncUsesTheImpiRouteWhenTheIdentityPairHasNoRow() {
        hss.handleMar(ALICE_IMPI, ALICE_IMPU, NAME_A, ORIGIN_A, "ims.lab", "c1", null);
        alice.msisdn = "1234567890";
        hss.byImpu.put("sip:1234567890@ims.lab", alice);
        byte[] rand = rand();

        Map<Integer, String> maa = hss.handleMar(ALICE_IMPI, "sip:1234567890@ims.lab", NAME_A, ORIGIN_A,
                "ims.lab", "c2", randAutsHex(rand, autsFor(rand, 1000)));
        assertEquals("2001", maa.get(CxCodec.RESULT_CODE));
    }

    @Test
    void unknownIdentityIsUserUnknownAndStoresNothing() {
        assertEquals("5001", hss.handleMar("ghost@ims.lab", "sip:ghost@ims.lab", NAME_A,
                ORIGIN_A, "ims.lab", "c1", null).get(CxCodec.RESULT_CODE));
        assertTrue(routes.rows.isEmpty());
    }

    /**
     * TS 29.228 §6.3.1 steps 1-2: the private identity must be a stored IMPI. The old code
     * fell back to the generic resolver, which could return a subscriber found by IMPU/MSISDN
     * user part — an IMPI that does not exist would then be treated as registered.
     */
    @Test
    void missingImpiIsNotSatisfiedByTheGenericResolver() {
        TestHss s = newHss();
        s.byImpi.put(BOB_IMPI, bob);
        s.byImpu.put(BOB_IMPU, bob);
        s.resolveFallback = bob;
        assertEquals("5001", s.handleMar("ghost@ims.lab", BOB_IMPU, NAME_A, ORIGIN_A,
                "ims.lab", "c1", null).get(CxCodec.RESULT_CODE));
        assertEquals("5001", s.handleUar("ghost@ims.lab", BOB_IMPU).get(CxCodec.RESULT_CODE));
    }

    // ---------------------------------------------------------------- association

    @Test
    void unrelatedIdentitiesSelectIdentitiesDontMatch() {
        assertEquals("5002", hss.handleMar(ALICE_IMPI, BOB_IMPU, NAME_A, ORIGIN_A, "ims.lab",
                "c1", null).get(CxCodec.RESULT_CODE), "TS 29.228 §6.3.1 step 3");
        assertEquals("5002", hss.handleUar(ALICE_IMPI, BOB_IMPU).get(CxCodec.RESULT_CODE),
                "§6.1.1.1 step 3");
        assertEquals("5002", hss.handleSar(ALICE_IMPI, BOB_IMPU, CxCodec.SAT_REGISTRATION)
                .get(CxCodec.RESULT_CODE), "§6.1.2.1 step 2");
    }

    @Test
    void unknownPrivateIdentityIsUserUnknownEvenWhenThePublicOneExists() {
        assertEquals("5001", hss.handleMar("ghost@ims.lab", BOB_IMPU, NAME_A, ORIGIN_A,
                "ims.lab", "c1", null).get(CxCodec.RESULT_CODE), "never first-hit-wins");
        assertEquals("5001", hss.handleUar("ghost@ims.lab", BOB_IMPU).get(CxCodec.RESULT_CODE));
    }

    @Test
    void associatedIdentitiesSucceed() {
        assertEquals("2001", hss.handleMar(ALICE_IMPI, ALICE_IMPU, NAME_A, ORIGIN_A,
                "ims.lab", "c1", null).get(CxCodec.RESULT_CODE));
    }

    // ---------------------------------------------------------------- TS 33.102 §6.3.5

    @Test
    void nextSqnInUsimRangeSkipsAutsVerification() {
        alice.sqn = Sqn.of(100, 1);
        hss.handleMar(ALICE_IMPI, ALICE_IMPU, NAME_A, ORIGIN_A, "ims.lab", "c1", null);
        byte[] rand = rand();
        // next SQN_HE = of(101,2): SEQ 101 > 99 and inside Δ, so the USIM would accept it.
        byte[] auts = autsFor(rand, Sqn.of(99, 1));
        auts[13] ^= 0x01; // a MAC-S that must not be checked when step 2 is in range

        Map<Integer, String> maa = hss.handleMar(ALICE_IMPI, ALICE_IMPU, NAME_A, ORIGIN_A,
                "ims.lab", "c2", randAutsHex(rand, auts));
        assertEquals("2001", maa.get(CxCodec.RESULT_CODE));
        assertNull(hss.resetTo);
    }

    @Test
    void verifiedAutsResetsTheCounterExactlyEvenDownwards() {
        long sqnMs = Sqn.of(100, 1);
        alice.sqn = Sqn.of(100 + HssLiteService.DELTA + 10, 1);
        hss.handleMar(ALICE_IMPI, ALICE_IMPU, NAME_A, ORIGIN_A, "ims.lab", "c1", null);
        byte[] rand = rand();

        Map<Integer, String> maa = hss.handleMar(ALICE_IMPI, ALICE_IMPU, NAME_A, ORIGIN_A,
                "ims.lab", "c2", randAutsHex(rand, autsFor(rand, sqnMs)));
        assertEquals("2001", maa.get(CxCodec.RESULT_CODE));
        assertEquals(sqnMs, hss.resetTo.longValue(),
                "SQN_HE := SQN_MS (assignment), not GREATEST");
    }

    @Test
    void sqnResetSqlIsAnAssignment() {
        assertTrue(HssLiteService.RESET_SQN_SQL.contains("SET sqn = ?1"));
        org.junit.jupiter.api.Assertions.assertFalse(HssLiteService.RESET_SQN_SQL.contains("GREATEST"),
                "TS 33.102 §6.3.5 step 5 resets SQN_HE to SQN_MS even when it is lower");
    }
}
