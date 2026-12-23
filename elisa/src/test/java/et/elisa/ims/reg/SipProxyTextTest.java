package et.elisa.ims.reg;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * RFC 3261 §16.4/§16.6 header handling of the proxy core on the received request text.
 */
class SipProxyTextTest {

    private static final String RAW = String.join("\r\n",
            "INVITE sip:bob@ims.lab SIP/2.0",
            "Via: SIP/2.0/UDP 10.0.0.9:5060;branch=z9hG4bK-a",
            "From: <sip:alice@ims.lab>;tag=from-1",
            "To: <sip:bob@ims.lab>",
            "Call-ID: call-1@10.0.0.9",
            "CSeq: 1 INVITE",
            "Route: <sip:pcscf.ims.lab:5060;lr>, <sip:scscf.ims.lab:5060;lr>",
            "Contact: <sip:alice@10.0.0.9:5060>",
            "Content-Length: 3",
            "",
            "v=0");

    @Test
    void untouchedHeadersAndBodyStayByteIdentical() {
        String edited = SipProxyText.setHeader(RAW, "P-Asserted-Identity", List.of("sip:alice@ims.lab"));
        assertTrue(edited.contains("Via: SIP/2.0/UDP 10.0.0.9:5060;branch=z9hG4bK-a\r\n"));
        assertTrue(edited.contains("From: <sip:alice@ims.lab>;tag=from-1\r\n"));
        assertTrue(edited.contains("Call-ID: call-1@10.0.0.9\r\n"));
        assertTrue(edited.endsWith("\r\n\r\nv=0"), "body is not modified (§16.6 item 1)");
        assertEquals("sip:alice@ims.lab", SipProxyText.header(edited, "p-asserted-identity"));
    }

    @Test
    void headerLookupIsCaseInsensitiveAndUnfoldsContinuations() {
        String folded = "INVITE sip:b@ims.lab SIP/2.0\r\n"
                + "Via: SIP/2.0/UDP 10.0.0.1;branch=z9hG4bK-1\r\n"
                + "P-Charging-Vector: icid-value=abc;\r\n"
                + " orig-ioi=ims.lab\r\n"
                + "Content-Length: 0\r\n\r\n";
        assertEquals("icid-value=abc; orig-ioi=ims.lab",
                SipProxyText.header(folded, "P-CHARGING-VECTOR"));
        assertEquals(List.of("SIP/2.0/UDP 10.0.0.1;branch=z9hG4bK-1"), SipProxyText.headers(folded, "via"));
    }

    @Test
    void topRouteIsTheFirstValueOfTheFirstRouteHeader() {
        assertEquals("sip:pcscf.ims.lab:5060;lr", SipProxyText.topRoute(RAW));
        assertTrue(SipProxyText.topRouteIsOwn(RAW, "sip:pcscf.ims.lab:5060"));
        assertFalse(SipProxyText.topRouteIsOwn(RAW, "sip:scscf.ims.lab:5060"));
    }

    @Test
    void removeTopRouteKeepsTheRemainingValuesOfTheSameHeaderLine() {
        String one = SipProxyText.removeTopRoute(RAW);
        assertEquals("sip:scscf.ims.lab:5060;lr", SipProxyText.topRoute(one));
        String two = SipProxyText.removeTopRoute(one);
        assertNull(SipProxyText.topRoute(two), "no Route header field is left");
        assertFalse(two.contains("Route:"));

        String multiLine = "INVITE sip:b@ims.lab SIP/2.0\r\n"
                + "Route: <sip:a;lr>\r\nRoute: <sip:b;lr>\r\nContent-Length: 0\r\n\r\n";
        assertEquals("sip:b;lr", SipProxyText.topRoute(SipProxyText.removeTopRoute(multiLine)));
    }

    @Test
    void pushRouteGoesBeforeExistingValues() {
        String pushed = SipProxyText.pushRoute(RAW, "sip:icscf.ims.lab:5060;lr");
        assertEquals("sip:icscf.ims.lab:5060;lr", SipProxyText.topRoute(pushed));
        assertEquals("sip:pcscf.ims.lab:5060;lr", SipProxyText.topRoute(SipProxyText.removeTopRoute(pushed)));
        assertTrue(pushed.contains("Route: <sip:icscf.ims.lab:5060;lr>\r\n"),
                "a new Route line, existing values byte-identical");
        assertTrue(pushed.contains("Route: <sip:pcscf.ims.lab:5060;lr>, <sip:scscf.ims.lab:5060;lr>\r\n"));
    }

    @Test
    void strictRouterFormCarriesTheOriginalRequestUriAndIsRestoredOnReceipt() {
        String own = "sip:icscf.ims.lab:5060";
        String pushed = SipProxyText.pushOriginalRequestUri(RAW);
        assertTrue(pushed.contains("Route: <sip:bob@ims.lab;elisa-ruri>\r\n"),
                "Request-URI kept as the last Route value (§16.6 item 6)");

        String received = SipProxyText.setRequestUri(pushed, own);
        String restored = SipProxyText.restoreStrictRoute(received, own);
        assertEquals("sip:bob@ims.lab", SipProxyText.requestUri(restored));
        assertFalse(restored.contains("elisa-ruri"), "the carrying Route value is removed");
        assertEquals("sip:pcscf.ims.lab:5060;lr", SipProxyText.topRoute(restored));
    }

    @Test
    void restoreDoesNothingWhenTheRequestUriIsNotOurs() {
        String pushed = SipProxyText.pushOriginalRequestUri(RAW);
        String restored = SipProxyText.restoreStrictRoute(pushed, "sip:icscf.ims.lab:5060");
        assertEquals(pushed, restored);
    }

    @Test
    void setRequestUriKeepsTheVersionAndTheHeaders() {
        String changed = SipProxyText.setRequestUri(RAW, "sip:next.ims.lab:5060");
        assertTrue(changed.startsWith("INVITE sip:next.ims.lab:5060 SIP/2.0\r\n"));
        assertEquals("sip:next.ims.lab:5060", SipProxyText.requestUri(changed));
        assertEquals("INVITE", SipProxyText.method(changed));
        assertTrue(changed.endsWith("\r\n\r\nv=0"));
    }

    @Test
    void commaInsideAngleBracketsDoesNotSplitAValue() {
        List<String> values = SipProxyText.splitValues(
                "<sip:a@h;lr>, <sip:b@h;param=\"x,y\">, <sip:c@h>");
        assertEquals(3, values.size());
        assertEquals("<sip:b@h;param=\"x,y\">", values.get(1));
    }

    @Test
    void uriParametersAreMatchedAndStrippedCaseInsensitively() {
        assertTrue(SipProxyText.hasParam("<sip:a@h;LR;elisa-proxy>", "elisa-proxy"));
        assertFalse(SipProxyText.hasParam("<sip:a@h;lr>", "elisa-proxy"));
        assertEquals("sip:a@h;lr", SipProxyText.stripParam("sip:a@h;lr;ELISA-RURI", "elisa-ruri"));
    }

    @Test
    void removeHeaderRemovesEveryValueAndLeavesTheRest() {
        String two = SipProxyText.pushHeader(RAW, "Record-Route", "<sip:pcscf.ims.lab:5060;lr>");
        String rr = SipProxyText.pushHeader(two, "Record-Route", "<sip:icscf.ims.lab:5060;lr>");
        assertEquals(2, SipProxyText.headers(rr, "Record-Route").size());
        String removed = SipProxyText.removeHeader(rr, "Record-Route");
        assertFalse(SipProxyText.hasHeader(removed, "Record-Route"));
        assertEquals("call-1@10.0.0.9", SipProxyText.header(removed, "Call-ID"));
    }

    @Test
    void malformedTextIsReturnedUnchangedInsteadOfThrowing() {
        assertEquals("", SipProxyText.removeTopRoute(""));
        assertNull(SipProxyText.method(""));
        String noRoute = "INVITE sip:b@h SIP/2.0\r\nContent-Length: 0\r\n\r\n";
        assertEquals(noRoute, SipProxyText.removeTopRoute(noRoute));
        assertEquals(noRoute, SipProxyText.restoreStrictRoute(noRoute, "sip:icscf.ims.lab:5060"));
        assertNull(SipProxyText.requestUri(""));
    }
}
