package et.elisa.bootstrap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

/**
 * The start gate must follow the peer, not a listening socket: a node with an
 * unready required peer is not ready, and it becomes ready only when every
 * required probe turns true (docs/agents/p1-cold-start.md).
 */
class PeerReadinessTest {

    @Test
    void nothingRequiredIsReady() {
        PeerReadiness r = new PeerReadiness();
        assertTrue(r.ready());
        assertNull(r.waitingOn());
    }

    @Test
    void aNotReadyPeerBlocksReadinessAndIsNamed() {
        PeerReadiness r = new PeerReadiness();
        r.require("cx", () -> false);
        assertFalse(r.ready());
        assertEquals("cx", r.waitingOn());
    }

    @Test
    void readinessFollowsThePeerToReady() {
        AtomicBoolean cea = new AtomicBoolean(false);
        PeerReadiness r = new PeerReadiness();
        r.require("cx", cea::get);
        assertFalse(r.ready(), "TCP connected is not CER/CEA");
        cea.set(true);
        assertTrue(r.ready());
    }

    @Test
    void everyRequiredPeerMustBeReady() {
        AtomicBoolean gx = new AtomicBoolean(true);
        PeerReadiness r = new PeerReadiness();
        r.require("s6a", () -> true);
        r.require("gx", gx::get);
        assertTrue(r.ready());
        gx.set(false);
        assertFalse(r.ready());
        assertEquals("gx", r.waitingOn());
        assertEquals(List.of("s6a", "gx"), r.requiredLinks());
    }

    @Test
    void aProbeThatThrowsCountsAsNotReady() {
        PeerReadiness r = new PeerReadiness();
        r.require("cx", () -> {
            throw new IllegalStateException("RA not active");
        });
        assertFalse(r.ready());
        assertEquals("cx", r.waitingOn());
    }

    @Test
    void aRequirementNeedsANameAndASupplier() {
        PeerReadiness r = new PeerReadiness();
        assertThrows(IllegalArgumentException.class, () -> r.require("", () -> true));
        assertThrows(IllegalArgumentException.class, () -> r.require("cx", null));
    }
}
