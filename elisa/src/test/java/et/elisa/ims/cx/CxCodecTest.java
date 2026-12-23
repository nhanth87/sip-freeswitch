package et.elisa.ims.cx;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;
import org.junit.jupiter.api.Test;

class CxCodecTest {

    @Test
    void maaContainsAuthMaterialAndSuccess() {
        Map<Integer, String> m = CxCodec.maaAvps("user@ims.lab",
                "aa".repeat(32), "bb".repeat(8), "cc".repeat(16), "dd".repeat(16));
        assertEquals("2001", m.get(CxCodec.RESULT_CODE));
        assertEquals("Digest-AKAv1-MD5", m.get(CxCodec.SIP_AUTHENTICATION_SCHEME));
        assertEquals(64, m.get(CxCodec.SIP_AUTHENTICATE).length());
    }

    @Test
    void uaaAndLiaCarryServerName() {
        assertEquals("sip:scscf.ims.lab", CxCodec.uaaAvps("sip:scscf.ims.lab").get(CxCodec.SERVER_NAME));
        assertEquals("sip:scscf.ims.lab", CxCodec.liaAvps("sip:scscf.ims.lab").get(CxCodec.SERVER_NAME));
    }

    @Test
    void marRequestsAkaScheme() {
        Map<Integer, String> m = CxCodec.marAvps("i@ims.lab", "sip:i@ims.lab", "sip:scscf");
        assertEquals("1", m.get(CxCodec.SIP_NUMBER_AUTH_ITEMS));
        assertTrue(m.get(CxCodec.SIP_AUTHENTICATION_SCHEME).contains("AKA"));
    }

    @Test
    void commandCodesMatch3gppPairing() {
        assertEquals(CxCodec.UAR, CxCodec.UAA);
        assertEquals(CxCodec.MAR, CxCodec.MAA);
        assertEquals(CxCodec.SAR, CxCodec.SAA);
        assertEquals(CxCodec.LIR, CxCodec.LIA);
        assertEquals(CxCodec.RTR, CxCodec.RTA);
        assertEquals(CxCodec.PPR, CxCodec.PPA);
        assertEquals(16777216L, CxCodec.CX_APP_ID);
    }

    @Test
    void answerWireTypesUserDataAndSkipsResultCode() {
        java.util.List<com.microjainslee.ra.diameter.avp.DiameterAvp> wire = CxCodec.toAnswerWire(Map.of(
                CxCodec.RESULT_CODE, "2001",
                CxCodec.USER_DATA, "<IMSSubscription/>",
                CxCodec.SERVER_NAME, "sip:scscf.ims.lab"));

        assertTrue(wire.stream().noneMatch(a -> a.code() == CxCodec.RESULT_CODE),
                "Result-Code is carried by SendDiameterAnswer.resultCode, not twice in the AVP list");
        var userData = wire.stream().filter(a -> a.code() == CxCodec.USER_DATA).findFirst().orElseThrow();
        assertEquals(com.microjainslee.ra.diameter.avp.DiameterAvp.Type.OCTET_STRING, userData.type());
        assertEquals(com.microjainslee.ra.diameter.avp.DiameterAvp.VENDOR_3GPP, userData.vendorId());
        assertEquals("<IMSSubscription/>",
                new String(userData.asOctets(), java.nio.charset.StandardCharsets.UTF_8));
        var serverName = wire.stream().filter(a -> a.code() == CxCodec.SERVER_NAME).findFirst().orElseThrow();
        assertEquals(com.microjainslee.ra.diameter.avp.DiameterAvp.VENDOR_3GPP, serverName.vendorId());
    }

    @Test
    void answerWireGroupsAuthVectorInSipAuthDataItem() {
        var wire = CxCodec.toAnswerWire(Map.of(
                CxCodec.SIP_AUTHENTICATION_SCHEME, "Digest-AKAv1-MD5",
                CxCodec.SIP_AUTHENTICATE, "aa".repeat(32),
                CxCodec.SIP_AUTHORIZATION, "bb".repeat(8),
                CxCodec.CONFIDENTIALITY_KEY, "cc".repeat(16),
                CxCodec.INTEGRITY_KEY, "dd".repeat(16)));
        var sadi = wire.stream().filter(a -> a.code() == CxCodec.SIP_AUTH_DATA_ITEM).findFirst().orElseThrow();
        assertEquals(com.microjainslee.ra.diameter.avp.DiameterAvp.Type.GROUPED, sadi.type());
        assertEquals("Digest-AKAv1-MD5", sadi.children().stream()
                .filter(a -> a.code() == CxCodec.SIP_AUTHENTICATION_SCHEME).findFirst().orElseThrow().asUtf8());
        assertEquals(16, sadi.children().stream()
                .filter(a -> a.code() == CxCodec.INTEGRITY_KEY).findFirst().orElseThrow().asOctets().length);
    }

    /** TS 29.229 §6.3.11: RAND ‖ AUTS is binary, 30 octets. */
    @Test
    void resyncMarCarriesRandAndAutsInBinary() {
        var wire = CxCodec.toWire(CxCodec.marResyncAvps("a@ims.lab", "sip:a@ims.lab", "sip:s@ims.lab", "0a".repeat(30)));
        var item = wire.stream().filter(a -> a.code() == CxCodec.SIP_AUTH_DATA_ITEM).findFirst().orElseThrow();
        assertEquals(30, item.children().stream().filter(a -> a.code() == CxCodec.SIP_AUTHORIZATION)
                .findFirst().orElseThrow().asOctets().length);
    }

    /** An XRES of printable octets: the flat map of the RA holds the text "ABCDEFGH", not its hex. */
    @Test
    void printableXresIsReadFromTheReceivedOctets() {
        byte[] xres = "ABCDEFGH".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        var item = com.microjainslee.ra.diameter.avp.DiameterAvp.grouped3gpp(CxCodec.SIP_AUTH_DATA_ITEM, java.util.List.of(
                com.microjainslee.ra.diameter.avp.DiameterAvp.received(CxCodec.SIP_AUTHORIZATION, 10_415L, true,
                        com.microjainslee.ra.diameter.avp.DiameterAvp.Type.UTF8_STRING, "ABCDEFGH", xres)));
        Map<Integer, String> avps = new java.util.HashMap<>(Map.of(CxCodec.SIP_AUTHORIZATION, "ABCDEFGH"));
        CxCodec.authOctets(java.util.List.of(item), avps);
        assertEquals("4142434445464748", avps.get(CxCodec.SIP_AUTHORIZATION));
    }
}
