package et.epc.hss;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import et.epc.api.ApnConfig;
import et.epc.api.Imsi;
import et.epc.api.PdnType;
import et.epc.api.PlmnId;
import et.epc.api.QosProfile;
import et.epc.api.SubscriberProfile;
import et.epc.hss.HlrLocationService.CancelType;
import et.epc.hss.HlrLocationService.Domain;
import et.epc.hss.HlrLocationService.PurgePlan;
import et.epc.hss.HlrLocationService.PushResult;
import et.epc.hss.HlrLocationService.UpdatePlan;
import et.epc.hss.HlrLocationService.UpdateRequest;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * HLR location management on the shared subscriber store (TS 29.002 §8.1.2,
 * §8.1.7, §8.1.6, §8.1.3): errors, per-domain location, cancellation of the
 * previous serving node, InsertSubscriberData content and segmentation.
 */
class HlrLocationServiceTest {

    static final Imsi IMSI = new Imsi("001010000000001");
    static final Imsi UNKNOWN = new Imsi("001019999999999");
    static final PlmnId HOME = new PlmnId("001", "01");

    HeapHssRepository repo;
    HlrLocationService hlr;

    @BeforeEach
    void setUp() {
        repo = new HeapHssRepository();
        repo.save(new SubscriberRecord(new SubscriberProfile(IMSI, "1234567890", true, HOME,
                List.of(ApnConfig.internet()), "internet", QosProfile.pilotDefault(), 0x0800), 0));
        repo.setHlrSubscription(IMSI, "telephony", "telephony", true);
        hlr = new HlrLocationService(repo, repo, "001010000002");
    }

    static UpdateRequest cs(String vlr) {
        return new UpdateRequest(Domain.CS, IMSI, vlr, "0010100003", null, null, false, 3);
    }

    static UpdateRequest ps(String sgsn) {
        return new UpdateRequest(Domain.PS, IMSI, null, null, sgsn, "C0010100", false, 3);
    }

    @Test
    void unknownSubscriberIsRejected() {
        UpdatePlan plan = hlr.update(new UpdateRequest(Domain.CS, UNKNOWN, "0010100004", "0010100005",
                null, null, false, 3));
        assertEquals(HlrLocationService.ERR_UNKNOWN_SUBSCRIBER, plan.mapError(),
                "TS 29.002 §8.1.2.3 updateLocation user error unknownSubscriber");
    }

    @Test
    void disabledSubscriberIsRejectedAsUnknown() {
        repo.setEnabled(IMSI, false);
        assertEquals(HlrLocationService.ERR_UNKNOWN_SUBSCRIBER, hlr.update(cs("0010100004")).mapError());
    }

    @Test
    void roamingNotAllowedIsRejected() {
        repo.setHlrSubscription(IMSI, "telephony", "telephony", false);
        assertEquals(HlrLocationService.ERR_ROAMING_NOT_ALLOWED, hlr.update(cs("0010100004")).mapError(),
                "TS 29.002 §8.1.2.3 updateLocation user error roamingNotAllowed");
        assertEquals(HlrLocationService.ERR_ROAMING_NOT_ALLOWED, hlr.update(ps("0010100006")).mapError(),
                "TS 29.002 §8.1.7.3 updateGprsLocation user error roamingNotAllowed");
    }

    @Test
    void csUpdateStoresVlrAndMscSeparateFromTheServingMme() {
        repo.setServingMme(IMSI, "mme.epc.lab");
        UpdatePlan plan = hlr.update(cs("0010100004"));
        assertFalse(plan.failed());
        assertTrue(plan.cancels().isEmpty(), "no previous VLR");
        assertEquals(1, plan.isdSegments().size());
        assertEquals("1234567890", plan.isdSegments().get(0).msisdn());
        assertEquals(List.of("telephony"), plan.isdSegments().get(0).teleservices());
        assertEquals(List.of("telephony"), plan.isdSegments().get(0).bearerServices());

        hlr.commit(cs("0010100004"));
        HlrRepository.Location loc = repo.location(IMSI);
        assertEquals("0010100004", loc.vlrNumber());
        assertEquals("0010100003", loc.mscNumber());
        assertEquals(null, loc.sgsnNumber());
        assertEquals("mme.epc.lab", repo.find(IMSI).orElseThrow().servingMmeHost(),
                "the MAP VLR location never overwrites the S6a serving MME");
    }

    @Test
    void newVlrCancelsThePreviousOneWithUpdateProcedure() {
        hlr.commit(cs("0010100004"));
        UpdatePlan plan = hlr.update(cs("0010100007"));
        assertEquals(List.of(new HlrLocationService.Cancel("0010100004", Domain.CS)), plan.cancels(),
                "TS 29.002 §19.1.2: the HLR cancels the previous VLR");
        assertTrue(hlr.update(cs("0010100004")).cancels().isEmpty(), "same VLR: no CancelLocation");
    }

    @Test
    void psUpdateBuildsGprsPdpContextsAndNetworkAccessMode() {
        repo.upsertApnProfile(IMSI, new ApnConfig("internet", PdnType.IPV4, QosProfile.pilotDefault(),
                false, null), 0x0800, true);
        repo.setApnMapEncodings(IMSI, "internet", "21", "0B921F");
        UpdatePlan plan = hlr.update(ps("0010100006"));
        assertFalse(plan.failed());
        HlrSubscriberData data = plan.isdSegments().get(0);
        assertEquals(1, data.gprsContexts().size());
        HlrSubscriberData.PdpContext pdp = data.gprsContexts().get(0);
        assertEquals(1, pdp.contextId());
        assertEquals("internet", pdp.apn());
        assertEquals("21", pdp.pdpTypeHex());
        assertEquals("0B921F", pdp.qosSubscribedHex());
        assertEquals(0x0800, pdp.chargingCharacteristics());
        assertEquals(HlrSubscriberData.NETWORK_ACCESS_MODE_ONLY_PACKET, data.networkAccessMode(),
                "TS 29.002 §8.8.1.3: network access mode is sent to the SGSN");
        assertEquals(0x0800, data.chargingCharacteristics());
    }

    @Test
    void apnWithoutMapEncodingsIsLeftOut() {
        repo.upsertApnProfile(IMSI, new ApnConfig("internet", PdnType.IPV4, QosProfile.pilotDefault(),
                false, null), 0x0800, true);
        repo.setApnMapEncodings(IMSI, "internet", "21", null);
        UpdatePlan plan = hlr.update(ps("0010100006"));
        assertTrue(plan.isdSegments().get(0).gprsContexts().isEmpty(),
                "no guessed TS 24.008 QoS: the APN is not sent");
    }

    @Test
    void isdIsSegmentedWhenItDoesNotFit() {
        for (int i = 1; i <= 9; i++) {
            repo.upsertApnProfile(IMSI, new ApnConfig("apn" + i, PdnType.IPV4, QosProfile.pilotDefault(),
                    false, null), 0, i == 1);
            repo.setApnMapEncodings(IMSI, "apn" + i, "21", "0B921F");
        }
        UpdatePlan plan = hlr.update(ps("0010100006"));
        assertEquals(2, plan.isdSegments().size(),
                "9 PDP contexts with 8 per ISD = 2 invokes (TS 29.002 Annex C.3.1)");
        assertEquals(HlrLocationService.MAX_ITEMS_PER_ISD, plan.isdSegments().get(0).gprsContexts().size());
        assertEquals(1, plan.isdSegments().get(1).gprsContexts().size());
        assertEquals(HlrSubscriberData.NETWORK_ACCESS_MODE_ONLY_PACKET,
                plan.isdSegments().get(0).networkAccessMode());
        assertEquals(null, plan.isdSegments().get(1).networkAccessMode(),
                "TS 29.002 §8.8.1: network access mode only in the first segment");
    }

    @Test
    void skipSubscriberDataUpdateSendsNoIsd() {
        UpdatePlan plan = hlr.update(new UpdateRequest(Domain.CS, IMSI, "0010100004", "0010100003",
                null, null, true, 3));
        assertFalse(plan.failed());
        assertTrue(plan.isdSegments().isEmpty(), "TS 29.002 §8.1.2.3 skipSubscriberDataUpdate");
    }

    @Test
    void purgeFreezesTmsiOnlyForTheStoredVlr() {
        hlr.commit(cs("0010100004"));
        PurgePlan match = hlr.purge(IMSI, "0010100004", null);
        assertFalse(match.failed());
        assertTrue(match.freezeTmsi(), "TS 29.002 §8.1.6.3: Freeze TMSI if the VLR number matches");
        assertFalse(match.freezePTmsi());
        assertTrue(repo.find(IMSI).orElseThrow().purged());

        PurgePlan other = hlr.purge(IMSI, "0010100009", null);
        assertTrue(other.freezeTmsi() == false, "another VLR number: no Freeze TMSI");
    }

    @Test
    void purgeFreezesPTmsiOnlyForTheStoredSgsn() {
        hlr.commit(ps("0010100006"));
        PurgePlan match = hlr.purge(IMSI, null, "0010100006");
        assertFalse(match.failed());
        assertFalse(match.freezeTmsi());
        assertTrue(match.freezePTmsi(), "TS 29.002 §8.1.6.3: Freeze P-TMSI if the SGSN number matches");
    }

    @Test
    void purgeErrors() {
        assertEquals(HlrLocationService.ERR_UNKNOWN_SUBSCRIBER, hlr.purge(UNKNOWN, "0010100004", null).mapError());
        assertEquals(HlrLocationService.ERR_UNEXPECTED_DATA_VALUE, hlr.purge(IMSI, null, null).mapError(),
                "TS 29.002 §8.1.6.3: VLR number or SGSN number is conditional on the sender");
    }

    @Test
    void pushCancelLocationWithoutSenderIsNotSentWithReason() {
        hlr.commit(cs("0010100004"));
        PushResult r = hlr.pushCancelLocation(IMSI, CancelType.SUBSCRIPTION_WITHDRAW, 3, null);
        assertFalse(r.sent());
        assertEquals("no MAP sender", r.reason());
    }

    @Test
    void pushCancelLocationWithoutStoredPeerIsNotSentWithReason() {
        PushResult r = hlr.pushCancelLocation(IMSI, CancelType.SUBSCRIPTION_WITHDRAW, 3,
                (imsi, peer, domain, type, version) -> PushResult.sent("sent"));
        assertFalse(r.sent());
        assertEquals("no stored VLR or SGSN", r.reason());
    }

    @Test
    void pushCancelLocationSendsToStoredVlrAndSgsn() {
        hlr.commit(cs("0010100004"));
        hlr.commit(new UpdateRequest(Domain.PS, IMSI, "0010100004", "0010100003",
                "0010100006", "C0010100", false, 3));
        List<String> calls = new ArrayList<>();
        PushResult r = hlr.pushCancelLocation(IMSI, CancelType.SUBSCRIPTION_WITHDRAW, 3,
                (imsi, peer, domain, type, version) -> {
                    calls.add(domain + ":" + peer + ":" + type + ":v" + version);
                    return PushResult.sent("sent");
                });
        assertTrue(r.sent());
        assertEquals(List.of("CS:0010100004:SUBSCRIPTION_WITHDRAW:v3",
                "PS:0010100006:SUBSCRIPTION_WITHDRAW:v3"), calls,
                "TS 29.002 §8.1.3: CancelLocation to the stored VLR and SGSN");
    }

    @Test
    void pushCancelLocationReportsSenderFailure() {
        hlr.commit(cs("0010100004"));
        PushResult r = hlr.pushCancelLocation(IMSI, CancelType.INITIAL_ATTACH_PROCEDURE, 2,
                (imsi, peer, domain, type, version) -> PushResult.notSent("link down"));
        assertFalse(r.sent());
        assertTrue(r.reason().contains("link down"), r.reason());
    }

    @Test
    void unknownSubscriberIsNotCancelled() {
        PushResult r = hlr.pushCancelLocation(UNKNOWN, CancelType.SUBSCRIPTION_WITHDRAW, 3,
                (imsi, peer, domain, type, version) -> PushResult.sent("sent"));
        assertFalse(r.sent());
        assertEquals("unknown subscriber", r.reason());
    }
}
