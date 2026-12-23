package et.elisa.ims.cx;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.microjainslee.ra.diameter.command.SendDiameterAnswer;
import com.microjainslee.ra.diameter.events.DiameterRequestEvent;
import et.elisa.ims.hss.HssLiteService;
import et.elisa.ims.reg.BindingStore;
import et.elisa.ims.support.ImsTestSupport;
import et.elisa.ims.support.ImsTestSupport.CapturingRa;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/** HSS-initiated Cx (RTR / PPR) and the HSS-side SAR assignment type. */
class CxServerTest {

    static final String XML = """
            <IMSSubscription><PrivateID>alice@ims.lab</PrivateID><ServiceProfile>
            <PublicIdentity><Identity>sip:alice@ims.lab</Identity></PublicIdentity>
            </ServiceProfile></IMSSubscription>
            """;

    static final class RecordingBindings extends BindingStore {
        final List<String> removed = new ArrayList<>();

        @Override public int remove(String impu) {
            removed.add(impu);
            return 1;
        }
    }

    static final class EmptyBindings extends BindingStore {
        @Override public int remove(String impu) {
            return 0;
        }
    }

    static class RecordingHss extends HssLiteService {
        final AtomicInteger lastAssignmentType = new AtomicInteger(-1);
        volatile String marServerName;
        volatile String marOriginHost;
        volatile String marOriginRealm;

        @Override public Map<Integer, String> handleSar(String impi, String impu, int assignmentType) {
            lastAssignmentType.set(assignmentType);
            return CxCodec.saaOk();
        }

        @Override public Map<Integer, String> handleMar(String impi, String impu, String serverName,
                                                        String originHost, String originRealm,
                                                        String callId, String randAutsHex) {
            marServerName = serverName;
            marOriginHost = originHost;
            marOriginRealm = originRealm;
            return CxCodec.maaAvps(impi, "00".repeat(32), "11".repeat(8), "22".repeat(16), "33".repeat(16));
        }
    }

    static final class MismatchingHss extends RecordingHss {
        @Override public Map<Integer, String> handleUar(String impi, String impu) {
            return Map.of(CxCodec.RESULT_CODE, "5002");
        }

        @Override public Map<Integer, String> handleMar(String impi, String impu, String serverName,
                                                         String originHost, String originRealm,
                                                         String callId, String randAutsHex) {
            return Map.of(CxCodec.RESULT_CODE, "5002");
        }

        @Override public Map<Integer, String> handleSar(String impi, String impu, int assignmentType) {
            return Map.of(CxCodec.RESULT_CODE, "5002");
        }
    }

    private static DiameterRequestEvent request(int cmd, Map<Integer, String> avps) {
        return new DiameterRequestEvent("sess-1", CxCodec.CX_APP_ID, cmd, 11L, 22L,
                "hss.ims.lab", "ims.lab", "scscf.ims.lab", "ims.lab", avps);
    }

    private static DiameterRequestEvent request(int cmd, Map<Integer, String> avps,
                                                List<com.microjainslee.ra.diameter.avp.DiameterAvp> structured) {
        return new DiameterRequestEvent("sess-1", CxCodec.CX_APP_ID, cmd, 11L, 22L,
                "hss.ims.lab", "ims.lab", "scscf.ims.lab", "ims.lab", avps, structured);
    }

    @Test
    void rtrRemovesBindingsAndProfileThenAnswersRta() {
        CxServer server = new CxServer();
        server.roles = ImsTestSupport.roles(false, false, true, false);
        RecordingBindings bindings = new RecordingBindings();
        server.bindings = bindings;
        CxUserDataStore store = new CxUserDataStore().shareMemory(new ConcurrentHashMap<>());
        server.userData = store;
        store.put(CxUserData.parse(XML));
        CapturingRa ra = new CapturingRa();
        server.bindDiameter(ra);

        server.onRequest(request(CxCodec.RTR, Map.of(
                CxCodec.USER_NAME, "alice@ims.lab",
                CxCodec.PUBLIC_IDENTITY, "sip:alice@ims.lab",
                CxCodec.DEREGISTRATION_REASON, "0")));

        SendDiameterAnswer ans = ra.ofType(SendDiameterAnswer.class).getFirst();
        assertEquals(CxCodec.RTA, ans.commandCode());
        assertEquals(CxCodec.SUCCESS, ans.resultCode());
        assertEquals("sess-1", ans.sessionId(), "RTA correlates to the initiating RTR Session-Id");
        assertEquals(List.of("sip:alice@ims.lab"), bindings.removed);
        assertTrue(store.find("sip:alice@ims.lab").isEmpty(), "RTR ends the cached profile too");
    }

    @Test
    void rtrWithOnlyUserNameUsesTheProfileIndex() {
        CxServer server = new CxServer();
        server.roles = ImsTestSupport.roles(false, false, true, false);
        server.bindings = new RecordingBindings();
        CxUserDataStore store = new CxUserDataStore().shareMemory(new ConcurrentHashMap<>());
        server.userData = store;
        store.put(CxUserData.parse(XML));
        CapturingRa ra = new CapturingRa();
        server.bindDiameter(ra);

        server.onRequest(request(CxCodec.RTR, Map.of(CxCodec.USER_NAME, "alice@ims.lab")));

        assertEquals(CxCodec.SUCCESS,
                ra.ofType(SendDiameterAnswer.class).getFirst().resultCode());
        assertTrue(store.find("sip:alice@ims.lab").isEmpty());
    }

    @Test
    void rtrForUnknownSubscriptionAnswersUserUnknown() {
        CxServer server = new CxServer();
        server.roles = ImsTestSupport.roles(false, false, true, false);
        server.bindings = new EmptyBindings();
        server.userData = new CxUserDataStore().shareMemory(new ConcurrentHashMap<>());
        CapturingRa ra = new CapturingRa();
        server.bindDiameter(ra);

        server.onRequest(request(CxCodec.RTR, Map.of(
                CxCodec.USER_NAME, "ghost@ims.lab",
                CxCodec.DEREGISTRATION_REASON, "0")));

        assertEquals(CxCodec.ERROR_USER_UNKNOWN,
                experimentalResult(ra.ofType(SendDiameterAnswer.class).getFirst()),
                "TS 29.229 §6.1.10: an unknown subscription answers DIAMETER_ERROR_USER_UNKNOWN");
    }

    @Test
    void pprUpdatesProfileAndAnswersPpa() {
        CxServer server = new CxServer();
        server.roles = ImsTestSupport.roles(false, false, true, false);
        CxUserDataStore store = new CxUserDataStore().shareMemory(new ConcurrentHashMap<>());
        server.userData = store;
        CapturingRa ra = new CapturingRa();
        server.bindDiameter(ra);
        String updated = XML.replace("</ServiceProfile>",
                "<InitialFilterCriteria><Priority>0</Priority><ApplicationServer>"
                        + "<ServerName>sip:as@ims.lab</ServerName></ApplicationServer>"
                        + "</InitialFilterCriteria></ServiceProfile>");

        server.onRequest(request(CxCodec.PPR, Map.of(
                CxCodec.USER_NAME, "alice@ims.lab", CxCodec.USER_DATA, updated)));

        SendDiameterAnswer ans = ra.ofType(SendDiameterAnswer.class).getFirst();
        assertEquals(CxCodec.PPA, ans.commandCode());
        assertEquals(CxCodec.SUCCESS, ans.resultCode());
        assertEquals("sess-1", ans.sessionId(), "PPA correlates to the initiating PPR Session-Id");
        assertEquals("{\"as\":[\"sip:as@ims.lab\"]}",
                store.find("sip:alice@ims.lab").orElseThrow().ifcJson());
    }

    @Test
    void pprWithUnparsableUserDataAnswersNotSupported() {
        CxServer server = new CxServer();
        server.roles = ImsTestSupport.roles(false, false, true, false);
        CxUserDataStore store = new CxUserDataStore().shareMemory(new ConcurrentHashMap<>());
        server.userData = store;
        CapturingRa ra = new CapturingRa();
        server.bindDiameter(ra);

        server.onRequest(request(CxCodec.PPR, Map.of(
                CxCodec.USER_NAME, "alice@ims.lab", CxCodec.USER_DATA, "not-xml")));

        assertEquals(CxCodec.NOT_SUPPORTED_USER_DATA,
                experimentalResult(ra.ofType(SendDiameterAnswer.class).getFirst()));
        assertTrue(store.find("sip:alice@ims.lab").isEmpty());
    }

    @Test
    void marCarriesServerNameAndDialogueOriginToTheHss() {
        CxServer server = new CxServer();
        server.roles = ImsTestSupport.roles(false, false, true, true);
        RecordingHss hss = new RecordingHss();
        server.hss = hss;
        CapturingRa ra = new CapturingRa();
        server.bindDiameter(ra);

        server.onRequest(request(CxCodec.MAR, Map.of(
                CxCodec.USER_NAME, "alice@ims.lab",
                CxCodec.PUBLIC_IDENTITY, "sip:alice@ims.lab",
                CxCodec.SERVER_NAME, "sip:scscf.ims.lab:5060")));

        assertEquals("sip:scscf.ims.lab:5060", hss.marServerName,
                "TS 29.228 §6.3.1 step 5 needs the S-CSCF name from the request");
        assertEquals("hss.ims.lab", hss.marOriginHost,
                "the route is the Origin-Host of the dialogue (§8.1.1), not the Server-Name host");
        assertEquals("ims.lab", hss.marOriginRealm);
        assertEquals(CxCodec.SUCCESS,
                ra.ofType(SendDiameterAnswer.class).getFirst().resultCode());
    }

    @Test
    void sarCarriesServerAssignmentTypeToTheHss() {
        CxServer server = new CxServer();
        server.roles = ImsTestSupport.roles(false, false, true, true);
        RecordingHss hss = new RecordingHss();
        server.hss = hss;
        CapturingRa ra = new CapturingRa();
        server.bindDiameter(ra);

        server.onRequest(request(CxCodec.SAR, Map.of(
                CxCodec.USER_NAME, "alice@ims.lab",
                CxCodec.PUBLIC_IDENTITY, "sip:alice@ims.lab",
                CxCodec.SERVER_ASSIGNMENT_TYPE, "5")));

        assertEquals(CxCodec.SAT_USER_DEREGISTRATION, hss.lastAssignmentType.get());
        assertEquals(CxCodec.SUCCESS,
                ra.ofType(SendDiameterAnswer.class).getFirst().resultCode());
    }

    /** RFC 6733 §7 bullets (spec lines 4946-4948) + §7.1.5 (lines 5176-5180) requires 5004 with the offending
     * AVP in Failed-AVP; §7.5 (lines 5352, 5397-5399) defines grouped AVP 279. Flags follow
     * RFC 6733's §7 AVP table line 3152 and TS 29.229 Table 6.3.1 line 1308. */
    @Test
    void sarWithMalformedAssignmentTypeAnswersInvalidAvpValue() {
        CxServer server = new CxServer();
        server.roles = ImsTestSupport.roles(false, false, true, true);
        RecordingHss hss = new RecordingHss();
        server.hss = hss;
        CapturingRa ra = new CapturingRa();
        server.bindDiameter(ra);

        server.onRequest(request(CxCodec.SAR, Map.of(
                CxCodec.USER_NAME, "alice@ims.lab",
                CxCodec.SERVER_ASSIGNMENT_TYPE, "not-a-number"), List.of(
                com.microjainslee.ra.diameter.avp.DiameterAvp.utf8(
                        CxCodec.SERVER_ASSIGNMENT_TYPE, CxCodec.VENDOR_3GPP, "not-a-number", true))));

        SendDiameterAnswer answer = ra.ofType(SendDiameterAnswer.class).getFirst();
        assertEquals(5004L, answer.resultCode(),
                "RFC 6733 §7.1.5 invalid-AVP-value uses base Result-Code 5004");
        assertTrue(answer.avpsStructured().stream().noneMatch(a -> a.code() == CxCodec.EXPERIMENTAL_RESULT),
                "the RFC base error is Result-Code, not a Cx Experimental-Result");
        var failedAvp = answer.avpsStructured().stream().filter(a -> a.code() == 279)
                .findFirst().orElseThrow(() -> new AssertionError("missing RFC 6733 Failed-AVP"));
        assertEquals(com.microjainslee.ra.diameter.avp.DiameterAvp.Type.GROUPED, failedAvp.type());
        assertEquals(0L, failedAvp.vendorId(), "Failed-AVP is a base RFC AVP");
        assertTrue(failedAvp.mandatory(), "RFC 6733 AVP table requires Failed-AVP M bit");
        var offending = failedAvp.children().stream()
                .filter(a -> a.code() == CxCodec.SERVER_ASSIGNMENT_TYPE)
                .findFirst().orElseThrow(() -> new AssertionError("Failed-AVP lacks AVP 614"));
        assertEquals(CxCodec.VENDOR_3GPP, offending.vendorId());
        assertTrue(offending.mandatory(), "TS 29.229 marks Server-Assignment-Type mandatory");
        assertEquals(com.microjainslee.ra.diameter.avp.DiameterAvp.Type.UTF8_STRING, offending.type(),
                "Failed-AVP copies the malformed AVP's received type");
        assertEquals("not-a-number", offending.asUtf8(),
                "Failed-AVP must retain the invalid value received in the request");
        assertEquals(1, failedAvp.children().size(), "do not echo unrelated request AVPs");
        assertEquals(-1, hss.lastAssignmentType.get(), "no HSS assignment on a malformed AVP");
    }

    /** Coordinator (turn 85): without a structured AVP 614 the answer must still be sent
     * (RFC 6733 §7.1.5), synthesized from the received string value — never no answer. */
    @Test
    void sarWithMalformedAssignmentTypeAndNoStructuredAvpStillAnswers5004WithFailedAvp() {
        CxServer server = new CxServer();
        server.roles = ImsTestSupport.roles(false, false, true, true);
        server.hss = new RecordingHss();
        CapturingRa ra = new CapturingRa();
        server.bindDiameter(ra);

        server.onRequest(request(CxCodec.SAR, Map.of(
                CxCodec.USER_NAME, "alice@ims.lab",
                CxCodec.SERVER_ASSIGNMENT_TYPE, "not-a-number"), List.of()));

        SendDiameterAnswer answer = ra.ofType(SendDiameterAnswer.class).getFirst();
        assertEquals(5004L, answer.resultCode());
        var failedAvp = answer.avpsStructured().stream().filter(a -> a.code() == 279)
                .findFirst().orElseThrow(() -> new AssertionError("missing RFC 6733 Failed-AVP"));
        var offending = failedAvp.children().stream()
                .filter(a -> a.code() == CxCodec.SERVER_ASSIGNMENT_TYPE)
                .findFirst().orElseThrow(() -> new AssertionError("Failed-AVP lacks AVP 614"));
        assertEquals(CxCodec.VENDOR_3GPP, offending.vendorId());
        assertEquals("not-a-number", offending.asUtf8(),
                "synthesized Failed-AVP retains the received value");
    }

    @Test
    void unknownCommandInHssRoleAnswersCommandUnsupported() {
        CxServer server = new CxServer();
        server.roles = ImsTestSupport.roles(false, false, false, true);
        CapturingRa ra = new CapturingRa();
        server.bindDiameter(ra);

        server.onRequest(request(999, Map.of()));

        assertEquals(3001L, ra.ofType(SendDiameterAnswer.class).getFirst().resultCode());
    }

    /** TS 29.228 §6.1.1.1 lines 944-946 / §6.3.1 lines 2355-2356: wire error is Experimental-Result 5002. */
    @Test
    void identityMismatchOnUarMarAndSarIsEncodedAsExperimentalResult() {
        CxServer server = new CxServer();
        server.roles = ImsTestSupport.roles(false, false, true, true);
        server.hss = new MismatchingHss();
        CapturingRa ra = new CapturingRa();
        server.bindDiameter(ra);
        Map<Integer, String> identities = Map.of(
                CxCodec.USER_NAME, "impi-a@ims.lab",
                CxCodec.PUBLIC_IDENTITY, "sip:public-b@ims.lab",
                CxCodec.SERVER_NAME, "sip:scscf.ims.lab:5060");

        for (int command : List.of(CxCodec.UAR, CxCodec.MAR, CxCodec.SAR)) {
            server.onRequest(request(command, identities));
            SendDiameterAnswer answer = ra.ofType(SendDiameterAnswer.class).getLast();
            assertEquals(command, answer.commandCode());
            assertEquals("sess-1", answer.sessionId());
            assertEquals(CxCodec.ERROR_IDENTITIES_DONT_MATCH, experimentalResult(answer),
                    "command " + command + " must reject a mismatched IMPI/IMPU pair");
            assertTrue(answer.avpsStructured().stream().noneMatch(a -> a.code() == CxCodec.SIP_AUTH_DATA_ITEM),
                    "a rejected identity pair must not receive authentication vectors");
        }
    }

    /**
     * TS 29.229 §6.2 line 1167-1170: a result code defined in §6.2.2.12 (5012
     * DIAMETER_ERROR_SERVING_NODE_FEATURE_UNSUPPORTED) shall be carried in
     * Experimental-Result and Result-Code shall be absent. (RFC 6733 §7.1 also names 5012
     * as base DIAMETER_UNABLE_TO_COMPLY; TS 29.229 §6.2 governs this Cx answer.)
     */
    @Test
    void unableToComplyUsesExperimentalResultAndContainsNoAuthenticationData() {
        CxServer server = new CxServer();
        server.roles = ImsTestSupport.roles(false, false, true, true);
        server.hss = new RecordingHss() {
            @Override public Map<Integer, String> handleMar(String impi, String impu, String serverName,
                                                             String originHost, String originRealm,
                                                             String callId, String randAutsHex) {
                return Map.of(CxCodec.RESULT_CODE, "5012");
            }
        };
        CapturingRa ra = new CapturingRa();
        server.bindDiameter(ra);

        server.onRequest(request(CxCodec.MAR, Map.of(CxCodec.USER_NAME, "alice@ims.lab")));

        SendDiameterAnswer answer = ra.ofType(SendDiameterAnswer.class).getFirst();
        assertEquals(5012L, experimentalResult(answer),
                "TS 29.229 §6.2.2.12/§6.2: 5012 is Cx-defined so Experimental-Result");
        assertTrue(answer.avpsStructured().stream().noneMatch(a -> a.code() == CxCodec.SIP_AUTH_DATA_ITEM
                || a.code() == CxCodec.SIP_AUTHENTICATE || a.code() == CxCodec.SIP_AUTHORIZATION));
    }

    /**
     * TS 29.229 §6.2 (:1167-1170): when the answer AVPs cannot be encoded, the fallback
     * 5012 (§6.2.2.12) is still Cx-defined, so it must travel in Experimental-Result with
     * Result-Code absent - not as a base Result-Code (RFC 6733 §7.1 also names 5012 base).
     */
    @Test
    void unencodableAnswerStillCarries5012InExperimentalResult() {
        CxServer server = new CxServer();
        server.roles = ImsTestSupport.roles(false, false, true, true);
        server.hss = new RecordingHss() {
            @Override public Map<Integer, String> handleSar(String impi, String impu, int assignmentType) {
                return Map.of(CxCodec.SERVER_ASSIGNMENT_TYPE, "not-a-number"); // toAnswerWire throws
            }
        };
        CapturingRa ra = new CapturingRa();
        server.bindDiameter(ra);

        server.onRequest(request(CxCodec.SAR, Map.of(CxCodec.USER_NAME, "alice@ims.lab")));

        SendDiameterAnswer answer = ra.ofType(SendDiameterAnswer.class).getFirst();
        assertEquals(5012L, experimentalResult(answer),
                "the encoding fallback 5012 is Cx-defined: Experimental-Result, base Result-Code absent");
    }

    /** TS 29.229 §6.2: the 3GPP outcomes travel in Experimental-Result, without a Result-Code. */
    private static long experimentalResult(SendDiameterAnswer answer) {
        assertEquals(0L, answer.resultCode());
        return answer.avpsStructured().stream().filter(a -> a.code() == 297).findFirst().orElseThrow()
                .children().stream().filter(a -> a.code() == 298).findFirst().orElseThrow().asUnsigned32();
    }
}
