package et.elisa.ims.cx;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;
import org.junit.jupiter.api.Test;

/** TS 29.229 result handling: 3GPP outcomes arrive as Experimental-Result-Code. */
class CxCodecResultTest {

    @Test
    void uaaAcceptsFirstSubsequentAndUnregisteredService() {
        assertTrue(CxCodec.uaaSuccess(Map.of(CxCodec.RESULT_CODE, "2001")));
        assertTrue(CxCodec.uaaSuccess(Map.of(CxCodec.RESULT_CODE, "2002")));
        assertTrue(CxCodec.uaaSuccess(Map.of(CxCodec.RESULT_CODE, "2003")));
        assertFalse(CxCodec.uaaSuccess(Map.of(CxCodec.RESULT_CODE, "5001")), "ERROR_USER_UNKNOWN");
        assertFalse(CxCodec.uaaSuccess(Map.of()));
    }

    @Test
    void liaAcceptsSuccessAndUnregisteredService() {
        assertTrue(CxCodec.liaSuccess(Map.of(CxCodec.RESULT_CODE, "2001")));
        assertTrue(CxCodec.liaSuccess(Map.of(CxCodec.RESULT_CODE, "2003")));
        assertFalse(CxCodec.liaSuccess(Map.of(CxCodec.RESULT_CODE, "2002")));
        assertFalse(CxCodec.liaSuccess(Map.of(CxCodec.RESULT_CODE, "5001")));
    }

    @Test
    void scscfNameComparisonFollowsRfc3261UriRules() {
        assertTrue(CxCodec.sameSipUri("sip:a.ims.lab", "SIP:A.IMS.LAB"));
        assertTrue(CxCodec.sameSipUri("sip:a.ims.lab", "sip:a.ims.lab:5060"));
        assertTrue(CxCodec.sameSipUri("sip:a.ims.lab:5060;transport=UDP",
                "sip:a.ims.lab:5060;transport=udp"));
        assertTrue(CxCodec.sameSipUri("sips:a.ims.lab", "sips:a.ims.lab:5061"));
        assertFalse(CxCodec.sameSipUri("sip:a.ims.lab", "sip:b.ims.lab"));
        assertFalse(CxCodec.sameSipUri("sip:a.ims.lab:5070", "sip:a.ims.lab"));
        assertFalse(CxCodec.sameSipUri("sips:a.ims.lab", "sip:a.ims.lab"));
        assertFalse(CxCodec.sameSipUri("sip:Alice@a.ims.lab", "sip:alice@a.ims.lab"),
                "userinfo is case-sensitive in RFC 3261 §19.1.4");
    }

    @Test
    void identityNormalizationKeepsTheUserPartComparable() {
        assertEquals("alice@ims.lab", CxCodec.normalizeIdentity(" SIP:Alice@IMS.LAB "));
        assertEquals("alice", CxCodec.identityUserPart(CxCodec.normalizeIdentity("sip:alice@ims.lab")));
        assertEquals(null, CxCodec.normalizeIdentity("  "));
    }

    /** TS 29.229 §6.2/§6.4.2 lines 1167-1170, 2300-2301; RFC 6733 §7.1 lines 5239-5242. */
    @Test
    void resultCodeClassificationKeepsCxAndBaseCodesDistinct() {
        assertTrue(CxCodec.experimental(CxCodec.UAR, 2001));
        assertTrue(CxCodec.experimental(CxCodec.UAR, 2003));
        assertTrue(CxCodec.experimental(CxCodec.SAR, 2004));
        assertFalse(CxCodec.experimental(CxCodec.UAR, 2005), "TS 29.229 §6.2.1.5 is Void");
        assertTrue(CxCodec.experimental(CxCodec.MAR, 5002));
        assertTrue(CxCodec.experimental(CxCodec.PPR, 5009));
        assertTrue(CxCodec.experimental(CxCodec.PPR, 5011));
        // 5012 is defined in TS 29.229 §6.2.2.12, so §6.2 requires Experimental-Result.
        assertTrue(CxCodec.experimental(CxCodec.MAR, 5012),
                "TS 29.229 §6.2.2.12 is Cx-defined => Experimental-Result per §6.2");
        // 5010 is Void in TS 29.229 §6.2.2.10; RFC 6733 §7.1 defines it as a base result.
        assertFalse(CxCodec.experimental(CxCodec.MAR, 5010));
    }

    @Test
    void requestsGoOutAsTyped3gppAvps() {
        var lir = CxCodec.toWire(CxCodec.lirAvps("sip:1000@ims.lab"));
        var impu = lir.stream().filter(a -> a.code() == CxCodec.PUBLIC_IDENTITY).findFirst().orElseThrow();
        assertTrue(impu.vendorId() == 10_415L && impu.mandatory(), "Public-Identity: 3GPP vendor, M-bit");
        assertTrue(lir.stream().anyMatch(a -> a.code() == 260), "Vendor-Specific-Application-Id");
        assertTrue(lir.stream().anyMatch(a -> a.code() == 277), "Auth-Session-State");

        var mar = CxCodec.toWire(CxCodec.marAvps("a@ims.lab", "sip:a@ims.lab", "sip:scscf:5060"));
        var item = mar.stream().filter(a -> a.code() == CxCodec.SIP_AUTH_DATA_ITEM).findFirst().orElseThrow();
        assertTrue(item.children().stream().anyMatch(c -> c.code() == CxCodec.SIP_AUTHENTICATION_SCHEME),
                "scheme inside SIP-Auth-Data-Item");
        var user = mar.stream().filter(a -> a.code() == CxCodec.USER_NAME).findFirst().orElseThrow();
        assertTrue(user.vendorId() == 0L, "User-Name is a base AVP");

        var sar = CxCodec.toWire(CxCodec.sarAvps("a@ims.lab", "sip:a@ims.lab", "sip:scscf:5060"));
        assertTrue(sar.stream().anyMatch(a -> a.code() == CxCodec.SERVER_ASSIGNMENT_TYPE && a.asUnsigned32() == 1L));
    }
}
