package et.epc.pcrf;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.microjainslee.ra.diameter.avp.DiameterAvp;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Gx → Rx Access-Network-Charging-Identifier correlation
 * (TS 29.212 §5.3.22; TS 29.214 §5.3.3, §5.3.4, §5.3.10).
 */
class AnChargingIdentifierTest {

    private static DiameterAvp gx(byte[] value, String... ruleNames) {
        List<DiameterAvp> children = new java.util.ArrayList<>();
        children.add(DiameterAvp.octets(GxHandler.ACCESS_NETWORK_CHARGING_IDENTIFIER_VALUE,
                GxHandler.VENDOR_3GPP, value, true));
        for (String name : ruleNames) {
            children.add(DiameterAvp.utf8(GxHandler.CHARGING_RULE_NAME, GxHandler.VENDOR_3GPP,
                    name, true));
        }
        return DiameterAvp.grouped3gpp(GxHandler.ACCESS_NETWORK_CHARGING_IDENTIFIER_GX, children);
    }

    @Test
    void storedFormRoundTripsIncludingSeparatorCharacters() {
        List<AnChargingIdentifier.Entry> entries = List.of(
                new AnChargingIdentifier.Entry("dead01", List.of()),
                new AnChargingIdentifier.Entry("0a0b", List.of("rx;m1#f1|rtp", "plain%name")));
        String encoded = AnChargingIdentifier.encode(entries);

        assertEquals(entries, AnChargingIdentifier.decode(encoded));
        assertEquals(null, AnChargingIdentifier.encode(List.of()));
        assertTrue(AnChargingIdentifier.decode(null).isEmpty());
    }

    @Test
    void malformedGxIdentifierIsRefusedNotDropped() {
        // Wrong vendor on the grouped AVP.
        assertThrows(IllegalArgumentException.class, () -> AnChargingIdentifier.fromGx(List.of(
                DiameterAvp.grouped(GxHandler.ACCESS_NETWORK_CHARGING_IDENTIFIER_GX, 0L, true,
                        List.of(DiameterAvp.octets(
                                GxHandler.ACCESS_NETWORK_CHARGING_IDENTIFIER_VALUE,
                                GxHandler.VENDOR_3GPP, new byte[]{1}, true))))));
        // Missing mandatory value AVP.
        assertThrows(IllegalArgumentException.class, () -> AnChargingIdentifier.fromGx(List.of(
                DiameterAvp.grouped3gpp(GxHandler.ACCESS_NETWORK_CHARGING_IDENTIFIER_GX,
                        List.of(DiameterAvp.u32(GxHandler.CHARGING_RULE_NAME,
                                GxHandler.VENDOR_3GPP, 1, true))))));
        // Value is not an OctetString.
        assertThrows(IllegalArgumentException.class, () -> AnChargingIdentifier.fromGx(List.of(
                DiameterAvp.grouped3gpp(GxHandler.ACCESS_NETWORK_CHARGING_IDENTIFIER_GX,
                        List.of(DiameterAvp.u32(
                                GxHandler.ACCESS_NETWORK_CHARGING_IDENTIFIER_VALUE,
                                GxHandler.VENDOR_3GPP, 1, true))))));
        // Empty value octets.
        assertThrows(IllegalArgumentException.class, () -> AnChargingIdentifier.fromGx(List.of(
                gx(new byte[0]))));
    }

    @Test
    void raClassifiedUnsigned32IsAcceptedAsTheSameFourOctets() {
        // The vendor RA has no 3GPP dictionary and decodes a 4-octet, non-UTF-8
        // OctetString as UNSIGNED32 (DiameterEventClassifier.leafOf). The wire bytes
        // are the same, so the parser accepts that classification for exactly 4 octets.
        DiameterAvp u32 = DiameterAvp.received(
                GxHandler.ACCESS_NETWORK_CHARGING_IDENTIFIER_VALUE, GxHandler.VENDOR_3GPP, true,
                DiameterAvp.Type.UNSIGNED32, 1L, new byte[]{0, 0, 0, 1});
        DiameterAvp grouped = DiameterAvp.grouped3gpp(
                GxHandler.ACCESS_NETWORK_CHARGING_IDENTIFIER_GX, List.of(u32));

        List<AnChargingIdentifier.Entry> entries = AnChargingIdentifier.fromGx(List.of(grouped));
        assertEquals(1, entries.size());
        assertArrayEquals(new byte[]{0, 0, 0, 1}, entries.getFirst().octets());
        // U32 without raw octets is still refused (the old negative case).
        assertThrows(IllegalArgumentException.class, () -> AnChargingIdentifier.fromGx(List.of(
                DiameterAvp.grouped3gpp(GxHandler.ACCESS_NETWORK_CHARGING_IDENTIFIER_GX,
                        List.of(DiameterAvp.u32(GxHandler.ACCESS_NETWORK_CHARGING_IDENTIFIER_VALUE,
                                GxHandler.VENDOR_3GPP, 1, true))))));
    }

    @Test
    void rxIdentifierKeepsTheGxOctetsAndType() {
        List<DiameterAvp> out = AnChargingIdentifier.toRx(
                AnChargingIdentifier.fromGx(List.of(gx(new byte[]{(byte) 0xca, (byte) 0xfe}))),
                List.of());

        assertEquals(1, out.size());
        DiameterAvp identifier = out.getFirst();
        assertEquals(RxHandler.ACCESS_NETWORK_CHARGING_IDENTIFIER, identifier.code());
        assertEquals(GxHandler.VENDOR_3GPP, identifier.vendorId());
        assertTrue(identifier.mandatory());
        assertEquals(DiameterAvp.Type.GROUPED, identifier.type());
        DiameterAvp value = identifier.children().getFirst();
        assertEquals(RxHandler.ACCESS_NETWORK_CHARGING_IDENTIFIER_VALUE, value.code());
        assertEquals(DiameterAvp.Type.OCTET_STRING, value.type());
        assertArrayEquals(new byte[]{(byte) 0xca, (byte) 0xfe}, value.asOctets());
        assertEquals(1, identifier.children().size(), "unscoped: no Flows AVP");
    }

    @Test
    void scopedIdentifierCarriesFlowsForTheMatchingRulesOnly() {
        RxPccRule matching = new RxPccRule(1, 1, false, "rx-m1-f1-rtp", 1, 1, true, false,
                64_000, 64_000, 64_000, 64_000, 2,
                List.of(new RxFlow("permit in udp from a 1 to b 2", 2)), 7L);
        RxPccRule other = new RxPccRule(2, 1, false, "rx-m2-f1-rtp", 1, 1, true, false,
                64_000, 64_000, 64_000, 64_000, 2,
                List.of(new RxFlow("permit in udp from a 3 to b 4", 2)), null);

        List<DiameterAvp> out = AnChargingIdentifier.toRx(
                AnChargingIdentifier.fromGx(List.of(gx(new byte[]{9}, "rx-m1-f1-rtp"))),
                List.of(matching, other));

        DiameterAvp flows = out.getFirst().children().get(1);
        assertEquals(RxHandler.FLOWS, flows.code());
        assertEquals(1L, RxHandler.first(flows.children(), RxHandler.MEDIA_COMPONENT_NUMBER)
                .asUnsigned32());
        assertEquals(1L, RxHandler.first(flows.children(), RxHandler.FLOW_NUMBER).asUnsigned32());
        assertEquals(7L, (Long) RxHandler.first(flows.children(), RxHandler.CONTENT_VERSION).value());
    }

    @Test
    void scopedIdentifierWithoutAMatchingRuleIsNotSent() {
        assertTrue(AnChargingIdentifier.toRx(
                AnChargingIdentifier.fromGx(List.of(gx(new byte[]{9}, "rx-gone"))),
                List.of()).isEmpty());
    }
}
