package et.epc.hss.sbbs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.microjainslee.api.OutboundCommand;
import com.microjainslee.api.RaCommandPort;
import com.microjainslee.ra.jss7.command.Ss7Command;
import com.microjainslee.ra.jss7.event.Ss7MapEvent;
import et.epc.api.ApnConfig;
import et.epc.api.Imsi;
import et.epc.api.PdnType;
import et.epc.api.PlmnId;
import et.epc.api.QosProfile;
import et.epc.api.SubscriberProfile;
import et.epc.hss.HeapHssRepository;
import et.epc.hss.HeapSecretStore;
import et.epc.hss.HlrAuthService;
import et.epc.hss.HlrLocationService;
import et.epc.hss.SubscriberRecord;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.restcomm.protocols.ss7.indicator.RoutingIndicator;
import org.restcomm.protocols.ss7.map.MAPParameterFactoryImpl;
import org.restcomm.protocols.ss7.map.api.MAPApplicationContext;
import org.restcomm.protocols.ss7.map.api.MAPApplicationContextName;
import org.restcomm.protocols.ss7.map.api.MAPApplicationContextVersion;
import org.restcomm.protocols.ss7.map.api.MAPMessageType;
import org.restcomm.protocols.ss7.map.api.MAPParameterFactory;
import org.restcomm.protocols.ss7.map.api.MAPProvider;
import org.restcomm.protocols.ss7.map.api.primitives.GSNAddress;
import org.restcomm.protocols.ss7.map.api.primitives.IMSI;
import org.restcomm.protocols.ss7.map.api.primitives.ISDNAddressString;
import org.restcomm.protocols.ss7.map.api.service.mobility.MAPDialogMobility;
import org.restcomm.protocols.ss7.map.api.service.mobility.MAPServiceMobility;
import org.restcomm.protocols.ss7.map.api.service.mobility.locationManagement.CancellationType;
import org.restcomm.protocols.ss7.map.api.service.mobility.locationManagement.PurgeMSRequest;
import org.restcomm.protocols.ss7.map.api.service.mobility.locationManagement.UpdateGprsLocationRequest;
import org.restcomm.protocols.ss7.map.api.service.mobility.locationManagement.UpdateLocationRequest;
import org.restcomm.protocols.ss7.map.api.service.mobility.subscriberManagement.BearerServiceCodeValue;
import org.restcomm.protocols.ss7.map.api.service.mobility.subscriberManagement.ExtBearerServiceCode;
import org.restcomm.protocols.ss7.map.api.service.mobility.subscriberManagement.ExtTeleserviceCode;
import org.restcomm.protocols.ss7.map.api.service.mobility.subscriberManagement.GPRSSubscriptionData;
import org.restcomm.protocols.ss7.map.api.service.mobility.subscriberManagement.InsertSubscriberDataResponse;
import org.restcomm.protocols.ss7.map.api.service.mobility.subscriberManagement.TeleserviceCodeValue;
import org.restcomm.protocols.ss7.sccp.impl.parameter.SccpAddressImpl;
import org.restcomm.protocols.ss7.sccp.parameter.SccpAddress;

/**
 * MAP-layer tests of the HLR location procedures (TS 29.002 §8.1.2, §8.1.3,
 * §8.1.6, §8.1.7, §8.8.1): real jSS7 MAP parameter objects, a recording MAP
 * dialogue in place of the SCTP stack. The existing SS7 test of this module
 * ({@link HlrSbbTest}) is set up the same way (dynamic proxies + captured
 * ra-jss7 commands); this module has no SCTP peer set-up to reuse.
 *
 * <p>Asserts the MAP operations, their order, parameters and errors.</p>
 */
class HlrSbbMapLayerTest {

    static final Imsi IMSI = new Imsi("001010000000001");
    static final PlmnId HOME = new PlmnId("001", "01");
    static final String HLR_NUMBER = "001010000002";

    final List<OutboundCommand> raCommands = new ArrayList<>();
    final MAPParameterFactory params = new MAPParameterFactoryImpl();

    HeapHssRepository repo;
    HlrLocationService location;
    HlrSbb sbb;

    @BeforeEach
    void setUp() throws Exception {
        repo = new HeapHssRepository();
        repo.save(new SubscriberRecord(new SubscriberProfile(IMSI, "1234567890", true, HOME,
                List.of(ApnConfig.internet()), "internet", QosProfile.pilotDefault(), 0x0800), 0));
        repo.setHlrSubscription(IMSI, "allBearerServices", "telephony", true);
        location = new HlrLocationService(repo, repo, HLR_NUMBER);
        sbb = new HlrSbb(new HlrAuthService(repo, new HeapSecretStore()), location);
        injectRa(sbb);
    }

    // ------------------------------------------------------------ UpdateLocation (CS)

    @Test
    void updateLocationSendsIsdAndAnswersWithTheHlrNumberAfterTheAck() {
        MapNode node = new MapNode(params);
        sbb.onEvent(new Ss7MapEvent.Service("900", MAPMessageType.updateLocation_Request,
                updateLocation(node.dialog, 11, "0010100004", "0010100003")), null);

        Call isd = node.dialog.call("addInsertSubscriberDataRequest");
        assertTrue(raCommands.isEmpty(), "unexpected MAP command: " + raCommands);
        assertNotNull(isd, "TS 29.002 §19.1.1.5: InsertSubscriberData before the UpdateLocation result");
        assertEquals("1234567890", ((ISDNAddressString) isd.args()[1]).getAddress());
        assertEquals(TeleserviceCodeValue.telephony,
                ((ExtTeleserviceCode) ((List<?>) isd.args()[5]).get(0)).getTeleserviceCodeValue());
        assertEquals(BearerServiceCodeValue.allBearerServices,
                ((ExtBearerServiceCode) ((List<?>) isd.args()[4]).get(0)).getBearerServiceCodeValue());
        assertNull(node.dialog.call("addUpdateLocationResponse"), "no result before the ISD ack");
        assertTrue(raCommands.isEmpty());

        sbb.onEvent(new Ss7MapEvent.Service("900", MAPMessageType.insertSubscriberData_Response,
                isdResponse(node.dialog, (Long) isd.result())), null);

        Call answer = node.dialog.call("addUpdateLocationResponse");
        assertNotNull(answer);
        assertEquals(11L, answer.args()[0]);
        assertEquals(HLR_NUMBER, ((ISDNAddressString) answer.args()[1]).getAddress(),
                "TS 29.002 §8.1.2.3: HLR number mandatory on success");
        assertNotNull(node.dialog.call("close"), "the dialogue is closed after the result");
        assertEquals("0010100004", repo.location(IMSI).vlrNumber());
        assertEquals("0010100003", repo.location(IMSI).mscNumber());
    }

    @Test
    void unknownSubscriberIsAnsweredWithMapErrorUnknownSubscriber() {
        MapNode node = new MapNode(params);
        sbb.onEvent(new Ss7MapEvent.Service("901", MAPMessageType.updateLocation_Request,
                updateLocation(node.dialog, 12, "0010100004", "0010100003", "001019999999999")), null);

        Ss7Command.MapReturnError error = assertInstanceOf(Ss7Command.MapReturnError.class, raCommands.get(0));
        assertEquals("901", error.dialogId());
        assertEquals(12L, error.invokeId());
        assertEquals(HlrLocationService.ERR_UNKNOWN_SUBSCRIBER, error.mapErrorCode());
        assertNull(node.dialog.call("addUpdateLocationResponse"));
        assertNull(node.dialog.call("addInsertSubscriberDataRequest"));
    }

    @Test
    void missingHlrNumberIsASystemFailureNotAStandIn() throws Exception {
        location = new HlrLocationService(repo, repo, "");
        sbb = new HlrSbb(new HlrAuthService(repo, new HeapSecretStore()), location);
        injectRa(sbb);
        MapNode node = new MapNode(params);
        sbb.onEvent(new Ss7MapEvent.Service("902", MAPMessageType.updateLocation_Request,
                updateLocation(node.dialog, 13, "0010100004", "0010100003")), null);
        Ss7Command.MapReturnError error = (Ss7Command.MapReturnError) raCommands.get(0);
        assertEquals(HlrLocationService.ERR_SYSTEM_FAILURE, error.mapErrorCode());
        assertNull(node.dialog.call("addInsertSubscriberDataRequest"));
    }

    // ------------------------------------------------------------ UpdateGprsLocation (PS)

    @Test
    void updateGprsLocationSendsGprsDataAndAnswersAfterTheAck() throws Exception {
        repo.upsertApnProfile(IMSI, new ApnConfig("internet", PdnType.IPV4, QosProfile.pilotDefault(),
                false, null), 0x0800, true);
        repo.setApnMapEncodings(IMSI, "internet", "21", "0B921F");
        MapNode node = new MapNode(params);
        sbb.onEvent(new Ss7MapEvent.Service("910", MAPMessageType.updateGprsLocation_Request,
                updateGprsLocation(node.dialog, 21, "0010100006")), null);

        Call isd = node.dialog.call("addInsertSubscriberDataRequest");
        assertNotNull(isd);
        GPRSSubscriptionData gprs = (GPRSSubscriptionData) isd.args()[15];
        assertEquals(1, gprs.getGPRSDataList().size());
        assertEquals("internet", gprs.getGPRSDataList().get(0).getAPN().getApn());
        assertEquals("0B921F", hex(gprs.getGPRSDataList().get(0).getQoSSubscribed().getData()));
        assertNotNull(isd.args()[17], "TS 29.002 §8.8.1.3: network access mode to the SGSN");

        sbb.onEvent(new Ss7MapEvent.Service("910", MAPMessageType.insertSubscriberData_Response,
                isdResponse(node.dialog, (Long) isd.result())), null);
        Call answer = node.dialog.call("addUpdateGprsLocationResponse");
        assertNotNull(answer);
        assertEquals(21L, answer.args()[0]);
        assertEquals(HLR_NUMBER, ((ISDNAddressString) answer.args()[1]).getAddress());
        assertEquals("0010100006", repo.location(IMSI).sgsnNumber());
        assertEquals("c0010100", repo.location(IMSI).sgsnAddress());
    }

    @Test
    void segmentedIsdSendsCompleteDataListOnlyInTheFirstInvoke() {
        for (int i = 1; i <= 9; i++) {
            repo.upsertApnProfile(IMSI, new ApnConfig("apn" + i, PdnType.IPV4, QosProfile.pilotDefault(),
                    false, null), 0, i == 1);
            repo.setApnMapEncodings(IMSI, "apn" + i, "21", "0B921F");
        }
        MapNode node = new MapNode(params);
        sbb.onEvent(new Ss7MapEvent.Service("915", MAPMessageType.updateGprsLocation_Request,
                updateGprsLocation(node.dialog, 22, "0010100006")), null);

        List<Call> isds = node.dialog.calls.stream()
                .filter(c -> c.method().equals("addInsertSubscriberDataRequest")).toList();
        assertEquals(2, isds.size(), "9 PDP contexts with 8 per ISD = 2 invokes (Annex C.3.1)");
        assertTrue(((GPRSSubscriptionData) isds.get(0).args()[15]).getCompleteDataListIncluded(),
                "first segment: complete data list");
        assertFalse(((GPRSSubscriptionData) isds.get(1).args()[15]).getCompleteDataListIncluded(),
                "later segments must not replace what the first one inserted");
    }

    @Test
    void updateWaitsForEveryIsdSegmentAck() {
        for (int i = 1; i <= 9; i++) {
            repo.upsertApnProfile(IMSI, new ApnConfig("apn" + i, PdnType.IPV4, QosProfile.pilotDefault(),
                    false, null), 0, i == 1);
            repo.setApnMapEncodings(IMSI, "apn" + i, "21", "0B921F");
        }
        MapNode node = new MapNode(params);
        sbb.onEvent(new Ss7MapEvent.Service("916", MAPMessageType.updateGprsLocation_Request,
                updateGprsLocation(node.dialog, 23, "0010100006")), null);
        List<Call> isds = node.dialog.calls.stream()
                .filter(c -> c.method().equals("addInsertSubscriberDataRequest")).toList();

        sbb.onEvent(new Ss7MapEvent.Service("916", MAPMessageType.insertSubscriberData_Response,
                isdResponse(node.dialog, (Long) isds.get(0).result())), null);
        assertNull(node.dialog.call("addUpdateGprsLocationResponse"), "one segment is still pending");
        assertEquals(1, location.pending("916").isdInvokeIds().size());

        sbb.onEvent(new Ss7MapEvent.Service("916", MAPMessageType.insertSubscriberData_Response,
                isdResponse(node.dialog, (Long) isds.get(1).result())), null);
        assertNotNull(node.dialog.call("addUpdateGprsLocationResponse"));
        assertNull(location.pending("916"));
    }

    @Test
    void dialogTimeoutDropsThePendingUpdate() {
        MapNode node = new MapNode(params);
        sbb.onEvent(new Ss7MapEvent.Service("917", MAPMessageType.updateLocation_Request,
                updateLocation(node.dialog, 31, "0010100004", "0010100003")), null);
        assertNotNull(location.pending("917"));

        sbb.onEvent(new Ss7MapEvent.Dialog("917", Ss7MapEvent.Kind.TIMEOUT, "no answer"), null);
        assertNull(location.pending("917"), "no late ISD ack may answer a timed-out update");
    }

    // ------------------------------------------------------------ PurgeMS
    @Test
    void purgeMsFreezesTmsiForTheStoredVlr() {
        repo.setVlrLocation(IMSI, "0010100004", "0010100003");
        MapNode node = new MapNode(params);
        sbb.onEvent(new Ss7MapEvent.Service("920", MAPMessageType.purgeMS_Request,
                purgeMs(node.dialog, 31, "0010100004", null)), null);

        Call rsp = node.dialog.call("addPurgeMSResponse");
        assertNotNull(rsp);
        assertEquals(31L, rsp.args()[0]);
        assertEquals(Boolean.TRUE, rsp.args()[1], "TS 29.002 §8.1.6.3: Freeze TMSI when the VLR number matches");
        assertEquals(Boolean.FALSE, rsp.args()[2]);
    }

    @Test
    void purgeMsUnknownSubscriberIsAMapError() {
        MapNode node = new MapNode(params);
        sbb.onEvent(new Ss7MapEvent.Service("921", MAPMessageType.purgeMS_Request,
                purgeMs(node.dialog, 32, "0010100004", null, "001019999999999")), null);
        Ss7Command.MapReturnError error = (Ss7Command.MapReturnError) raCommands.get(0);
        assertEquals(HlrLocationService.ERR_UNKNOWN_SUBSCRIBER, error.mapErrorCode());
    }

    // ------------------------------------------------------------ ISD negative answer

    @Test
    void isdUserErrorFailsTheUpdateWithThatError() {
        MapNode node = new MapNode(params);
        sbb.onEvent(new Ss7MapEvent.Service("930", MAPMessageType.updateLocation_Request,
                updateLocation(node.dialog, 41, "0010100004", "0010100003")), null);
        long isdInvokeId = (Long) node.dialog.call("addInsertSubscriberDataRequest").result();

        sbb.onEvent(new Ss7MapEvent.Error("930", isdInvokeId, "errorCode36", "unexpected data value"), null);

        Ss7Command.MapReturnError error = (Ss7Command.MapReturnError) raCommands.get(0);
        assertEquals("930", error.dialogId());
        assertEquals(41L, error.invokeId(), "the UpdateLocation invoke is answered, not the ISD one");
        assertEquals(HlrLocationService.ERR_UNEXPECTED_DATA_VALUE, error.mapErrorCode());
        assertNull(node.dialog.call("addUpdateLocationResponse"));
        assertNull(repo.location(IMSI).vlrNumber(), "a failed ISD does not commit the location");
    }

    @Test
    void isdDataMissingIsRelayedForUpdateLocationButNotForGprs() {
        assertEquals(HlrLocationService.ERR_DATA_MISSING,
                HlrSbb.isdErrorCode(HlrLocationService.Domain.CS, "errorCode35"));
        assertEquals(HlrLocationService.ERR_SYSTEM_FAILURE,
                HlrSbb.isdErrorCode(HlrLocationService.Domain.PS, "errorCode35"));
        assertEquals(HlrLocationService.ERR_UNEXPECTED_DATA_VALUE,
                HlrSbb.isdErrorCode(HlrLocationService.Domain.PS, "unexpectedDataValue"));
        assertEquals(HlrLocationService.ERR_SYSTEM_FAILURE,
                HlrSbb.isdErrorCode(HlrLocationService.Domain.PS, "unidentifiedSubscriber"));
    }

    // ------------------------------------------------------------ CancelLocation to previous VLR

    @Test
    void newVlrStartsACancelLocationDialogueToThePreviousVlr() {
        repo.setVlrLocation(IMSI, "0010100004", "0010100003");
        // Coordinator regression (turn 9): a CS update must cancel only the
        // previous VLR (TS 29.002 §19.1.2), never the stored SGSN as well.
        repo.setSgsnLocation(IMSI, "0010100009", "010203");
        MapNode node = new MapNode(params);
        sbb.onEvent(new Ss7MapEvent.Service("940", MAPMessageType.updateLocation_Request,
                updateLocation(node.dialog, 51, "0010100007", "0010100008")), null);

        assertEquals(1, node.created.size(),
                "exactly one CancelLocation dialogue (previous VLR), none to the SGSN");
        Call created = node.created.get(0);
        MAPApplicationContext ac = (MAPApplicationContext) created.args()[0];
        assertEquals(MAPApplicationContextName.locationCancellationContext, ac.getApplicationContextName());
        SccpAddress remote = (SccpAddress) created.args()[3];
        assertEquals("0010100004", remote.getGlobalTitle().getDigits());
        assertEquals(7, remote.getSubsystemNumber());

        Call clr = node.lastCreated.call("addCancelLocationRequest");
        assertNotNull(clr);
        assertEquals("001010000000001", ((IMSI) clr.args()[0]).getData());
        assertEquals(CancellationType.updateProcedure, clr.args()[2]);
        assertNotNull(node.lastCreated.call("send"));
    }

    @Test
    void sameVlrStartsNoCancelLocationDialogue() {
        repo.setVlrLocation(IMSI, "0010100004", "0010100003");
        MapNode node = new MapNode(params);
        sbb.onEvent(new Ss7MapEvent.Service("941", MAPMessageType.updateLocation_Request,
                updateLocation(node.dialog, 52, "0010100004", "0010100003")), null);
        assertTrue(node.created.isEmpty());
    }

    // ------------------------------------------------------------ fakes

    /** One recorded MAP dialogue operation. */
    record Call(String method, Object[] args, Object result) {}

    /** MAP dialogue proxy that records every operation; {@code addXxx} returns a fresh invoke id. */
    static final class RecordingDialog {
        final List<Call> calls = new ArrayList<>();
        final MAPDialogMobility proxy;
        final MAPServiceMobility service;
        final SccpAddress localAddress;
        final MAPApplicationContext applicationContext = MAPApplicationContext.getInstance(
                MAPApplicationContextName.networkLocUpContext, MAPApplicationContextVersion.version3);
        Object userObject;
        long nextInvokeId = 100;

        RecordingDialog(MAPServiceMobility service, SccpAddress localAddress) {
            this.service = service;
            this.localAddress = localAddress;
            this.proxy = (MAPDialogMobility) Proxy.newProxyInstance(
                    HlrSbbMapLayerTest.class.getClassLoader(), new Class<?>[] {MAPDialogMobility.class},
                    (p, m, a) -> {
                        switch (m.getName()) {
                            case "getService": return service;
                            case "getLocalAddress": return localAddress;
                            case "getApplicationContext": return applicationContext;
                            case "getNetworkId": return 0;
                            case "getUserObject": return userObject;
                            case "setUserObject": userObject = a[0]; return null;
                            case "hashCode": return System.identityHashCode(p);
                            case "equals": return p == a[0];
                            case "toString": return "RecordingDialog";
                            default:
                        }
                        Object result = m.getName().startsWith("add")
                                ? (m.getReturnType() == Long.class ? Long.valueOf(nextInvokeId++) : null)
                                : m.getReturnType() == boolean.class ? false : null;
                        calls.add(new Call(m.getName(), a == null ? new Object[0] : a, result));
                        return result;
                    });
        }

        Call call(String method) {
            return calls.stream().filter(c -> c.method().equals(method)).findFirst().orElse(null);
        }
    }

    /** MAP node proxy: provider (parameter factory) + mobility service that creates dialogues. */
    static final class MapNode {
        final RecordingDialog dialog;
        final MAPServiceMobility service;
        final List<Call> created = new ArrayList<>();
        RecordingDialog lastCreated;

        MapNode(MAPParameterFactory params) {
            MAPProvider provider = proxy(MAPProvider.class, (m, a) ->
                    "getMAPParameterFactory".equals(m.getName()) ? params : defaultValue(m));

            MAPServiceMobility[] self = new MAPServiceMobility[1];
            service = proxy(MAPServiceMobility.class, (m, a) -> {
                if ("getMAPProvider".equals(m.getName())) {
                    return provider;
                }
                if ("createNewDialog".equals(m.getName())) {
                    created.add(new Call(m.getName(), a, null));
                    lastCreated = new RecordingDialog(self[0], null);
                    return lastCreated.proxy;
                }
                return defaultValue(m);
            });
            self[0] = service;
            dialog = new RecordingDialog(service, new SccpAddressImpl(
                    RoutingIndicator.ROUTING_BASED_ON_DPC_AND_SSN, null, 1, 6));
        }
    }

    // ------------------------------------------------------------ request proxies

    static UpdateLocationRequest updateLocation(RecordingDialog dialog, long invokeId, String vlr,
                                               String msc) {
        return updateLocation(dialog, invokeId, vlr, msc, IMSI.digits());
    }

    static UpdateLocationRequest updateLocation(RecordingDialog dialog, long invokeId, String vlr,
                                               String msc, String imsi) {
        IMSI mapImsi = mapImsi(imsi);
        ISDNAddressString vlrAddress = isdn(vlr);
        ISDNAddressString mscAddress = isdn(msc);
        return proxy(UpdateLocationRequest.class, (m, a) -> switch (m.getName()) {
            case "getMAPDialog" -> dialog.proxy;
            case "getInvokeId" -> invokeId;
            case "getImsi" -> mapImsi;
            case "getVlrNumber" -> vlrAddress;
            case "getMscNumber" -> mscAddress;
            case "getMapProtocolVersion" -> 3L;
            case "getMessageType" -> MAPMessageType.updateLocation_Request;
            default -> defaultValue(m);
        });
    }

    static UpdateGprsLocationRequest updateGprsLocation(RecordingDialog dialog, long invokeId, String sgsn) {
        IMSI mapImsi = mapImsi(IMSI.digits());
        ISDNAddressString sgsnNumber = isdn(sgsn);
        GSNAddress gsn = proxy(GSNAddress.class, (m, a) ->
                "getGSNAddressData".equals(m.getName()) ? new byte[] {(byte) 0xC0, 1, 1, 0} : defaultValue(m));
        return proxy(UpdateGprsLocationRequest.class, (m, a) -> switch (m.getName()) {
            case "getMAPDialog" -> dialog.proxy;
            case "getInvokeId" -> invokeId;
            case "getImsi" -> mapImsi;
            case "getSgsnNumber" -> sgsnNumber;
            case "getSgsnAddress" -> gsn;
            case "getMessageType" -> MAPMessageType.updateGprsLocation_Request;
            default -> defaultValue(m);
        });
    }

    static PurgeMSRequest purgeMs(RecordingDialog dialog, long invokeId, String vlr, String sgsn) {
        return purgeMs(dialog, invokeId, vlr, sgsn, IMSI.digits());
    }

    static PurgeMSRequest purgeMs(RecordingDialog dialog, long invokeId, String vlr, String sgsn, String imsi) {
        IMSI mapImsi = mapImsi(imsi);
        ISDNAddressString vlrAddress = vlr == null ? null : isdn(vlr);
        ISDNAddressString sgsnAddress = sgsn == null ? null : isdn(sgsn);
        return proxy(PurgeMSRequest.class, (m, a) -> switch (m.getName()) {
            case "getMAPDialog" -> dialog.proxy;
            case "getInvokeId" -> invokeId;
            case "getImsi" -> mapImsi;
            case "getVlrNumber" -> vlrAddress;
            case "getSgsnNumber" -> sgsnAddress;
            case "getMessageType" -> MAPMessageType.purgeMS_Request;
            default -> defaultValue(m);
        });
    }

    static InsertSubscriberDataResponse isdResponse(RecordingDialog dialog, long invokeId) {
        return proxy(InsertSubscriberDataResponse.class, (m, a) -> switch (m.getName()) {
            case "getMAPDialog" -> dialog.proxy;
            case "getInvokeId" -> invokeId;
            case "getMessageType" -> MAPMessageType.insertSubscriberData_Response;
            default -> defaultValue(m);
        });
    }

    static IMSI mapImsi(String digits) {
        return proxy(IMSI.class, (m, a) -> "getData".equals(m.getName()) ? digits : defaultValue(m));
    }

    static ISDNAddressString isdn(String digits) {
        return proxy(ISDNAddressString.class, (m, a) ->
                "getAddress".equals(m.getName()) ? digits : defaultValue(m));
    }

    static String hex(byte[] data) {
        StringBuilder b = new StringBuilder();
        for (byte x : data) {
            b.append(String.format("%02X", x));
        }
        return b.toString();
    }

    void injectRa(HlrSbb target) throws Exception {
        Field f = HlrSbb.class.getDeclaredField("ss7Ra");
        f.setAccessible(true);
        f.set(target, (RaCommandPort) raCommands::add);
    }

    @SuppressWarnings("unchecked")
    static <T> T proxy(Class<T> type, Handler handler) {
        return (T) Proxy.newProxyInstance(HlrSbbMapLayerTest.class.getClassLoader(),
                new Class<?>[] {type}, (p, m, a) -> handler.handle(m, a));
    }

    /** Two-argument invocation handler used by {@link #proxy}. */
    @FunctionalInterface
    interface Handler {
        Object handle(Method method, Object[] args) throws Throwable;
    }

    static Object defaultValue(Method m) {
        Class<?> t = m.getReturnType();
        if (t == boolean.class) {
            return false;
        }
        if (t == long.class) {
            return 0L;
        }
        if (t == int.class) {
            return 0;
        }
        return null;
    }
}
