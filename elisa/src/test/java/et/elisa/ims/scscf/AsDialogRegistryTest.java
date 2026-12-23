package et.elisa.ims.scscf;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import et.elisa.cluster.DialogCheckpointStore;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/** TS 24.229 §5.4.3.4: the ODi record is token-keyed, Call-ID indexed, with a lifetime. */
class AsDialogRegistryTest {

    private static AsDialogRegistry registry(AtomicLong clock, long ttl) {
        return new AsDialogRegistry(new DialogCheckpointStore().memoryBackend(), ttl, clock::get);
    }

    private static AsDialogRecord record(String token, String callId) {
        return new AsDialogRecord(token, callId, "sip:bob@ims.lab", "sip:alice@ims.lab",
                "sip:alice@ims.lab", "icid-1", "sip:" + token + "@scscf.ims.lab:5060",
                System.currentTimeMillis());
    }

    @Test
    void tokenIs128BitsHexAndUnique() {
        AsDialogRegistry r = registry(new AtomicLong(), 300);
        String a = r.newToken();
        String b = r.newToken();
        assertEquals(32, a.length());
        assertTrue(AsDialogRegistry.isToken(a));
        assertFalse(AsDialogRegistry.isToken("short"));
        assertFalse(AsDialogRegistry.isToken("0123456789ABCDEF0123456789ABCDEF"));
        assertNotEquals(a, b);
    }

    @Test
    void recordIsReachableByTokenAndByCallId() {
        AsDialogRegistry r = registry(new AtomicLong(1_000), 300);
        String token = r.newToken();
        r.put(record(token, "call-1"));

        AsDialogRecord byToken = r.byToken(token).orElseThrow();
        assertEquals("call-1", byToken.firstLegCallId());
        assertEquals("sip:bob@ims.lab", byToken.savedRequestUri());
        assertEquals("sip:alice@ims.lab", byToken.servedUser());
        assertEquals("sip:alice@ims.lab", byToken.callerIdentity());
        assertEquals("icid-1", byToken.icid());
        assertEquals("sip:" + token + "@scscf.ims.lab:5060", byToken.scscfRouteUri());
        assertEquals("call-1", r.byCallId("call-1").orElseThrow().firstLegCallId());
    }

    @Test
    void recordExpiresAfterItsLifetime() {
        AtomicLong clock = new AtomicLong(1_000);
        AsDialogRegistry r = registry(clock, 5);
        String token = r.newToken();
        r.put(new AsDialogRecord(token, "call-2", "sip:bob@ims.lab", "sip:alice@ims.lab",
                "sip:alice@ims.lab", "icid-1", "sip:" + token + "@scscf.ims.lab:5060", clock.get()));
        assertTrue(r.byToken(token).isPresent());

        clock.addAndGet(6_000);
        assertTrue(r.byToken(token).isEmpty());
        assertTrue(r.byCallId("call-2").isEmpty(), "both keys go on expiry");
    }

    @Test
    void removeAtCallEnd() {
        AsDialogRegistry r = registry(new AtomicLong(), 300);
        String token = r.newToken();
        r.put(record(token, "call-3"));
        r.removeByCallId("call-3");
        assertTrue(r.byToken(token).isEmpty());
        assertTrue(r.byCallId("call-3").isEmpty());
    }

    /** DIST_SYNC: the ESL side may run on another S-CSCF node than the SIP side. */
    @Test
    void recordWrittenOnOneNodeIsVisibleOnAnother() {
        java.util.concurrent.ConcurrentMap<String, et.elisa.cluster.DialogCheckpoint> shared =
                new java.util.concurrent.ConcurrentHashMap<>();
        AsDialogRegistry node1 = new AsDialogRegistry(
                new DialogCheckpointStore().shareMemory(shared), 300, System::currentTimeMillis);
        AsDialogRegistry node2 = new AsDialogRegistry(
                new DialogCheckpointStore().shareMemory(shared), 300, System::currentTimeMillis);

        String token = node1.newToken();
        node1.put(record(token, "call-nn"));

        assertEquals("call-nn", node2.byToken(token).orElseThrow().firstLegCallId());
        assertEquals(token, node2.byCallId("call-nn").orElseThrow().token());

        node2.removeByCallId("call-nn");
        assertTrue(node1.byToken(token).isEmpty(), "call end removes both keys on the shared store");
    }

    @Test
    void ownRouteParsing() {
        String own = "sip:scscf.ims.lab:5060";
        assertTrue(AsDialogRegistry.isOwnRoute("<sip:0123456789abcdef0123456789abcdef@scscf.ims.lab:5060;lr>", own));
        assertFalse(AsDialogRegistry.isOwnRoute("<sip:as@127.0.0.1:5062;lr>", own));
        assertFalse(AsDialogRegistry.isOwnRoute(null, own));
        assertEquals("0123456789abcdef0123456789abcdef",
                AsDialogRegistry.userOf("<sip:0123456789abcdef0123456789abcdef@scscf.ims.lab:5060;lr>"));
        assertEquals("sip:0123456789abcdef0123456789abcdef@scscf.ims.lab:5060",
                AsDialogRegistry.withUserPart(own, "0123456789abcdef0123456789abcdef"));
        assertEquals(List.of("b"), AsDialogRegistry.dropTopRoute(List.of("a", "b")));
    }
}
