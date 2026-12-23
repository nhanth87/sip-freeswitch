package et.epc.hss;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.microjainslee.ra.diameter.avp.DiameterAvp;
import et.epc.api.ApnConfig;
import et.epc.api.Imsi;
import et.epc.api.PlmnId;
import et.epc.api.QosProfile;
import et.epc.api.SubscriberProfile;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;

/** SAA User-Data is the TS 29.228 Annex B IMSSubscription XML, not an opaque JSON blob. */
class CxServiceUserDataTest {

    private static final Imsi IMSI = new Imsi("001010000000001");

    private static SubscriberProfile profile() {
        return new SubscriberProfile(IMSI, "1234567890", true, new PlmnId("001", "01"),
                List.of(ApnConfig.internet()), "internet", QosProfile.pilotDefault(), 0);
    }

    private static CxService.CxResult sarWith(CxService service) {
        return service.sar(IMSI.digits(), "sip:alice@ims.lab",
                "sip:scscf.ims.lab:5060", CxAvp.SAT_REGISTRATION);
    }

    @Test
    void saaCarriesImsSubscriptionXmlWithImpusIfcAndMsisdn() {
        HeapHssRepository repo = new HeapHssRepository();
        SubscriberRecord rec = new SubscriberRecord(profile(), 0);
        rec.setImpi("alice@ims.lab");
        rec.setImpus(List.of("sip:alice@ims.lab", "sip:alias@ims.lab"));
        rec.setServiceProfileJson("{\"as\":[\"sip:as@ims.lab\"]}");
        repo.save(rec);
        CxService cx = new CxService(repo);

        CxService.CxResult r = sarWith(cx);

        assertEquals(CxAvp.SUCCESS, r.resultCode());
        String xml = r.avps().get(CxAvp.USER_DATA);
        assertTrue(xml.contains("<IMSSubscription>"), xml);
        assertTrue(xml.contains("<PrivateID>alice@ims.lab</PrivateID>"), xml);
        assertTrue(xml.contains("<Identity>sip:alice@ims.lab</Identity>"), xml);
        assertTrue(xml.contains("<Identity>sip:alias@ims.lab</Identity>"),
                "every IMPU of the implicit set: " + xml);
        assertTrue(xml.contains("<ServerName>sip:as@ims.lab</ServerName>"), xml);
        assertTrue(xml.contains("<MSISDN>1234567890</MSISDN>"), xml);

        DiameterAvp userData = r.structuredAvps().stream()
                .filter(a -> a.code() == CxAvp.USER_DATA).findFirst().orElseThrow();
        assertArrayEquals(xml.getBytes(StandardCharsets.UTF_8), userData.asOctets(),
                "User-Data(606) is an OctetString on the wire (TS 29.228 §6.1.7)");
    }

    @Test
    void requestImpuFillsAnEmptySubscriptionIdentityList() {
        HeapHssRepository repo = new HeapHssRepository();
        SubscriberRecord rec = new SubscriberRecord(profile(), 0);
        rec.setImpi("alice@ims.lab");
        rec.setImpus(List.of());
        repo.save(rec);
        CxService cx = new CxService(repo);

        String xml = sarWith(cx).avps().get(CxAvp.USER_DATA);

        assertTrue(xml.contains("<Identity>sip:alice@ims.lab</Identity>"), xml);
    }

    @Test
    void provisionedXmlProfileIsPassedThrough() {
        HeapHssRepository repo = new HeapHssRepository();
        SubscriberRecord rec = new SubscriberRecord(profile(), 0);
        rec.setImpi("alice@ims.lab");
        rec.setImpus(List.of("sip:alice@ims.lab"));
        rec.setServiceProfileJson("<IMSSubscription><PrivateID>alice@ims.lab</PrivateID>"
                + "<ServiceProfile><PublicIdentity><Identity>sip:alice@ims.lab</Identity>"
                + "</PublicIdentity></ServiceProfile></IMSSubscription>");
        repo.save(rec);
        CxService cx = new CxService(repo);

        assertEquals(rec.serviceProfileJson(), sarWith(cx).avps().get(CxAvp.USER_DATA));
    }

    @Test
    void skipIfcJsonProducesNoFilterCriteria() {
        assertEquals(List.of(), CxService.asUris("{\"skip\":true}"));
        assertEquals(List.of("sip:a@x", "sip:b@x"), CxService.asUris("{\"as\":[\"sip:a@x\",\"sip:b@x\"]}"));
    }
}
