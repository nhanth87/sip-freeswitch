package et.elisa.ims.pcscf;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.microjainslee.ra.sipservlet.SipRaConfig;
import com.microjainslee.ra.sipservlet.command.SendProxyRequest;
import com.microjainslee.ra.sipservlet.proxy.SipProxyEngine;
import com.microjainslee.ra.sipservlet.transport.SipTransport;
import et.elisa.ims.reg.SipProxyText;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Pins what the installed RA proxy slice does with {@code SendProxyRequest}, so the adoption
 * decisions of the CSCFs are reproducible: RFC 3261 §16.6 item 2 replaces the Request-URI
 * with the command's target URI, §16.6 item 7 sends to that URI, and §16.4/§16.6 item 6
 * (own-Route removal, loose routing) are the caller's.
 */
class ProxySliceContractTest {

    private static final String RAW = String.join("\r\n",
            "INVITE sip:bob@ims.lab SIP/2.0",
            "Via: SIP/2.0/UDP 10.0.0.9:5060;branch=z9hG4bK-upstream",
            "Max-Forwards: 70",
            "From: <sip:alice@ims.lab>;tag=f1",
            "To: <sip:bob@ims.lab>",
            "Call-ID: slice-1",
            "CSeq: 1 INVITE",
            "Route: <sip:127.0.0.3:5060;lr>",
            "Content-Length: 0",
            "",
            "");

    @Test
    void targetUriBecomesTheRequestUriAndTheDestination() {
        RecordingTransport transport = new RecordingTransport();
        SipRaConfig config = new SipRaConfig();
        config.setHost("127.0.0.1");
        config.setUdpPort(5060);
        SipProxyEngine engine = new SipProxyEngine(config, Map.of("UDP", transport));

        var result = engine.forward(new SendProxyRequest("slice-1", RAW, "sip:127.0.0.2:5060", false));

        assertTrue(result.forwarded(), "forwarded: " + result);
        assertEquals(new InetSocketAddress("127.0.0.2", 5060), transport.address,
                "RFC 3261 §16.6 item 7: the next hop is the target URI");
        String wire = transport.text();
        assertEquals("INVITE sip:127.0.0.2:5060 SIP/2.0",
                wire.lines().findFirst().orElse(""),
                "RFC 3261 §16.6 item 2: the target URI replaces the Request-URI");
        assertEquals("sip:127.0.0.3:5060;lr", SipProxyText.topRoute(wire),
                "§16.4/§16.6 item 6 are not done by the RA: the caller preprocesses the Route");
        assertEquals("69", SipProxyText.header(wire, "Max-Forwards"), "§16.6 item 3");
        assertEquals("f1", param(SipProxyText.header(wire, "From"), "tag"),
                "§16.6 item 1: the originator's dialog identifiers are kept");
        assertEquals("slice-1", SipProxyText.header(wire, "Call-ID"));
    }

    @Test
    void noTargetIs480AndNothingIsSent() {
        RecordingTransport transport = new RecordingTransport();
        SipRaConfig config = new SipRaConfig();
        config.setHost("127.0.0.1");
        config.setUdpPort(5060);
        SipProxyEngine engine = new SipProxyEngine(config, Map.of("UDP", transport));

        var result = engine.forward(new SendProxyRequest("slice-1", RAW, "", false));

        assertEquals(480, result.status(), "RFC 3261 §16.5: empty target set → 480");
        assertTrue(transport.sent.isEmpty());
    }

    private static String param(String header, String name) {
        if (header == null) {
            return null;
        }
        for (String part : header.split(";")) {
            String p = part.trim();
            if (p.startsWith(name + "=")) {
                return p.substring(name.length() + 1);
            }
        }
        return null;
    }

    static final class RecordingTransport implements SipTransport {
        final List<byte[]> sent = new ArrayList<>();
        InetSocketAddress address;

        @Override public void start() {}

        @Override public void stop() {}

        @Override public String protocol() {
            return "UDP";
        }

        @Override public boolean send(byte[] message, InetSocketAddress to) {
            address = to;
            sent.add(message);
            return true;
        }

        String text() {
            return sent.isEmpty() ? "" : new String(sent.getFirst(), StandardCharsets.UTF_8);
        }
    }
}
