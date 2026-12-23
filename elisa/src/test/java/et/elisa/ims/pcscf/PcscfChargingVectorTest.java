package et.elisa.ims.pcscf;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.microjainslee.ra.sipservlet.command.SendProxyRequest;
import com.microjainslee.ra.sipservlet.events.SipInviteEvent;
import com.microjainslee.ra.sipservlet.ims.ImsSipHeaderNames;
import et.elisa.ims.charging.PChargingVectors;
import et.elisa.ims.config.ImsRoleFlags;
import et.elisa.ims.reg.SipProxyText;
import et.elisa.ims.support.ImsTestSupport;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * TS 24.229 §5.2.6.3.3 step 7: the P-CSCF keeps a received P-Charging-Vector and mints one
 * only when the request has none, on the request it forwards as a proxy.
 */
class PcscfChargingVectorTest {

    /** The registration context of the contact: an identity the P-CSCF may assert (TS 24.229 §5.2.6.3.1). */
    private static et.elisa.ims.reg.BindingStore registered(String contact) {
        et.elisa.ims.reg.BindingStore store = new et.elisa.ims.reg.BindingStore();
        store.rememberRegisteredIdentities(contact, List.of("sip:alice@ims.lab"));
        return store;
    }

    /**
     * TS 24.229 §5.2.1 step 1: the UE's P-Charging-Vector is removed and never kept; the
     * P-CSCF inserts its own icid-value (TS 32.260 §5.1.2.2) with a type 1 orig-ioi.
     */
    @Test
    void invite_replacesTheUeVectorWithTheNetworksOwn() {
        ImsRoleFlags roles = ImsTestSupport.roles(true, false, false, false);
        PcscfProxySbb sbb = new PcscfProxySbb(roles, null, registered("sip:alice@1"));
        ImsTestSupport.CapturingRa ra = new ImsTestSupport.CapturingRa();
        ImsTestSupport.injectRa(sbb, ra);

        Map<String, List<String>> ims = Map.of(
                ImsSipHeaderNames.P_CHARGING_VECTOR,
                List.of("icid-value=from-ue;orig-ioi=ue.net"));
        SipInviteEvent invite = new SipInviteEvent(
                "cid-1", "sip:alice@ims.lab", "sip:bob@ims.lab", "sip:alice@1",
                List.of(), List.of(), List.of(), "v=0", "application/sdp", ims);
        sbb.withInboundText(SipRawMessages.text(SipRawMessages.of(invite)));

        sbb.onInvite(invite);

        SendProxyRequest out = ra.ofType(SendProxyRequest.class).getFirst();
        String expected = PChargingVectors.synthesizeIcid("cid-1");
        assertEquals(expected,
                SipProxyText.header(out.rawRequest(), PChargingVectors.X_ELISA_ICID));
        assertTrue(SipProxyText.header(out.rawRequest(), PChargingVectors.HEADER)
                .contains("icid-value=" + expected), "the network's icid, not the UE's");
        assertTrue(SipProxyText.header(out.rawRequest(), PChargingVectors.HEADER)
                .contains("orig-ioi=ims.lab"), "a type 1 orig-ioi of the sending network");
        assertTrue(!SipProxyText.header(out.rawRequest(), PChargingVectors.HEADER).contains("from-ue"),
                "the UE's icid-value is never kept (§5.2.1 step 1)");
    }

    @Test
    void invite_mintsWhenMissing() {
        ImsRoleFlags roles = ImsTestSupport.roles(true, false, false, false);
        PcscfProxySbb sbb = new PcscfProxySbb(roles, null, registered("sip:alice@1"));
        ImsTestSupport.CapturingRa ra = new ImsTestSupport.CapturingRa();
        ImsTestSupport.injectRa(sbb, ra);

        SipInviteEvent invite = new SipInviteEvent(
                "cid-mint", "sip:alice@ims.lab", "sip:bob@ims.lab", "sip:alice@1",
                List.of(), List.of(), List.of(), "v=0", "application/sdp", Map.of());
        sbb.withInboundText(SipRawMessages.text(SipRawMessages.of(invite)));

        sbb.onInvite(invite);

        SendProxyRequest out = ra.ofType(SendProxyRequest.class).getFirst();
        String expected = PChargingVectors.synthesizeIcid("cid-mint");
        assertEquals(expected,
                SipProxyText.header(out.rawRequest(), PChargingVectors.X_ELISA_ICID));
        assertTrue(SipProxyText.header(out.rawRequest(), PChargingVectors.HEADER)
                .contains("icid-value=" + expected));
    }
}
