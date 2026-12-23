package et.epc.host.admin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import et.epc.api.ApnConfig;
import et.epc.api.Imsi;
import et.epc.api.PlmnId;
import et.epc.api.QosProfile;
import et.epc.api.SubscriberProfile;
import et.epc.hss.HeapHssRepository;
import et.epc.hss.SubscriberRecord;
import et.epc.host.FakeJdbc;
import jakarta.ws.rs.WebApplicationException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Admin service behaviour: validation, 404/409, transactions, Diameter reporting. */
class EpcAdminServiceTest {

    static final String IMSI = "001010000000001";
    static final Imsi IMSI_OBJ = new Imsi(IMSI);
    static final String KEK = "112233445566778899aabbccddeeff00";

    private HeapHssRepository heap;
    private FakeJdbc db;
    private FakePush push;
    private EpcAdminService svc;

    @BeforeEach
    void setUp() {
        heap = new HeapHssRepository();
        heap.save(new SubscriberRecord(new SubscriberProfile(IMSI_OBJ, "1234567890", true,
                new PlmnId("001", "01"), List.of(ApnConfig.internet()), "internet",
                QosProfile.pilotDefault(), 0), 5L));
        db = new FakeJdbc();
        push = new FakePush();
        svc = new EpcAdminService();
        svc.repoOverride = heap;
        svc.dataSource = db.dataSource();
        svc.audit = new EpcAdminAuditService(db.dataSource());
        svc.actor = new EpcAdminActor();
        svc.pushOverride = push;
        svc.kekHex = KEK;
        svc.pageCap = 200;
        svc.scscfUri = "sip:scscf.ims.lab:5060";
    }

    /* ---------------------------- reads ---------------------------- */

    @Test
    void listIsPagedAndSearchable() {
        Map<String, Object> all = svc.listSubscribers(10, 0, null);
        assertEquals(1L, all.get("total"));
        assertEquals(1, ((List<?>) all.get("items")).size());

        assertEquals(0L, svc.listSubscribers(10, 0, "9999").get("total"));
        assertEquals(1L, svc.listSubscribers(10, 0, "1234").get("total"), "MSISDN search");
        assertEquals(1L, svc.listSubscribers(10, 0, IMSI).get("total"), "IMSI search");

        svc.pageCap = 1;
        assertEquals(1, svc.listSubscribers(50, 0, null).get("limit"), "page cap");
    }

    @Test
    void getUnknownIs404() {
        assertStatus(404, () -> svc.getSubscriber("001010000000099"));
        assertStatus(404, () -> svc.registrationState("001010000000099"));
    }

    @Test
    void registrationStateShowsMmeAndImpu() {
        heap.setServingMme(IMSI_OBJ, "mme.eps.mnc001.mcc001");
        heap.setImpuRegState(IMSI_OBJ, "REGISTERED", "sip:scscf.ims.lab:5060");
        Map<String, Object> st = svc.registrationState(IMSI);
        assertEquals("mme.eps.mnc001.mcc001", st.get("servingMmeHost"));
        assertEquals("REGISTERED", st.get("impuRegState"));
        assertEquals("sip:scscf.ims.lab:5060", st.get("locatedScscf"));
    }

    /* ---------------------------- create --------------------------- */

    @Test
    void createDuplicateIs409() {
        assertStatus(409, () -> svc.create("{\"imsi\":\"" + IMSI + "\",\"msisdn\":\"1234567890\"}"));
    }

    @Test
    void createValidatesFields() {
        assertBad("body", () -> svc.create("{not json"));
        assertBad("imsi", () -> svc.create("{\"msisdn\":\"1234567890\"}"));
        assertBad("imsi", () -> svc.create("{\"imsi\":\"123\",\"msisdn\":\"1234567890\"}"));
        assertBad("msisdn", () -> svc.create("{\"imsi\":\"001010000000002\"}"));
        assertBad("msisdn", () -> svc.create("{\"imsi\":\"001010000000002\",\"msisdn\":\"abc\"}"));
        assertBad("qci", () -> svc.create(
                "{\"imsi\":\"001010000000002\",\"msisdn\":\"+251911000002\",\"qci\":300}"));
        assertBad("arpPriority", () -> svc.create(
                "{\"imsi\":\"001010000000002\",\"msisdn\":\"+251911000002\",\"arpPriority\":16}"));
        assertBad("ki", () -> svc.create("{\"imsi\":\"001010000000002\",\"msisdn\":\"+251911000002\","
                + "\"ki\":\"1234\"}"));
        assertBad("amf", () -> svc.create("{\"imsi\":\"001010000000002\","
                + "\"msisdn\":\"+251911000002\",\"amf\":\"8000\"}"));
    }

    @Test
    void createWritesSubscriberSecretAndAuditInOneTransaction() {
        Map<String, Object> out = svc.create("{\"imsi\":\"001010000000002\","
                + "\"msisdn\":\"+251911000002\","
                + "\"ki\":\"465b5ce8b199b49faa5f0a2ee238a6bc\","
                + "\"opc\":\"cd63cb71954a9f4e48a5994e37a02baf\"}");
        assertEquals(Boolean.TRUE, out.get("created"));
        assertTrue(db.committed());
        assertFalse(db.rolledBack());

        FakeJdbc.Call insert = db.calls("INSERT INTO epc_subscriber").get(0);
        FakeJdbc.Call secret = db.calls("INSERT INTO epc_secret").get(0);
        FakeJdbc.Call audit = db.calls("epc_admin_audit").get(0);
        assertEquals(insert.connection(), secret.connection(),
                "subscriber and secret share the transaction connection");
        assertEquals(insert.connection(), audit.connection(),
                "audit row shares the transaction connection");
        // The plaintext Ki/OPc never reaches a bound parameter or the audit row.
        assertFalse(secret.params().contains("465b5ce8b199b49faa5f0a2ee238a6bc"));
        assertFalse(String.valueOf(audit.params()).contains("465b5ce8"));
    }

    @Test
    void createWithoutKeysWritesNoSecret() {
        svc.create("{\"imsi\":\"001010000000002\",\"msisdn\":\"+251911000002\"}");
        assertTrue(db.calls("epc_secret").isEmpty());
        assertTrue(db.committed());
    }

    @Test
    void failedAuditRowRollsBackTheCreate() {
        db.failOn("epc_admin_audit");
        assertThrows(RuntimeException.class, () -> svc.create(
                "{\"imsi\":\"001010000000002\",\"msisdn\":\"+251911000002\"}"));
        assertTrue(db.rolledBack());
        assertFalse(db.committed());
    }

    /* ---------------------------- update --------------------------- */

    @Test
    void updateUnknownIs404() {
        assertStatus(404, () -> svc.update("001010000000099", "{\"msisdn\":\"1234567890\"}"));
    }

    @Test
    void updateAppliesAndReportsIdrAndPpr() {
        Map<String, Object> out = svc.update(IMSI,
                "{\"msisdn\":\"+251911000009\",\"qci\":7,\"ueAmbrUlBps\":5000000}");
        assertEquals(Boolean.TRUE, out.get("updated"));
        assertTrue(db.committed());
        assertTrue(db.calls("UPDATE epc_subscriber").get(0).sql().contains("msisdn = ?"));
        assertEquals(List.of("IDR", "PPR"), push.calls);

        @SuppressWarnings("unchecked")
        Map<String, Object> diameter = (Map<String, Object>) out.get("diameter");
        assertEquals(Boolean.TRUE, diameter.get("linkUp"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> messages = (List<Map<String, Object>>) diameter.get("messages");
        assertEquals("IDR", messages.get(0).get("command"));
        assertEquals(Boolean.TRUE, messages.get(0).get("sent"));
        assertEquals("PPR", messages.get(1).get("command"));
    }

    /* --------------------- suspend / resume / delete ---------------- */

    @Test
    void suspendPushesClrAndRtrThenSuspends() {
        Map<String, Object> out = svc.suspend(IMSI);
        assertEquals(Boolean.TRUE, out.get("suspended"));
        assertEquals(List.of("CLR", "RTR"), push.calls);
        assertTrue(db.committed());
        assertTrue(db.calls("enabled = false").get(0).sql().contains("purged = true"));
    }

    @Test
    void unsentMessagesAreReportedNotHidden() {
        svc.pushOverride = DiameterPushPort.NONE;
        Map<String, Object> out = svc.suspend(IMSI);
        @SuppressWarnings("unchecked")
        Map<String, Object> diameter = (Map<String, Object>) out.get("diameter");
        assertEquals(Boolean.FALSE, diameter.get("linkUp"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> messages = (List<Map<String, Object>>) diameter.get("messages");
        assertEquals(Boolean.FALSE, messages.get(0).get("sent"));
        assertEquals("Diameter not wired", messages.get(0).get("reason"));
    }

    @Test
    void resumeIsAProfileChangePushingIdrAndPpr() {
        Map<String, Object> out = svc.resume(IMSI);
        assertEquals(Boolean.TRUE, out.get("resumed"));
        assertEquals(List.of("IDR", "PPR"), push.calls);
        assertTrue(db.committed());
    }

    @Test
    void deleteRemovesEveryRowAndAudits() {
        Map<String, Object> out = svc.delete(IMSI);
        assertEquals(Boolean.TRUE, out.get("deleted"));
        assertEquals(List.of("CLR", "RTR"), push.calls);
        assertTrue(db.committed());
        assertFalse(db.calls("DELETE FROM epc_subscriber").isEmpty());
        assertFalse(db.calls("DELETE FROM epc_secret").isEmpty());
        assertFalse(db.calls("DELETE FROM epc_apn_profile").isEmpty());
        assertFalse(db.calls("epc_admin_audit").isEmpty());
    }

    @Test
    void deleteUnknownIs404() {
        assertStatus(404, () -> svc.delete("001010000000099"));
    }

    /* ---------------------------- change SIM ------------------------ */

    @Test
    void changeSimRenamesEveryRowInOneTransaction() {
        Map<String, Object> out = svc.changeSim(IMSI, "{\"newImsi\":\"001010000000007\"}");
        assertEquals("001010000000007", out.get("imsi"));
        assertTrue(db.committed());
        assertFalse(db.calls("UPDATE epc_subscriber SET imsi").isEmpty());
        assertFalse(db.calls("UPDATE epc_apn_profile SET imsi").isEmpty());
        assertFalse(db.calls("UPDATE epc_secret SET imsi").isEmpty());
    }

    @Test
    void changeSimRejectsExistingTargetAndBadKey() {
        heap.save(new SubscriberRecord(new SubscriberProfile(new Imsi("001010000000007"),
                "9999999999", true, new PlmnId("001", "01"), List.of(ApnConfig.internet()),
                "internet", QosProfile.pilotDefault(), 0), 0L));
        assertStatus(409, () -> svc.changeSim(IMSI, "{\"newImsi\":\"001010000000007\"}"));
        assertBad("ki", () -> svc.changeSim(IMSI, "{\"ki\":\"nothex\"}"));
    }

    @Test
    void changeSimResetsSqn() {
        svc.changeSim(IMSI, "{\"resetSqn\":true}");
        assertFalse(db.calls("sqn = 0").isEmpty());
    }

    /* ---------------------------- APN / IMS ------------------------- */

    @Test
    void apnProfileValidatesAndWrites() {
        assertBad("qci", () -> svc.upsertApnProfile(IMSI, "internet", "{\"qci\":0}"));
        assertBad("arpPriority", () -> svc.upsertApnProfile(IMSI, "internet", "{\"arpPriority\":0}"));
        assertBad("apn", () -> svc.upsertApnProfile(IMSI, "bad apn", "{}"));

        Map<String, Object> out = svc.upsertApnProfile(IMSI, "internet",
                "{\"qci\":5,\"arpPriority\":1,\"apnAmbrUlBps\":1000,\"apnAmbrDlBps\":2000}");
        assertEquals(Boolean.TRUE, out.get("applied"));
        assertTrue(db.committed());
        FakeJdbc.Call upsert = db.calls("INSERT INTO epc_apn_profile").get(0);
        assertEquals(5, upsert.params().get(3));
        assertEquals(1, upsert.params().get(4));
        assertEquals(List.of("IDR"), push.calls);
    }

    @Test
    void imsIdentityWritesIfcAndPushesPpr() {
        Map<String, Object> out = svc.setImsIdentity(IMSI,
                "{\"impi\":\"001010000000001@ims.lab\","
                + "\"impus\":[\"sip:001010000000001@ims.lab\"],"
                + "\"serviceProfileJson\":\"{\\\"ifc\\\":1}\"}");
        assertEquals(Boolean.TRUE, out.get("applied"));
        assertTrue(db.committed());
        assertFalse(db.calls("UPDATE epc_subscriber SET").isEmpty());
        assertFalse(db.calls("INSERT INTO epc_ims_ifc").isEmpty());
        assertEquals(List.of("PPR"), push.calls);
    }

    @Test
    void subscriberRequiredForApnAndImsWrites() {
        assertStatus(404, () -> svc.upsertApnProfile("001010000000099", "internet", "{}"));
        assertStatus(404, () -> svc.deleteApnProfile("001010000000099", "internet"));
        assertStatus(404, () -> svc.setImsIdentity("001010000000099", "{}"));
    }

    /* ---------------------------- helpers -------------------------- */

    private static void assertStatus(int status, org.junit.jupiter.api.function.Executable ex) {
        WebApplicationException e = assertThrows(WebApplicationException.class, ex);
        assertEquals(status, e.getResponse().getStatus());
    }

    private static void assertBad(String field, org.junit.jupiter.api.function.Executable ex) {
        WebApplicationException e = assertThrows(WebApplicationException.class, ex);
        assertEquals(400, e.getResponse().getStatus());
        @SuppressWarnings("unchecked")
        Map<String, Object> body = (Map<String, Object>) e.getResponse().getEntity();
        assertEquals(field, body.get("field"));
        assertNotNull(body.get("error"));
    }

    /** Diameter port double: records the commands, reports them sent. */
    static final class FakePush implements DiameterPushPort {
        final List<String> calls = new ArrayList<>();
        boolean linkUp = true;

        @Override
        public PushOutcome clr(Imsi imsi) {
            calls.add("CLR");
            return PushOutcome.sent("CLR");
        }

        @Override
        public PushOutcome rtr(SubscriberRecord rec, int reasonCode) {
            calls.add("RTR");
            return PushOutcome.sent("RTR");
        }

        @Override
        public PushOutcome idr(Imsi imsi) {
            calls.add("IDR");
            return PushOutcome.sent("IDR");
        }

        @Override
        public PushOutcome ppr(SubscriberRecord rec) {
            calls.add("PPR");
            return PushOutcome.sent("PPR");
        }

        @Override
        public boolean linkUp() {
            return linkUp;
        }
    }
}
