package et.elisa.ims;

import com.microjainslee.ra.sipservlet.command.SendAck;
import com.microjainslee.ra.sipservlet.command.SendBye;
import com.microjainslee.ra.sipservlet.command.SendCancel;
import com.microjainslee.ra.sipservlet.command.SendInfo;
import com.microjainslee.ra.sipservlet.command.SendPrack;
import com.microjainslee.ra.sipservlet.command.SendReinvite;
import com.microjainslee.ra.sipservlet.command.SendResponse;
import com.microjainslee.ra.sipservlet.command.SendUpdate;
import com.microjainslee.ra.sipservlet.command.SipOutboundCommand;
import com.microjainslee.ra.sipservlet.events.SipAckEvent;
import com.microjainslee.ra.sipservlet.events.SipByeEvent;
import com.microjainslee.ra.sipservlet.events.SipCancelEvent;
import com.microjainslee.ra.sipservlet.events.SipEvent;
import com.microjainslee.ra.sipservlet.events.SipInfoEvent;
import com.microjainslee.ra.sipservlet.events.SipInviteEvent;
import com.microjainslee.ra.sipservlet.events.SipPrackEvent;
import com.microjainslee.ra.sipservlet.events.SipResponseEvent;
import com.microjainslee.ra.sipservlet.events.SipUpdateEvent;

/**
 * What a CSCF passes on to the other leg without deciding anything: requests inside a dialog, CANCEL, and
 * responses. A CSCF never answers these itself; the answer is the one of the far end (RFC 3261 §16.7), and the
 * dialog ends with the 2xx to the BYE (TS 24.229 §5.2.8.2, §5.4.5.2).
 */
public final class SipRelay {

    private SipRelay() {}

    /** @return the command for the other leg, or {@code null} when the message stops here */
    public static SipOutboundCommand of(SipEvent event) {
        return switch (event) {
            case SipInviteEvent e when e.inDialog() -> new SendReinvite(e.callId(), e.sdpBody());
            case SipAckEvent e -> new SendAck(e.callId());
            case SipByeEvent e -> new SendBye(e.callId());
            case SipCancelEvent e -> new SendCancel(e.callId());
            case SipPrackEvent e -> new SendPrack(e.callId(), e.sdpBody(), rseq(e));
            case SipUpdateEvent e -> new SendUpdate(e.callId(), e.sdpBody());
            case SipInfoEvent e -> new SendInfo(e.callId(), e.contentType(), e.body());
            // §16.7 step 5: a 100 is hop by hop and is never forwarded.
            case SipResponseEvent e when e.statusCode() > 100 -> SendResponse.relay(e);
            default -> null;
        };
    }

    private static Long rseq(SipPrackEvent e) {
        try {
            return Long.valueOf(e.rackNumber().trim());
        } catch (NumberFormatException malformed) {
            return null;
        }
    }
}
