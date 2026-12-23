package et.elisa.epc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

class EpcNodesTest {

    @Test
    void blankSettingMeansNoNode() {
        for (String raw : new String[] {null, "", "   ", " , ", "none"}) {
            EpcNodes.Parsed p = EpcNodes.parse(raw);
            assertTrue(p.nodes().isEmpty(), "no node for " + raw);
            assertTrue(p.errors().isEmpty());
            assertFalse(p.configured());
        }
    }

    @Test
    void parsesEveryNodeInConfigurationOrder() {
        EpcNodes.Parsed p = EpcNodes.parse(
                " hss=http://epc-hss:8099 , sgwc=http://epc-sgwc:8099/,pcrf=https://pcrf.lab/epc ");
        assertEquals(List.of(
                new EpcNode("hss", "http://epc-hss:8099"),
                new EpcNode("sgwc", "http://epc-sgwc:8099"),
                new EpcNode("pcrf", "https://pcrf.lab/epc")), p.nodes());
        assertTrue(p.errors().isEmpty());
        assertTrue(p.configured());
    }

    @Test
    void namesAreCaseInsensitiveAndLookedUp() {
        EpcNodes.Parsed p = EpcNodes.parse("HSS=http://epc-hss:8099");
        assertEquals("hss", p.nodes().get(0).name());
        assertTrue(p.nodes().get(0).named("Hss"));
        assertFalse(p.nodes().get(0).named("sgwc"));
    }

    @Test
    void refusesEntriesThatCouldHideASecret() {
        EpcNodes.Parsed p = EpcNodes.parse(
                "hss=http://hss:8099?key=SECRET,hss=http://hss2:8099,bad,bare=http://user:pw@host,cx=ftp://cx");
        assertEquals(1, p.nodes().size(), "only the first valid hss survives");
        assertEquals("hss", p.nodes().get(0).name());
        assertEquals(4, p.errors().size());
        for (String error : p.errors()) {
            assertFalse(error.contains("SECRET"), "never echo the raw entry: " + error);
            assertFalse(error.contains("user:pw"), "never echo the raw entry: " + error);
        }
    }

    @Test
    void duplicateNameKeepsTheFirst() {
        EpcNodes.Parsed p = EpcNodes.parse("hss=http://a:1,hss=http://b:2");
        assertEquals(1, p.nodes().size());
        assertEquals("http://a:1", p.nodes().get(0).baseUrl());
        assertTrue(p.errors().get(0).contains("hss"));
    }

    @Test
    void refusesNonHttpSchemesAndEmptyHosts() {
        EpcNodes.Parsed p = EpcNodes.parse("a=ldap://x:1,b=http://,c=http://host:1");
        assertEquals(1, p.nodes().size());
        assertEquals(2, p.errors().size());
    }
}
