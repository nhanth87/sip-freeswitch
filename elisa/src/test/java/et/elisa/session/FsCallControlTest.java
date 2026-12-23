package et.elisa.session;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import et.elisa.cluster.DialogCheckpointStore;
import et.elisa.ims.scscf.AsDialogRecord;
import et.elisa.ims.scscf.AsDialogRegistry;
import et.elisa.persist.SfDialplanRule;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * TS 24.229 §5.7.5.2.1: the core, not FreeSWITCH, decides what a parked channel does.
 * Command strings are asserted exactly; every value from a SIP message is validated.
 */
class FsCallControlTest {

    private static final String UUID = "8f2a1c4e-6b7d-4e2f-9a10-3c5d7e9f1b2d";
    private static final String TOKEN = "0123456789abcdef0123456789abcdef";
    private static final String ROUTE = "sip:" + TOKEN + "@scscf.ims.lab:5060";
    private static final String IDENTITY = "sip:alice@ims.lab";

    private static AsDialogRegistry registry() {
        return new AsDialogRegistry(new DialogCheckpointStore().memoryBackend(), 300,
                System::currentTimeMillis);
    }

    private static AsDialogRecord record(String savedRequestUri) {
        return record(savedRequestUri, IDENTITY, ROUTE);
    }

    private static AsDialogRecord record(String savedRequestUri, String callerIdentity,
                                         String scscfRouteUri) {
        return new AsDialogRecord(TOKEN, "call-1", savedRequestUri, "sip:alice@ims.lab",
                callerIdentity, "icid-1", scscfRouteUri, System.currentTimeMillis());
    }

    /** The exact single inline transfer for a user call back through the S-CSCF. */
    private static String userCallTransfer(String bridgeTarget) {
        return "uuid_transfer " + UUID
                + " set:hangup_after_bridge=true"
                + ",set:bridge_early_media=true"
                + ",set:sip_h_P-Asserted-Identity=" + IDENTITY
                + ",bridge:{sip_invite_route_uri=<" + ROUTE + ";lr>}"
                + bridgeTarget
                + ",hangup inline";
    }

    @Test
    void mrfNumberIsOneInlineTransferThatAnswersAndPlaysTheTone() {
        FsCallControl c = new FsCallControl(registry(), List::of);
        FsCallControl.Plan plan = c.plan(UUID, null, "1000", Map.of());
        // One inline transfer, not uuid_answer + uuid_broadcast as two background
        // jobs whose order is not guaranteed.
        assertEquals(List.of(
                "uuid_transfer " + UUID + " m:^:answer^playback:" + FsCallControl.MRF_TONE + " inline"),
                plan.commands());
        assertNull(plan.error());
    }

    @Test
    void userCallIsOneInlineTransferBackThroughTheScscf() {
        AsDialogRegistry reg = registry();
        reg.put(record("sip:bob@ims.lab"));
        FsCallControl c = new FsCallControl(reg, List::of);

        FsCallControl.Plan plan = c.plan(UUID, "call-1", "bob", Map.of());

        assertEquals(List.of(userCallTransfer("sofia/external/sip:bob@ims.lab")),
                plan.commands());
        assertNull(plan.error());
    }

    @Test
    void looseRouteKeepsAnExistingLrParameter() {
        assertEquals(ROUTE + ";lr", FsCallControl.looseRoute(ROUTE));
        assertEquals(ROUTE + ";transport=tcp;lr",
                FsCallControl.looseRoute(ROUTE + ";transport=tcp;lr"));
        assertEquals(ROUTE + ";transport=tcp;lr",
                FsCallControl.looseRoute(ROUTE + ";transport=tcp"));
        assertNull(FsCallControl.looseRoute(null));
    }

    @Test
    void adminRuleSofiaTargetGetsTheSameBracePrefix() {
        AsDialogRegistry reg = registry();
        reg.put(record("sip:bob@ims.lab"));
        SfDialplanRule rule = new SfDialplanRule();
        rule.name = "to-gateway";
        rule.destination = "^bob$";
        rule.action = "bridge:sofia/gateway/gw1/1000";
        rule.priority = 10;
        rule.enabled = true;
        FsCallControl c = new FsCallControl(reg, () -> List.of(rule));

        FsCallControl.Plan plan = c.plan(UUID, "call-1", "bob", Map.of());

        assertEquals(List.of(userCallTransfer("sofia/gateway/gw1/1000")), plan.commands());
    }

    @Test
    void adminRuleNonSofiaTargetIsNotPrefixed() {
        AsDialogRegistry reg = registry();
        reg.put(record("sip:bob@ims.lab"));
        SfDialplanRule rule = new SfDialplanRule();
        rule.name = "to-user";
        rule.destination = "^bob$";
        rule.action = "bridge:user/1000";
        rule.priority = 10;
        rule.enabled = true;
        FsCallControl c = new FsCallControl(reg, () -> List.of(rule));

        FsCallControl.Plan plan = c.plan(UUID, "call-1", "bob", Map.of());

        assertEquals(List.of("uuid_transfer " + UUID
                + " set:hangup_after_bridge=true"
                + ",set:bridge_early_media=true"
                + ",bridge:user/1000"
                + ",hangup inline"), plan.commands());
    }

    @Test
    void nothingKnownKillsTheChannel() {
        FsCallControl c = new FsCallControl(registry(), List::of);
        FsCallControl.Plan plan = c.plan(UUID, "unknown-call", "bob", Map.of());
        assertEquals(List.of("uuid_kill " + UUID + " NO_ROUTE_DESTINATION"), plan.commands());
        assertTrue(plan.error() != null);
    }

    @Test
    void injectionInTheSavedRequestUriEndsTheCall() {
        for (String saved : List.of(
                "sip:bob@ims.lab, uuid_kill " + UUID,
                "sip:bob@ims.lab uuid_transfer",
                "sip:bob@ims.lab\noriginate",
                "sip:bob@ims.lab\"",
                "sip:bob@ims.lab${foo}",
                "sip:bob@ims.lab{x}",
                "sip:bob@ims.lab}<x")) {
            AsDialogRegistry reg = registry();
            reg.put(record(saved));
            FsCallControl c = new FsCallControl(reg, List::of);

            FsCallControl.Plan plan = c.plan(UUID, "call-1", "bob", Map.of());

            assertEquals(List.of("uuid_kill " + UUID + " CALL_REJECTED"), plan.commands(), saved);
            assertTrue(plan.error() != null, saved);
        }
    }

    @Test
    void injectionInTheRouteUriEndsTheCall() {
        for (String route : List.of(
                ROUTE + ", uuid_kill " + UUID,
                ROUTE + " uuid_transfer",
                ROUTE + "\noriginate",
                ROUTE + "\"",
                ROUTE + "${foo}",
                ROUTE + "{bar}",
                ROUTE + "}<x")) {
            AsDialogRegistry reg = registry();
            reg.put(record("sip:bob@ims.lab", IDENTITY, route));
            FsCallControl c = new FsCallControl(reg, List::of);

            FsCallControl.Plan plan = c.plan(UUID, "call-1", "bob", Map.of());

            assertEquals(List.of("uuid_kill " + UUID + " CALL_REJECTED"), plan.commands(), route);
            assertTrue(plan.error() != null, route);
        }
    }

    @Test
    void injectionInTheCallerIdentityEndsTheCall() {
        for (String identity : List.of(
                "sip:alice@ims.lab, uuid_kill " + UUID,
                "sip:alice@ims.lab uuid_transfer",
                "sip:alice@ims.lab\noriginate",
                "sip:alice@ims.lab\"",
                "sip:alice@ims.lab${foo}",
                "sip:alice@ims.lab{bar}",
                "sip:alice@ims.lab}")) {
            AsDialogRegistry reg = registry();
            reg.put(record("sip:bob@ims.lab", identity, ROUTE));
            FsCallControl c = new FsCallControl(reg, List::of);

            FsCallControl.Plan plan = c.plan(UUID, "call-1", "bob", Map.of());

            assertEquals(List.of("uuid_kill " + UUID + " CALL_REJECTED"), plan.commands(), identity);
            assertTrue(plan.error() != null, identity);
        }
    }

    @Test
    void nameAddrCallerIdentityIsReducedToItsUri() {
        AsDialogRegistry reg = registry();
        reg.put(record("sip:bob@ims.lab", "\"Alice\" <sip:alice@ims.lab>", ROUTE));
        FsCallControl c = new FsCallControl(reg, List::of);

        FsCallControl.Plan plan = c.plan(UUID, "call-1", "bob", Map.of());

        // The display name is dropped; only the addr-spec inside the angle brackets is
        // carried as the P-Asserted-Identity (TS 24.229 §5.7.5.2.1 step 5).
        assertEquals(List.of(userCallTransfer("sofia/external/sip:bob@ims.lab")),
                plan.commands());
    }

    @Test
    void callerIdentityUriReducesToTheUri() {
        assertEquals("sip:alice@ims.lab", FsCallControl.callerIdentityUri("\"Alice\" <sip:alice@ims.lab>"));
        assertEquals("sip:alice@ims.lab", FsCallControl.callerIdentityUri("<sip:alice@ims.lab>"));
        assertEquals("sip:alice@ims.lab", FsCallControl.callerIdentityUri("sip:alice@ims.lab"));
        assertNull(FsCallControl.callerIdentityUri(null));
        assertNull(FsCallControl.callerIdentityUri("   "));
        assertNull(FsCallControl.callerIdentityUri("<>"));
        assertNull(FsCallControl.callerIdentityUri("<sip:alice@ims.lab"));
    }

    @Test
    void sofiaDialStringDetection() {
        assertTrue(FsCallControl.isSofiaDialString("sofia/external/sip:bob@ims.lab"));
        assertTrue(FsCallControl.isSofiaDialString("sofia/gateway/gw1/1000"));
        assertFalse(FsCallControl.isSofiaDialString("user/1000"));
        assertFalse(FsCallControl.isSofiaDialString(null));
    }

    @Test
    void invalidChannelUuidRunsNothing() {
        FsCallControl c = new FsCallControl(registry(), List::of);
        FsCallControl.Plan plan = c.plan("not-a-uuid; uuid_kill x", "call-1", "bob", Map.of());
        assertTrue(plan.commands().isEmpty());
        assertNull(plan.uuid());
        assertTrue(plan.error() != null);
    }

    @Test
    void requestIdCarriesTheChannelAndIsParsedBack() {
        String id = FsCallControl.requestId(UUID, 7);
        assertEquals(UUID, FsCallControl.channelOfRequest(id));
        assertNull(FsCallControl.channelOfRequest("other.1"));
        assertNull(FsCallControl.channelOfRequest("w8.not-a-uuid.1"));
    }

    @Test
    void uriAllowlist() {
        assertTrue(FsCallControl.isSafeUri("sip:bob@ims.lab"));
        assertTrue(FsCallControl.isSafeUri("sip:+2519@ims.lab:5060;user=phone"));
        assertTrue(FsCallControl.isSafeUri("tel:+251900000001"));
        assertTrue(FsCallControl.isSafeUri("sofia/gateway/gw1/1000"));
        for (String bad : List.of("", "sip:b b@x", "sip:b,b@x", "sip:b\"@x", "sip:b{@x",
                "sip:b$@x", "sip:b\n@x", "sip:b\r@x", "sip:b\t@x")) {
            assertFalse(FsCallControl.isSafeUri(bad), bad);
        }
    }

    @Test
    void hangupRemovesTheRecord() {
        AsDialogRegistry reg = registry();
        reg.put(record("sip:bob@ims.lab"));
        new FsCallControl(reg, List::of).onHangup("call-1");
        assertTrue(reg.byToken(TOKEN).isEmpty());
    }
}
