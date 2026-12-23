package et.epc.pcef;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import et.epc.api.Imsi;
import et.epc.api.QosProfile;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class PcefServiceGxPathTest {

    private static final Imsi IMSI = new Imsi("001010000000001");

    private static PccRule rule(String name) {
        return new PccRule(name, 5, 1, true, false,
                1_000_000_000L, 1_000_000_000L, 0L, 0L,
                7, "ims-sip", "permit out ip from any to any", true);
    }

    @Test
    void staticFallbackWhenPcrfNotLive() {
        PcefService pcef = new PcefService();
        PcrfClient spy = (imsi, apn, ueIpv4, chargingId, requestType) ->
                PolicyDecision.of(QosProfile.pilotDefault(), true, "from-client", List.of(rule("r")));
        pcef.setPcrfClient(spy);
        pcef.setPcrfLive(false);

        assertEquals("ims-qci5", pcef.authorize(IMSI, "ims").ruleName());
        assertEquals("static-default", pcef.authorize("internet").ruleName());
        assertEquals("static-default",
                pcef.beginGxSession(IMSI, "internet", "10.64.0.2", 7L, "INITIAL_REQUEST").ruleName());
    }

    @Test
    void gxPathDelegatesToInjectedClientWhenLive() {
        PcefService pcef = new PcefService();
        AtomicLong lastChargingId = new AtomicLong();
        PcrfClient client = (imsi, apn, ueIpv4, chargingId, requestType) -> {
            lastChargingId.set(chargingId);
            return PolicyDecision.of(QosProfile.pilotDefault(), true, "from-client", List.of(rule("r1")));
        };
        pcef.setPcrfClient(client);
        pcef.setPcrfLive(true);

        PolicyDecision d = pcef.beginGxSession(IMSI, "internet", "10.64.0.2", 77L, "INITIAL_REQUEST");
        assertEquals("from-client", d.ruleName());
        assertEquals(1, d.rules().size());
        assertEquals("r1", d.rules().get(0).name());
        assertEquals(77L, lastChargingId.get());

        assertSame(client, pcef.pcrfClient());
        assertTrue(pcef.pcrfLive());
    }

    @Test
    void authorizeImsiConsultsClientWhenLive() {
        PcefService pcef = new PcefService();
        pcef.setPcrfClient((imsi, apn, u, c, r) ->
                PolicyDecision.of(QosProfile.pilotDefault(), true, "live-" + apn, List.of()));
        pcef.setPcrfLive(true);
        assertEquals("live-ims", pcef.authorize(IMSI, "ims").ruleName());
    }

    @Test
    void policyDecisionCarriesInstalledRules() {
        List<PccRule> rules = List.of(rule("a"), rule("b"));
        PolicyDecision d = PolicyDecision.of(QosProfile.pilotDefault(), true, "n", rules);
        assertEquals(2, d.rules().size());
        assertEquals("a", d.rules().get(0).name());
        // 3-arg constructor keeps empty rule list.
        assertTrue(new PolicyDecision(QosProfile.pilotDefault(), true, "x").rules().isEmpty());
    }

    @Test
    void pcrfClientDefaultIsNull() {
        PcefService pcef = new PcefService();
        assertNull(pcef.pcrfClient());
        assertFalse(pcef.pcrfLive());
    }

    // ---- Gx IP-CAN session state (TS 29.212 §5.6) -------------------------

    @Test
    void gxSessionKeepsItsRequestNumberAndTriggerSubscription() {
        PcefService pcef = new PcefService();
        GxSession s = pcef.startGxSession("sid-1", IMSI, "internet", "10.64.0.2", 42L, 5);
        assertEquals(0, s.requestNumber());
        assertEquals(1, s.nextRequestNumber());
        assertEquals(2, s.nextRequestNumber());

        // §4.5.3: the PCRF sends the complete list; an absent list keeps the old set.
        s.subscribe(List.of(13L, 25L));
        s.subscribe(List.of());
        assertEquals(List.of(13L, 25L), s.eventTriggers());
        // §5.3.7: NO_EVENT_TRIGGERS (14) clears every provisioned trigger.
        s.subscribe(List.of(GxSession.NO_EVENT_TRIGGERS));
        assertTrue(s.eventTriggers().isEmpty());
        assertSame(s, pcef.gxSession("sid-1").orElseThrow());
        assertSame(s, pcef.gxSessionByChargingId(42L).orElseThrow());
    }

    @Test
    void gxPolicyAppliesRulesAndNotifiesTheListener() {
        PcefService pcef = new PcefService();
        GxSession s = pcef.startGxSession("sid-2", IMSI, "internet", null, 7L, 5);
        s.applyRules(List.of("old"), List.of());
        List<GxPolicy> seen = new ArrayList<>();
        pcef.addGxPolicyListener((session, policy) -> seen.add(policy));

        pcef.gxPolicy("sid-2", new GxPolicy(2001L, 2L, 1L, List.of(13L),
                List.of("voice"), List.of("old"), null, null));

        assertEquals(List.of("voice"), s.installedRules());
        assertEquals(List.of(13L), s.eventTriggers());
        assertEquals(1, seen.size());
        assertEquals(List.of("voice"), seen.get(0).installRuleNames());
    }

    @Test
    void gxPolicyFailureIsVisibleAndChangesNothing() {
        PcefService pcef = new PcefService();
        GxSession s = pcef.startGxSession("sid-3", IMSI, "internet", null, 9L, 5);
        s.applyRules(List.of("old"), List.of());

        pcef.gxPolicy("sid-3", new GxPolicy(5001L, 2L, 1L, List.of(13L),
                List.of("new"), List.of("old"), null, null));

        assertEquals(GxSession.State.FAILED, s.state());
        assertTrue(s.failure().contains("5001"), s.failure());
        assertEquals(List.of("old"), s.installedRules(), "a refused CCA is not a decision");
        assertTrue(s.eventTriggers().isEmpty());
    }

    @Test
    void gxPolicyForAnUnknownSessionIsEmptyAndEndForgetsTheSession() {
        PcefService pcef = new PcefService();
        assertTrue(pcef.gxPolicy("missing", GxPolicy.success(2L, 1L)).isEmpty());
        pcef.startGxSession("sid-4", IMSI, "internet", null, 11L, 5);
        assertEquals(1, pcef.gxSessionCount());
        pcef.endGxSession(11L);
        assertEquals(0, pcef.gxSessionCount());
        assertTrue(pcef.gxSession("sid-4").isEmpty());
    }
}