package et.epc.hss;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import et.epc.api.ApnConfig;
import et.epc.api.Imsi;
import et.epc.api.PdnType;
import et.epc.api.PlmnId;
import et.epc.api.QosProfile;
import et.epc.api.SubscriberProfile;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * MAP InsertSubscriberData content and segmentation (TS 29.002 §8.8.1,
 * Annex C.3.1): every segment is a valid argument and no entry is lost.
 */
class HlrSubscriberDataTest {

    static HlrSubscriberData data(List<String> bearer, List<String> teleservices,
                                  List<HlrSubscriberData.PdpContext> pdps) {
        return new HlrSubscriberData("1234567890", HlrSubscriberData.SUBSCRIBER_STATUS_SERVICE_GRANTED,
                bearer, teleservices, pdps, null, null);
    }

    static List<String> names(String prefix, int count) {
        List<String> out = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            out.add(prefix + i);
        }
        return out;
    }

    @Test
    void emptyDataIsStillOneSegment() {
        assertEquals(1, data(List.of(), List.of(), List.of()).segments(8).size());
    }

    @Test
    void exactlyTheLimitIsOneSegment() {
        assertEquals(1, data(List.of(), names("t", 8), List.of()).segments(8).size());
    }

    @Test
    void oneOverTheLimitIsTwoSegmentsAndLosesNothing() {
        List<HlrSubscriberData> segments = data(List.of(), names("t", 9), List.of()).segments(8);
        assertEquals(2, segments.size());
        assertEquals(names("t", 9), concat(segments));
    }

    @Test
    void bearerAndTeleservicesAreSegmentedTogether() {
        List<HlrSubscriberData> segments = data(names("b", 9), names("t", 3), List.of()).segments(8);
        assertEquals(2, segments.size());
        assertEquals(8, segments.get(0).bearerServices().size());
        assertEquals(3, segments.get(0).teleservices().size());
        assertEquals(1, segments.get(1).bearerServices().size());
        assertEquals(0, segments.get(1).teleservices().size());
    }

    @Test
    void gprsContextsAreSegmentedAndNetworkAccessModeIsOnlyFirst() {
        List<HlrSubscriberData.PdpContext> pdps = new ArrayList<>();
        for (int i = 1; i <= 9; i++) {
            pdps.add(new HlrSubscriberData.PdpContext(i, "apn" + i, "21", "0B921F", 0));
        }
        HlrSubscriberData both = new HlrSubscriberData("1", 0, List.of(), List.of(), pdps, 0x0800,
                HlrSubscriberData.NETWORK_ACCESS_MODE_ONLY_PACKET);
        List<HlrSubscriberData> segments = both.segments(8);
        assertEquals(2, segments.size());
        assertEquals(8, segments.get(0).gprsContexts().size());
        assertEquals(1, segments.get(1).gprsContexts().size());
        assertEquals(HlrSubscriberData.NETWORK_ACCESS_MODE_ONLY_PACKET, segments.get(0).networkAccessMode());
        assertNull(segments.get(1).networkAccessMode());
        assertEquals(0x0800, segments.get(1).chargingCharacteristics(), "charging rides every segment");
    }

    @Test
    void fromBuildsCsOnlyDataForAVlr() {
        Imsi imsi = new Imsi("001010000000001");
        SubscriberRecord rec = new SubscriberRecord(new SubscriberProfile(imsi, "1234567890", true,
                new PlmnId("001", "01"), List.of(ApnConfig.internet()), "internet",
                QosProfile.pilotDefault(), 0x0800), 0);
        HlrSubscriberData cs = HlrSubscriberData.from(rec,
                new HlrRepository.Subscription("general_dataCDA", "telephony", true),
                List.of(new HlrRepository.ApnMapData("internet", "IPV4", 0, "21", "0B921F")), false);
        assertEquals(List.of("general_dataCDA"), cs.bearerServices());
        assertEquals(List.of("telephony"), cs.teleservices());
        assertTrue(cs.gprsContexts().isEmpty(), "a VLR gets no GPRS subscription data");
        assertNull(cs.chargingCharacteristics());
        assertNull(cs.networkAccessMode());

        HlrSubscriberData ps = HlrSubscriberData.from(rec,
                new HlrRepository.Subscription(null, null, true),
                List.of(new HlrRepository.ApnMapData("internet", "IPV4", 0, "21", "0B921F")), true);
        assertEquals(1, ps.gprsContexts().size());
        assertEquals(0x0800, ps.chargingCharacteristics());
        assertEquals(HlrSubscriberData.NETWORK_ACCESS_MODE_ONLY_PACKET, ps.networkAccessMode());
    }

    @Test
    void apnsWithoutBothEncodingsAreReported() {
        List<String> missing = HlrSubscriberData.apnsWithoutMapEncodings(List.of(
                new HlrRepository.ApnMapData("a", "IPV4", 0, "21", "0B921F"),
                new HlrRepository.ApnMapData("b", "IPV4", 0, null, "0B921F"),
                new HlrRepository.ApnMapData("c", "IPV4", 0, "21", null)));
        assertEquals(List.of("b", "c"), missing);
    }

    /**
     * Golden QoS-Subscribed octets from the figures: TS 24.008 §10.5.6.5 figure 10.5.138
     * (octet 3 = spare 00 | delay | reliability, octet 4 = peak | spare 0 | precedence,
     * octet 5 = spare 000 | mean) and TS 29.002 §7.6.3.47 {@code SIZE (3)}.
     */
    @Test
    void validQosSubscribedOctetsAreAccepted() {
        assertNull(HlrSubscriberData.qosSubscribedProblem("000000"));
        // delay class 1, reliability 011, peak 9, precedence 2, mean 31 (best effort)
        assertNull(HlrSubscriberData.qosSubscribedProblem("0B921F"));
        // delay class 2, reliability 011, peak 5, precedence 2, mean 4
        assertNull(HlrSubscriberData.qosSubscribedProblem("135204"));
    }

    @Test
    void malformedQosSubscribedLengthIsRejected() {
        assertTrue(HlrSubscriberData.qosSubscribedProblem("0B92").contains("3 octets"));
        assertTrue(HlrSubscriberData.qosSubscribedProblem("0B921F00").contains("3 octets"));
        assertTrue(HlrSubscriberData.qosSubscribedProblem("0B921").contains("octet string"));
        assertTrue(HlrSubscriberData.qosSubscribedProblem("ZZZZZZ").contains("octet string"));
        assertTrue(HlrSubscriberData.qosSubscribedProblem(null).contains("missing"));
    }

    @Test
    void reservedFieldsAndClassesOfQosSubscribedAreRejected() {
        // Octet 3 bits 8-7 are spare and shall be 0.
        assertTrue(HlrSubscriberData.qosSubscribedProblem("4B921F").contains("octet 3 bits 8-7"));
        // Octet 4 bit 4 is spare and shall be 0.
        assertTrue(HlrSubscriberData.qosSubscribedProblem("0B9A1F").contains("octet 4 bit 4"));
        // Octet 5 bits 8-6 are spare and shall be 0.
        assertTrue(HlrSubscriberData.qosSubscribedProblem("0B92FF").contains("octet 5 bits 8-6"));
        // Reserved class values of table 10.5.156.
        assertTrue(HlrSubscriberData.qosSubscribedProblem("3B921F").contains("Delay class 111"));
        assertTrue(HlrSubscriberData.qosSubscribedProblem("0F921F").contains("Reliability class 111"));
        assertTrue(HlrSubscriberData.qosSubscribedProblem("0B971F").contains("Precedence class 111"));
        assertTrue(HlrSubscriberData.qosSubscribedProblem("0BF21F").contains("Peak throughput 1111"));
        assertTrue(HlrSubscriberData.qosSubscribedProblem("0B921E").contains("Mean throughput 11110"));
    }

    @Test
    void invalidQosIsExcludedFromTheContextsButValidOnesAreKept() {
        Imsi imsi = new Imsi("001010000000001");
        SubscriberRecord rec = new SubscriberRecord(new SubscriberProfile(imsi, "1234567890", true,
                new PlmnId("001", "01"), List.of(ApnConfig.internet()), "internet",
                QosProfile.pilotDefault(), 0), 0);
        HlrSubscriberData ps = HlrSubscriberData.from(rec,
                new HlrRepository.Subscription(null, null, true),
                List.of(new HlrRepository.ApnMapData("bad", "IPV4", 0, "21", "0B921F00"),
                        new HlrRepository.ApnMapData("good", "IPV4", 0, "21", "0B921F")), true);
        assertEquals(1, ps.gprsContexts().size());
        assertEquals("good", ps.gprsContexts().get(0).apn());
        assertEquals("0B921F", ps.gprsContexts().get(0).qosSubscribedHex());
    }

    private static List<String> concat(List<HlrSubscriberData> segments) {
        List<String> out = new ArrayList<>();
        for (HlrSubscriberData s : segments) {
            out.addAll(s.teleservices());
        }
        return out;
    }
}
