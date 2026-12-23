package et.epc.host;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

/**
 * The start gate must follow the Diameter peer, not a listening socket: a node
 * with an unready peer is not ready, and it becomes ready only when every
 * required probe turns true (docs/agents/p1-cold-start.md).
 */
class ReadinessGateTest {

    @Test
    void nothingRequiredIsReady() {
        ReadinessGate g = new ReadinessGate();
        assertTrue(g.ready());
        assertNull(g.waitingOn());
    }

    @Test
    void aNotReadyPeerBlocksReadinessAndIsNamed() {
        ReadinessGate g = new ReadinessGate();
        g.require("diameter", () -> false);
        assertFalse(g.ready());
        assertEquals("diameter", g.waitingOn());
    }

    @Test
    void readinessFollowsThePeerToReady() {
        AtomicBoolean cea = new AtomicBoolean(false);
        ReadinessGate g = new ReadinessGate();
        g.require("diameter", cea::get);
        assertFalse(g.ready(), "TCP connected is not CER/CEA");
        cea.set(true);
        assertTrue(g.ready());
    }

    @Test
    void everyRequiredPeerMustBeReady() {
        AtomicBoolean gx = new AtomicBoolean(true);
        ReadinessGate g = new ReadinessGate();
        g.require("s6a", () -> true);
        g.require("gx", gx::get);
        assertTrue(g.ready());
        gx.set(false);
        assertFalse(g.ready());
        assertEquals("gx", g.waitingOn());
        assertEquals(List.of("s6a", "gx"), g.requiredLinks());
    }

    @Test
    void aProbeThatThrowsCountsAsNotReady() {
        ReadinessGate g = new ReadinessGate();
        g.require("diameter", () -> {
            throw new IllegalStateException("RA not active");
        });
        assertFalse(g.ready());
        assertEquals("diameter", g.waitingOn());
    }

    @Test
    void aRequirementNeedsANameAndASupplier() {
        ReadinessGate g = new ReadinessGate();
        assertThrows(IllegalArgumentException.class, () -> g.require("", () -> true));
        assertThrows(IllegalArgumentException.class, () -> g.require("diameter", null));
    }
}
