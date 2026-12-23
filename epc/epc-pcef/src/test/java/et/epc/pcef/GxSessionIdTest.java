package et.epc.pcef;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** Gx Session-Id shape (RFC 6733 §8.8) derived from the 3GPP-Charging-Id. */
class GxSessionIdTest {

    @Test
    void roundTripsTheChargingId() {
        String sid = GxSessionId.of("pgwc.epc.lab", 0x2aL);
        assertEquals("pgwc.epc.lab;gx;2a", sid);
        assertEquals(0x2aL, GxSessionId.chargingId(sid).orElseThrow());
    }

    @Test
    void foreignOrMalformedSessionIdsHaveNoChargingId() {
        assertTrue(GxSessionId.chargingId("sess-1").isEmpty());
        assertTrue(GxSessionId.chargingId("pgwc.epc.lab;gx;zz").isEmpty());
        assertTrue(GxSessionId.chargingId(null).isEmpty());
    }
}
