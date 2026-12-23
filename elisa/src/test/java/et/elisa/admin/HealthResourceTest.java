package et.elisa.admin;

import static org.junit.jupiter.api.Assertions.assertEquals;

import et.elisa.bootstrap.PeerReadiness;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Test;

/**
 * /q/health stays the liveness answer; /q/health/ready is 503 while a required
 * Diameter peer has no CER/CEA (docs/agents/p1-cold-start.md).
 */
class HealthResourceTest {

    @Test
    void livenessStaysUpWhileThePeerIsCold() {
        PeerReadiness r = new PeerReadiness();
        r.require("cx", () -> false);
        HealthResource h = new HealthResource(r);
        assertEquals(200, h.health().getStatus());
        assertEquals(503, h.ready().getStatus());
    }

    @Test
    @SuppressWarnings("unchecked")
    void livenessIsLabelledAndPointsAtReadiness() {
        // S15: /q/health must not read as a readiness claim.
        java.util.Map<String, Object> body =
                (java.util.Map<String, Object>) new HealthResource(new PeerReadiness()).health().getEntity();
        assertEquals("liveness", body.get("check"));
        assertEquals("/q/health/ready", body.get("readiness"));
    }

    @Test
    void readinessIsUpWhenEveryPeerIsReady() {
        PeerReadiness r = new PeerReadiness();
        r.require("cx", () -> true);
        Response ready = new HealthResource(r).ready();
        assertEquals(200, ready.getStatus());
    }

    @Test
    void aNodeWithoutAConfiguredPeerIsReady() {
        assertEquals(200, new HealthResource(new PeerReadiness()).ready().getStatus());
    }

    @Test
    void theRefusalNamesTheWaitingPeer() {
        PeerReadiness r = new PeerReadiness();
        r.require("gx", () -> false);
        @SuppressWarnings("unchecked")
        java.util.Map<String, Object> body = (java.util.Map<String, Object>) new HealthResource(r).ready().getEntity();
        assertEquals("DOWN", body.get("status"));
        assertEquals("gx", body.get("waiting"));
    }
}
