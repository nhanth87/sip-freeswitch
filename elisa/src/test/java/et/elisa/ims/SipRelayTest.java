package et.elisa.ims;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.microjainslee.ra.sipservlet.command.SendAck;
import com.microjainslee.ra.sipservlet.command.SendBye;
import com.microjainslee.ra.sipservlet.command.SendCancel;
import com.microjainslee.ra.sipservlet.command.SendInfo;
import com.microjainslee.ra.sipservlet.command.SendPrack;
import com.microjainslee.ra.sipservlet.command.SendReinvite;
import com.microjainslee.ra.sipservlet.command.SendResponse;
import com.microjainslee.ra.sipservlet.command.SendUpdate;
import com.microjainslee.ra.sipservlet.events.SipAckEvent;
import com.microjainslee.ra.sipservlet.events.SipByeEvent;
import com.microjainslee.ra.sipservlet.events.SipCancelEvent;
import com.microjainslee.ra.sipservlet.events.SipInfoEvent;
import com.microjainslee.ra.sipservlet.events.SipInviteEvent;
import com.microjainslee.ra.sipservlet.events.SipPrackEvent;
import com.microjainslee.ra.sipservlet.events.SipResponseEvent;
import com.microjainslee.ra.sipservlet.events.SipUpdateEvent;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class SipRelayTest {

    private static final String SDP = "v=0\r\nm=audio 4000 RTP/AVP 8\r\n";

    @Test
    void requestsKeepTheirMethodAndBody() {
        assertEquals(new SendAck("c"), SipRelay.of(new SipAckEvent("c")));
        assertEquals(new SendBye("c"), SipRelay.of(new SipByeEvent("c")));
        assertEquals(new SendCancel("c"), SipRelay.of(new SipCancelEvent("c")));
        assertEquals(new SendPrack("c", SDP, 77L), SipRelay.of(new SipPrackEvent("c", "77", "INVITE", SDP)));
        assertEquals(new SendUpdate("c", SDP), SipRelay.of(new SipUpdateEvent("c", "sip:a@x", "sip:b@x", SDP)));
        assertEquals(new SendInfo("c", "application/dtmf-relay", "Signal=5"),
                SipRelay.of(new SipInfoEvent("c", "sip:a@x", "sip:b@x", "application/dtmf-relay", "Signal=5")));
    }

    @Test
    void onlyAnInviteInsideADialogIsRelayed() {
        assertNull(SipRelay.of(invite("")), "an initial INVITE is routed, not relayed");
        assertEquals(new SendReinvite("c", SDP), SipRelay.of(invite("tag-b")));
    }

    @Test
    void responsesKeepStatusHeadersBodyAndMethod() {
        SendResponse r = (SendResponse) SipRelay.of(new SipResponseEvent("c", 183, "Session Progress", SDP,
                "application/sdp", "INVITE", List.of(), Map.of("RSeq", "77", "Require", "100rel")));
        assertEquals(183, r.statusCode());
        assertEquals(SDP, r.sdp());
        assertEquals("77", r.headers().get("RSeq"));
        assertEquals("INVITE", r.cseqMethod());
    }

    /** RFC 3261 §16.7 step 5. */
    @Test
    void tryingIsHopByHop() {
        assertNull(SipRelay.of(new SipResponseEvent("c", 100, "Trying", null, null, List.of())));
    }

    private static SipInviteEvent invite(String toTag) {
        return new SipInviteEvent("c", "sip:a@x", "sip:b@x", "sip:a@1", List.of(), List.of(), List.of(), SDP,
                "application/sdp", Map.of(), toTag);
    }
}
