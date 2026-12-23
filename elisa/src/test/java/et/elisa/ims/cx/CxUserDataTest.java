package et.elisa.ims.cx;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

/** TS 29.228 Annex B User-Data parsing (SAA / PPR profile). */
class CxUserDataTest {

    static final String XML = """
            <?xml version="1.0" encoding="UTF-8"?>
            <IMSSubscription xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance">
              <PrivateID>alice@ims.lab</PrivateID>
              <ServiceProfile>
                <PublicIdentity>
                  <BarringIndication>1</BarringIndication>
                  <Identity>sip:alice@ims.lab</Identity>
                </PublicIdentity>
                <PublicIdentity>
                  <Identity> sip:alice-alias@ims.lab </Identity>
                </PublicIdentity>
                <InitialFilterCriteria>
                  <Priority>1</Priority>
                  <TriggerPoint><ConditionTypeCNF>1</ConditionTypeCNF></TriggerPoint>
                  <ApplicationServer><ServerName>sip:as2@ims.lab</ServerName></ApplicationServer>
                </InitialFilterCriteria>
                <InitialFilterCriteria>
                  <Priority>0</Priority>
                  <ApplicationServer><ServerName>sip:as1@ims.lab</ServerName></ApplicationServer>
                </InitialFilterCriteria>
              </ServiceProfile>
              <Extension><MSISDN>1234567890</MSISDN></Extension>
            </IMSSubscription>
            """;

    @Test
    void parsesPrivateIdImplicitSetBarringIfcAndMsisdn() {
        CxUserData d = CxUserData.parse(XML);
        assertEquals("alice@ims.lab", d.privateId());
        assertEquals(List.of("sip:alice@ims.lab", "sip:alice-alias@ims.lab"), d.impus());
        assertTrue(d.barred("sip:alice@ims.lab"));
        assertFalse(d.barred("sip:alice-alias@ims.lab"));
        assertEquals(List.of("sip:alice@ims.lab", "sip:alice-alias@ims.lab"),
                d.implicitSet("sip:alice@ims.lab"), "TS 29.228 §6.5 implicit registration set");
        assertEquals("1234567890", d.msisdn());
        assertEquals("{\"as\":[\"sip:as1@ims.lab\",\"sip:as2@ims.lab\"]}", d.ifcJson(),
                "iFC ordered by Priority");
    }

    @Test
    void serviceProfilesKeepTheirOwnImplicitSetAndIfc() {
        CxUserData d = CxUserData.parse("""
                <IMSSubscription><PrivateID>u@ims.lab</PrivateID>
                  <ServiceProfile>
                    <PublicIdentity><Identity>sip:a@ims.lab</Identity></PublicIdentity>
                    <InitialFilterCriteria><Priority>0</Priority><ApplicationServer>
                      <ServerName>sip:as-a@ims.lab</ServerName></ApplicationServer></InitialFilterCriteria>
                  </ServiceProfile>
                  <ServiceProfile>
                    <PublicIdentity><Identity>sip:b@ims.lab</Identity></PublicIdentity>
                    <InitialFilterCriteria><Priority>0</Priority><ApplicationServer>
                      <ServerName>sip:as-b@ims.lab</ServerName></ApplicationServer></InitialFilterCriteria>
                  </ServiceProfile>
                </IMSSubscription>
                """);
        assertEquals(List.of("sip:a@ims.lab"), d.implicitSet("sip:a@ims.lab"));
        assertEquals(List.of("sip:b@ims.lab"), d.implicitSet("sip:b@ims.lab"));
        assertEquals("{\"as\":[\"sip:as-a@ims.lab\"]}", d.ifcJson("sip:a@ims.lab"));
        assertEquals("{\"as\":[\"sip:as-b@ims.lab\"]}", d.ifcJson("sip:b@ims.lab"));
        assertEquals(2, d.impus().size());
    }

    @Test
    void unknownIdentityHasNoImplicitSetAndIsNotBarred() {
        CxUserData d = CxUserData.parse(XML);
        assertTrue(d.implicitSet("sip:bob@ims.lab").isEmpty());
        assertFalse(d.barred("sip:bob@ims.lab"));
    }

    @Test
    void noIfcMeansNoApplicationServer() {
        CxUserData d = CxUserData.parse("""
                <IMSSubscription><PrivateID>u@ims.lab</PrivateID><ServiceProfile>
                <PublicIdentity><Identity>sip:u@ims.lab</Identity></PublicIdentity>
                </ServiceProfile></IMSSubscription>
                """);
        assertEquals("{\"skip\":true}", d.ifcJson());
    }

    @Test
    void xxe_doctypeIsRefused() {
        String xxe = """
                <?xml version="1.0"?>
                <!DOCTYPE IMSSubscription [<!ENTITY xxe SYSTEM "file:///etc/passwd">]>
                <IMSSubscription><PrivateID>&xxe;</PrivateID><ServiceProfile>
                <PublicIdentity><Identity>sip:u@ims.lab</Identity></PublicIdentity>
                </ServiceProfile></IMSSubscription>
                """;
        assertThrows(IllegalArgumentException.class, () -> CxUserData.parse(xxe),
                "DTD / external entities must be refused");
    }

    @Test
    void wrongRootOrEmpty_isRejected() {
        assertThrows(IllegalArgumentException.class, () -> CxUserData.parse("<foo/>"));
        assertThrows(IllegalArgumentException.class, () -> CxUserData.parse(""));
        assertThrows(IllegalArgumentException.class, () -> CxUserData.parse("not xml"));
    }

    @Test
    void subscriberProfileRoundTripsThroughXml() {
        CxUserData d = CxUserData.fromSubscriber("bob@ims.lab", "sip:bob@ims.lab", "5550001",
                "{\"as\":[\"sip:as@127.0.0.1:5062\"]}");
        CxUserData back = CxUserData.parse(d.toXml());
        assertEquals("bob@ims.lab", back.privateId());
        assertEquals(List.of("sip:bob@ims.lab"), back.impus());
        assertEquals("5550001", back.msisdn());
        assertEquals("{\"as\":[\"sip:as@127.0.0.1:5062\"]}", back.ifcJson());
    }

    @Test
    void skipIfcJsonHasNoApplicationServer() {
        assertTrue(CxUserData.asUris("{\"skip\":true}").isEmpty());
        assertEquals(List.of("sip:as@fs"), CxUserData.asUris("{\"as\":\"sip:as@fs\"}"));
    }
}
