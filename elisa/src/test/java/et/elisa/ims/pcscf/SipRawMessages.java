package et.elisa.ims.pcscf;

import com.microjainslee.ra.sipservlet.events.SipInviteEvent;
import et.elisa.ims.reg.InboundSipText;
import java.util.List;
import java.util.Map;

/**
 * Received-request texts for the proxy-path tests: RFC 3261 §16.6 item 1 forwards the
 * request that was received, and the RA events carry the parsed fields only, so a test
 * supplies the text its event was parsed from.
 */
public final class SipRawMessages {

    private SipRawMessages() {}

    /** The raw source returning one fixed text for every call. */
    public static InboundSipText text(String raw) {
        return (callId, method) -> raw;
    }

    /** A request of the fields of {@code e}, as the RA would have received it. */
    public static String of(SipInviteEvent e) {
        return invite(e.callId(), e.fromUri(), e.toUri(), e.contactUri(), e.route(),
                headerLines(e.imsHeaders()));
    }

    /**
     * Via sent-by of the test requests: the P-CSCF of the own domain, i.e. a peer inside the
     * trust domain of TS 24.229 §5.3.1.2 ({@code sf.ims.trusted-peers} defaults to the realm).
     */
    public static final String PEER = "pcscf.ims.lab:5060";

    public static String invite(String callId, String from, String to, String contact,
                                List<String> routes, String... extraHeaders) {
        StringBuilder b = new StringBuilder("INVITE " + to + " SIP/2.0\r\n");
        b.append("Via: SIP/2.0/UDP ").append(PEER).append(";branch=z9hG4bK-").append(callId).append("\r\n");
        b.append("Max-Forwards: 70\r\n");
        b.append("From: <").append(from).append(">;tag=fromtag-").append(callId).append("\r\n");
        b.append("To: <").append(to).append(">\r\n");
        b.append("Call-ID: ").append(callId).append("\r\n");
        b.append("CSeq: 1 INVITE\r\n");
        if (contact != null && !contact.isBlank()) {
            b.append("Contact: <").append(contact).append(">\r\n");
        }
        for (String route : routes) {
            b.append("Route: ").append(route).append("\r\n");
        }
        for (String header : extraHeaders) {
            b.append(header).append("\r\n");
        }
        b.append("Content-Type: application/sdp\r\n");
        b.append("Content-Length: 3\r\n\r\n");
        b.append("v=0");
        return b.toString();
    }

    public static String bye(String callId, String requestUri, List<String> routes) {
        return request("BYE", callId, requestUri, 2, routes);
    }

    public static String cancel(String callId, String requestUri, String branch) {
        String msg = request("CANCEL", callId, requestUri, 1, List.of());
        return msg.replaceFirst(";branch=[^\\r\\n]+", ";branch=" + branch);
    }

    private static String request(String method, String callId, String requestUri, int cseq,
                                  List<String> routes) {
        StringBuilder b = new StringBuilder(method + " " + requestUri + " SIP/2.0\r\n");
        b.append("Via: SIP/2.0/UDP ").append(PEER).append(";branch=z9hG4bK-").append(callId).append("\r\n");
        b.append("Max-Forwards: 70\r\n");
        b.append("From: <sip:alice@ims.lab>;tag=fromtag-").append(callId).append("\r\n");
        b.append("To: <sip:bob@ims.lab>;tag=totag-").append(callId).append("\r\n");
        b.append("Call-ID: ").append(callId).append("\r\n");
        b.append("CSeq: ").append(cseq).append(' ').append(method).append("\r\n");
        for (String route : routes) {
            b.append("Route: ").append(route).append("\r\n");
        }
        b.append("Content-Length: 0\r\n\r\n");
        return b.toString();
    }

    private static String[] headerLines(Map<String, List<String>> headers) {
        if (headers == null || headers.isEmpty()) {
            return new String[0];
        }
        return headers.entrySet().stream()
                .flatMap(en -> en.getValue().stream().map(v -> en.getKey() + ": " + v))
                .toArray(String[]::new);
    }
}
