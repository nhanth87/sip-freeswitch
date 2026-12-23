package et.epc.host.sbb;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.microjainslee.ra.gtpv2c.Gtpv2MessageType;
import org.junit.jupiter.api.Test;

/**
 * TS 29.274 §7.7.6: a rejected Request is answered with the Response of its own type, and a
 * Command with its Failure Indication (§4.2.5 :309) - never with a Create Session Response.
 */
class GtpGatewaySbbRejectionTest {

    @Test
    void everyHandledRequestIsAnsweredWithItsOwnType() {
        assertEquals(Gtpv2MessageType.CREATE_SESSION_RESPONSE,
                GtpGatewaySbb.rejectionType(Gtpv2MessageType.CREATE_SESSION_REQUEST));
        assertEquals(Gtpv2MessageType.CREATE_BEARER_RESPONSE,
                GtpGatewaySbb.rejectionType(Gtpv2MessageType.CREATE_BEARER_REQUEST));
        assertEquals(Gtpv2MessageType.DELETE_BEARER_RESPONSE,
                GtpGatewaySbb.rejectionType(Gtpv2MessageType.DELETE_BEARER_REQUEST));
        assertEquals(Gtpv2MessageType.DELETE_BEARER_FAILURE_INDICATION,
                GtpGatewaySbb.rejectionType(Gtpv2MessageType.DELETE_BEARER_COMMAND));
    }

    @Test
    void anUnhandledTypeHasNoAnswer() {
        assertNull(GtpGatewaySbb.rejectionType(Gtpv2MessageType.ECHO_RESPONSE),
                "no rejection is invented for a type outside the handled requests");
    }
}
