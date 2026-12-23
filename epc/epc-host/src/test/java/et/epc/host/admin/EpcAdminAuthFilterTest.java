package et.epc.host.admin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** Auth decision table for the /epc/** surface (TASK W6 item 1). */
class EpcAdminAuthFilterTest {

    private static final String KEY = "s3cret-admin-key";

    @Test
    void statusIsAlwaysOpen() {
        assertEquals(EpcAdminAuthFilter.Decision.OPEN,
                EpcAdminAuthFilter.decide("epc/status", KEY, null));
        assertEquals(EpcAdminAuthFilter.Decision.OPEN,
                EpcAdminAuthFilter.decide("/epc/status", null, null));
        assertEquals(EpcAdminAuthFilter.Decision.OPEN,
                EpcAdminAuthFilter.decide("epc/status/", null, null));
    }

    @Test
    void unknownPathsAreClosed() {
        for (String p : new String[] {"epc;x/config", "epc;x=1/admin/subscribers", "EPC/config", "", "other"}) {
            assertEquals(EpcAdminAuthFilter.Decision.UNAUTHORIZED, EpcAdminAuthFilter.decide(p, KEY, null), p);
        }
    }

    @Test
    void everyOtherEpcPathNeedsTheKey() {
        for (String p : new String[] {"epc", "epc/", "epc/config", "epc/config/epc.up.urr.mode",
                "epc/pcrf/rules/internet/r1", "epc/admin/subscribers",
                "epc/admin/audit", "epc/admin/subscribers/001010000000001",
                "epc/admin/sessions", "epc/admin/sessions/disconnect"}) {
            assertEquals(EpcAdminAuthFilter.Decision.UNAUTHORIZED,
                    EpcAdminAuthFilter.decide(p, KEY, null), p);
            assertEquals(EpcAdminAuthFilter.Decision.UNAUTHORIZED,
                    EpcAdminAuthFilter.decide(p, KEY, "wrong"), p);
            assertEquals(EpcAdminAuthFilter.Decision.AUTHORIZED,
                    EpcAdminAuthFilter.decide(p, KEY, KEY), p);
        }
    }

    @Test
    void noConfiguredKeyFailsClosedWith503Semantics() {
        assertEquals(EpcAdminAuthFilter.Decision.NOT_CONFIGURED,
                EpcAdminAuthFilter.decide("epc/config", null, KEY));
        assertEquals(EpcAdminAuthFilter.Decision.NOT_CONFIGURED,
                EpcAdminAuthFilter.decide("epc/config", "  ", KEY));
        // Never open, even with a provided key.
        assertFalse(EpcAdminAuthFilter.decide("epc/config", "", "anything")
                == EpcAdminAuthFilter.Decision.AUTHORIZED);
    }

    @Test
    void constantTimeCompareAcceptsOnlyTheExactKey() {
        assertTrue(EpcAdminAuthFilter.constantTimeEquals(KEY, KEY));
        assertFalse(EpcAdminAuthFilter.constantTimeEquals(KEY, KEY + "x"));
        assertFalse(EpcAdminAuthFilter.constantTimeEquals(KEY, "x" + KEY));
        assertFalse(EpcAdminAuthFilter.constantTimeEquals("short", KEY));
        assertFalse(EpcAdminAuthFilter.constantTimeEquals(null, KEY));
        assertFalse(EpcAdminAuthFilter.constantTimeEquals(KEY, null));
    }

    @Test
    void pathHelpersNormalizeLeadingSlash() {
        assertEquals("epc/status", EpcAdminAuthFilter.normalize("///epc/status"));
    }
}
