package et.elisa.ims.scscf;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.microjainslee.ra.sipservlet.command.SendInvite;
import com.microjainslee.ra.sipservlet.events.SipInviteEvent;
import et.elisa.cmp.DialogCmpPersistence;
import et.elisa.ims.reg.SipProxyText;
import et.elisa.ims.support.ImsTestSupport;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * RFC 3261 §16.6 item 6: a strict-router upstream carries the original Request-URI as the
 * last Route value. It is routing bookkeeping, never a proxy to visit.
 */
class ScscfRouteHeaderTest {

    @Test
    void initialInviteDoesNotForwardTheStrictRouterCarryingRoute() {
        ImsTestSupport.CapturingRa ra = new ImsTestSupport.CapturingRa();
        ScscfInviteSbb sbb = new ScscfInviteSbb.$Concrete(
                ImsTestSupport.roles(false, false, true, false),
                null, null, new DialogCmpPersistence().withoutPg(),
                null, null, "elisa-1", "fs-1").withAsDialogs(
                        new AsDialogRegistry(new et.elisa.cluster.DialogCheckpointStore().memoryBackend(),
                                300, System::currentTimeMillis));
        ImsTestSupport.injectRa(sbb, ra);

        sbb.onEvent(new SipInviteEvent("strict-1", "sip:alice@ims.lab", "sip:bob@ims.lab",
                "sip:alice@10.0.0.9:5060", List.of(),
                List.of(), List.of("<sip:scscf.ims.lab:5060;lr>",
                        "<sip:bob@ims.lab;elisa-ruri>"),
                "v=0", "application/sdp", Map.of()), null);

        SendInvite out = ra.ofType(SendInvite.class).getFirst();
        assertFalse(out.extensionHeaders().getOrDefault("Route", List.of()).stream()
                        .anyMatch(r -> SipProxyText.hasParam(r, SipProxyText.ORIGINAL_REQUEST_URI_PARAM)),
                "the carrying Route value must not be forwarded: " + out.extensionHeaders());
        assertTrue(ra.ofType(SendInvite.class).size() == 1);
    }
}
