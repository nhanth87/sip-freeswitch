package et.elisa.ims.scscf;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.microjainslee.ra.sipservlet.command.SendRegister;
import et.elisa.ims.support.ImsTestSupport;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * TS 24.229 §5.4.1.7: the S-CSCF sends a third-party REGISTER to every AS of the iFC with the
 * Request-URI = AS URI, From = S-CSCF URI, To = the public identity, Contact = S-CSCF URI and
 * the registration Expires (0 for a deregistration). No ESL cache flush.
 */
class IscThirdPartyRegisterTest {

    private static IscThirdPartyRegister tp(ImsTestSupport.CapturingRa ra, String as) {
        try {
            IscThirdPartyRegister tp = new IscThirdPartyRegister();
            ImsTestSupport.set(tp, "roles", ImsTestSupport.roles(true, true, true, true));
            ImsTestSupport.set(tp, "isc", router(as));
            tp.bindSip(ra);
            return tp;
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    private static IscAsRouter router(String as) {
        try {
            var roles = ImsTestSupport.roles(true, true, true, true);
            ImsTestSupport.set(roles, "iscAsUri", as);
            IscAsRouter r = new IscAsRouter();
            ImsTestSupport.set(r, "roles", roles);
            ImsTestSupport.set(r, "trunks", null);
            ImsTestSupport.set(r, "fallbackTrunk", "sip:fallback@127.0.0.1:5062");
            ImsTestSupport.set(r, "bgcfUri", "");
            return r;
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void sendsAThirdPartyRegisterToEachIfcAs() {
        ImsTestSupport.CapturingRa ra = new ImsTestSupport.CapturingRa();
        IscThirdPartyRegister tp = tp(ra, "sip:as@127.0.0.1:5062");

        tp.notifyAs("sip:alice@ims.lab", "{\"as\":[\"sip:as1@x\",\"sip:as2@x\"]}", 3600);

        List<SendRegister> regs = ra.ofType(SendRegister.class);
        assertEquals(2, regs.size(), "one third-party REGISTER per iFC AS");
        SendRegister first = regs.get(0);
        assertEquals("sip:as1@x", first.requestUri(), "§5.4.1.7 a): Request-URI = AS URI");
        assertEquals("sip:scscf.ims.lab:5060", first.fromUri(), "§5.4.1.7 b): From = S-CSCF URI");
        assertEquals("sip:alice@ims.lab", first.toUri(), "§5.4.1.7 c): To = the public identity");
        assertEquals("sip:scscf.ims.lab:5060", first.contactUri(), "§5.4.1.7 d): Contact = S-CSCF URI");
        assertEquals(3600, first.expires(), "§5.4.1.7 e): Expires = the registration value");
        assertEquals("sip:as2@x", regs.get(1).requestUri());
    }

    @Test
    void deregistrationCarriesExpiresZero() {
        ImsTestSupport.CapturingRa ra = new ImsTestSupport.CapturingRa();
        IscThirdPartyRegister tp = tp(ra, "sip:as@127.0.0.1:5062");

        tp.notifyAs("sip:alice@ims.lab", "{\"as\":\"sip:as@x\"}", 0);

        SendRegister reg = ra.ofType(SendRegister.class).getFirst();
        assertEquals(0, reg.expires(), "§5.4.1.7 f): a deregistration carries Expires 0");
    }

    @Test
    void skipIfcSendsNothing() {
        ImsTestSupport.CapturingRa ra = new ImsTestSupport.CapturingRa();
        IscThirdPartyRegister tp = tp(ra, "sip:as@127.0.0.1:5062");

        tp.notifyAs("sip:alice@ims.lab", "{\"skip\":true}", 3600);

        assertTrue(ra.ofType(SendRegister.class).isEmpty(), "no iFC → no third-party REGISTER");
    }
}
