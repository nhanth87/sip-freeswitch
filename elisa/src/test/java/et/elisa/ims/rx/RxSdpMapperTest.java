package et.elisa.ims.rx;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.microjainslee.ra.diameter.avp.DiameterAvp;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;

/** SDP offer/answer to Media-Component-Description (3GPP TS 29.214 Annex A.1). */
class RxSdpMapperTest {

    private static final String OFFER = """
            v=0
            o=- 1 1 IN IP4 10.65.0.2
            s=-
            c=IN IP4 10.65.0.2
            t=0 0
            m=audio 5000 RTP/AVP 0
            a=sendrecv
            b=AS:64
            """;

    private static final String ANSWER = """
            v=0
            o=- 2 2 IN IP4 10.66.0.5
            s=-
            c=IN IP4 10.66.0.5
            t=0 0
            m=audio 6000 RTP/AVP 0
            a=sendrecv
            b=AS:64
            """;

    private static List<DiameterAvp> map(String offer, String answer) throws RxProtocolException {
        return RxSdpMapper.mapFinalServiceInformation(offer, answer,
                RxSdpSource.UPLINK, RxSdpSource.DOWNLINK);
    }

    private static DiameterAvp child(List<DiameterAvp> avps, int code) {
        for (DiameterAvp avp : avps) {
            if (avp.code() == code) {
                return avp;
            }
        }
        return null;
    }

    private static List<DiameterAvp> children(DiameterAvp avp) {
        return avp.children() == null ? List.of() : avp.children();
    }

    private static List<DiameterAvp> all(List<DiameterAvp> avps, int code) {
        return avps.stream().filter(a -> a.code() == code).toList();
    }

    @Test
    void audioOfferAnswerMapsRtpAndRtcpSubComponents() throws Exception {
        List<DiameterAvp> mcds = map(OFFER, ANSWER);

        assertEquals(1, mcds.size());
        DiameterAvp mcd = mcds.getFirst();
        assertEquals(RxCodec.MEDIA_COMPONENT_DESCRIPTION, mcd.code());
        assertEquals(RxCodec.VENDOR_3GPP, mcd.vendorId());
        assertTrue(mcd.mandatory());
        List<DiameterAvp> body = children(mcd);
        assertEquals(1L, child(body, RxCodec.MEDIA_COMPONENT_NUMBER).asUnsigned32());
        assertEquals(RxCodec.MEDIA_TYPE_AUDIO, child(body, RxCodec.MEDIA_TYPE).asUnsigned32());
        assertEquals(64_000L, child(body, RxCodec.MAX_REQUESTED_BANDWIDTH_UL).asUnsigned32());
        assertEquals(64_000L, child(body, RxCodec.MAX_REQUESTED_BANDWIDTH_DL).asUnsigned32());
        assertEquals(RxCodec.FLOW_STATUS_ENABLED, child(body, RxCodec.FLOW_STATUS).asUnsigned32());
        assertEquals(2, all(body, RxCodec.MEDIA_SUB_COMPONENT).size());

        List<DiameterAvp> subs = all(body, RxCodec.MEDIA_SUB_COMPONENT);
        assertEquals(1L, child(children(subs.get(0)), RxCodec.FLOW_NUMBER).asUnsigned32());
        List<DiameterAvp> rtcp = children(subs.get(1));
        assertEquals(RxCodec.FLOW_USAGE_RTCP, child(rtcp, RxCodec.FLOW_USAGE).asUnsigned32());
        // TS 29.213 §6.2 Table 6.2.2: Flow-Status and bandwidth are not supplied in the MSC.
        assertEquals(null, child(rtcp, RxCodec.FLOW_STATUS));
        assertEquals(null, child(rtcp, RxCodec.MAX_REQUESTED_BANDWIDTH_UL));

        List<DiameterAvp> codec = all(body, RxCodec.CODEC_DATA);
        assertEquals(2, codec.size());
        String first = new String(codec.get(0).asOctets(), StandardCharsets.US_ASCII);
        String second = new String(codec.get(1).asOctets(), StandardCharsets.US_ASCII);
        assertTrue(first.startsWith("uplink\noffer\n"));
        assertTrue(second.startsWith("downlink\nanswer\n"));
    }

    @Test
    void flowStatusFollowsTheAnswerDirection() throws Exception {
        String sendonly = ANSWER.replace("a=sendrecv", "a=sendonly");
        DiameterAvp mcd = map(OFFER, sendonly).getFirst();
        assertEquals(RxCodec.FLOW_STATUS_ENABLED_DOWNLINK,
                child(children(mcd), RxCodec.FLOW_STATUS).asUnsigned32());
    }

    @Test
    void missingAsBandwidthIsRefusedNotGuessed() {
        String noBandwidth = OFFER.replace("b=AS:64\n", "");
        RxProtocolException e = assertThrows(RxProtocolException.class,
                () -> map(noBandwidth, ANSWER));
        assertTrue(e.getMessage().contains("b=AS"));
    }

    @Test
    void flowDescriptionsFollowTheAnswerDirectionExceptForRtcp() throws Exception {
        String sendonly = ANSWER.replace("a=sendrecv", "a=sendonly");
        DiameterAvp mcd = map(OFFER, sendonly).getFirst();
        List<DiameterAvp> subs = all(children(mcd), RxCodec.MEDIA_SUB_COMPONENT);

        // The answer comes from the network (UE terminated): sendonly means the network
        // sends, so only the downlink ("out") filter is supplied for the RTP flow.
        List<DiameterAvp> rtp = children(subs.get(0));
        assertEquals(1, all(rtp, RxCodec.FLOW_DESCRIPTION).size());
        assertTrue(new String(all(rtp, RxCodec.FLOW_DESCRIPTION).getFirst().asOctets(),
                StandardCharsets.US_ASCII).startsWith("permit out "));
        // TS 29.213 §6.2 Table 6.2.2: RTCP always gets both directions.
        assertEquals(2, all(children(subs.get(1)), RxCodec.FLOW_DESCRIPTION).size());
    }

    @Test
    void negotiatedRtcpMuxUsesOneEnabledBidirectionalFlowAndClauseBandwidth() throws Exception {
        String mux = OFFER + "a=rtcp-mux\n";
        String muxAnswer = ANSWER + "a=rtcp-mux\n";
        DiameterAvp mcd = map(mux, muxAnswer).getFirst();
        List<DiameterAvp> body = children(mcd);
        assertEquals(1, all(body, RxCodec.MEDIA_SUB_COMPONENT).size());
        assertEquals(RxCodec.FLOW_STATUS_ENABLED,
                child(body, RxCodec.FLOW_STATUS).asUnsigned32());
        assertEquals(67_200L, child(body, RxCodec.MAX_REQUESTED_BANDWIDTH_UL).asUnsigned32());
        List<DiameterAvp> sub = children(all(body, RxCodec.MEDIA_SUB_COMPONENT).getFirst());
        assertEquals(2, all(sub, RxCodec.FLOW_DESCRIPTION).size());
        // TS 29.213 §6.2 Table 6.2.2 line 6800: source ports are not supplied for UDP.
        assertEquals("permit in udp from 10.65.0.2 to 10.66.0.5 6000",
                new String(all(sub, RxCodec.FLOW_DESCRIPTION).getFirst().asOctets(), StandardCharsets.US_ASCII));
        assertEquals(null, child(sub, RxCodec.FLOW_USAGE));
    }

    /**
     * TS 29.213 §6.2 Table 6.2.1: b=AS is kbit/s and is multiplied by 1000, while b=RR/b=RS
     * are already bit/s and are added as they are.
     */
    @Test
    void muxAddsSenderAndReceiverReportBandwidthWhenPresent() throws Exception {
        String offer = OFFER.replace("b=AS:64", "b=AS:64\nb=RR:3\nb=RS:5") + "a=rtcp-mux\n";
        String answer = ANSWER.replace("b=AS:64", "b=AS:64\nb=RR:3\nb=RS:5") + "a=rtcp-mux\n";
        DiameterAvp mcd = map(offer, answer).getFirst();
        List<DiameterAvp> body = children(mcd);
        assertEquals(64_008L, child(body, RxCodec.MAX_REQUESTED_BANDWIDTH_UL).asUnsigned32());
        assertEquals(64_008L, child(body, RxCodec.MAX_REQUESTED_BANDWIDTH_DL).asUnsigned32());
        assertEquals(3L, child(body, RxCodec.RR_BANDWIDTH).asUnsigned32());
        assertEquals(5L, child(body, RxCodec.RS_BANDWIDTH).asUnsigned32());
    }

    /**
     * TS 29.214 Annex A.1 lines 4863-4869: an IPv6 source address in a Flow-Description is
     * the 64-bit prefix of the SDP address, never the full /128 address.
     */
    @Test
    void ipv6FlowFilterSourcesUseTheSixtyFourBitPrefix() throws Exception {
        String offer = OFFER.replace("IP4 10.65.0.2", "IP6 2001:db8:aaaa:bbbb:cccc:dddd:eeee:1")
                .replace("o=- 1 1", "o=- 1 1");
        String answer = ANSWER.replace("IP4 10.66.0.5", "IP6 2001:db8:1111:2222:3333:4444:5555:2");
        DiameterAvp mcd = map(offer, answer).getFirst();
        List<DiameterAvp> rtp = children(all(children(mcd), RxCodec.MEDIA_SUB_COMPONENT)
                .getFirst());
        List<String> filters = all(rtp, RxCodec.FLOW_DESCRIPTION).stream()
                .map(a -> new String(a.asOctets(), StandardCharsets.US_ASCII)).toList();

        assertEquals(List.of(
                "permit in udp from 2001:db8:aaaa:bbbb:0:0:0:0 to 2001:db8:1111:2222:3333:4444:5555:2 6000",
                "permit out udp from 2001:db8:1111:2222:0:0:0:0 to 2001:db8:aaaa:bbbb:cccc:dddd:eeee:1 5000"),
                filters);
    }

    @Test
    void videoMediaIsPreservedAsVideo() throws Exception {
        String video = OFFER.replace("m=audio", "m=video");
        String videoAnswer = ANSWER.replace("m=audio", "m=video");
        DiameterAvp mcd = map(video, videoAnswer).getFirst();
        assertEquals(1L, child(children(mcd), RxCodec.MEDIA_TYPE).asUnsigned32());
    }

    @Test
    void unsupportedMediaIsRefusedNotRelabelled() {
        String data = OFFER.replace("m=audio", "m=application");
        assertThrows(RxProtocolException.class, () -> map(data, ANSWER));
    }

    @Test
    void operatorDefaultBandwidthIsUsedOnlyWhenNoAsIsPresent() throws Exception {
        String noBandwidthOffer = OFFER.replace("b=AS:64\n", "");
        String noBandwidthAnswer = ANSWER.replace("b=AS:64\n", "");
        DiameterAvp mcd = RxSdpMapper.mapFinalServiceInformation(
                noBandwidthOffer, noBandwidthAnswer,
                RxSdpSource.UPLINK, RxSdpSource.DOWNLINK, 12_000L).getFirst();
        assertEquals(12_000L, child(children(mcd),
                RxCodec.MAX_REQUESTED_BANDWIDTH_UL).asUnsigned32());
        assertEquals(12_000L, child(children(mcd),
                RxCodec.MAX_REQUESTED_BANDWIDTH_DL).asUnsigned32());
    }

    @Test
    void tiasFallsBackToAsWhenTheReferencedConversionIsNotSupported() throws Exception {
        String offer = OFFER.replace("b=AS:64", "b=AS:64\nb=TIAS:32000");
        String answer = ANSWER.replace("b=AS:64", "b=AS:64\nb=TIAS:32000");
        DiameterAvp mcd = map(offer, answer).getFirst();
        assertEquals(64_000L,
                child(children(mcd), RxCodec.MAX_REQUESTED_BANDWIDTH_UL).asUnsigned32());
    }

    @Test
    void offerAndAnswerFromTheSameSideAreRefused() {
        assertThrows(RxProtocolException.class, () -> RxSdpMapper.mapFinalServiceInformation(
                OFFER, ANSWER, RxSdpSource.UPLINK, RxSdpSource.UPLINK));
    }

    @Test
    void codecDataForOneOrdinalIsTyped() throws Exception {
        DiameterAvp data = RxSdpMapper.codecData(OFFER, 1, RxSdpMapper.SdpRole.OFFER,
                RxSdpSource.UPLINK);
        assertNotNull(data);
        assertEquals(RxCodec.CODEC_DATA, data.code());
        assertEquals(RxCodec.VENDOR_3GPP, data.vendorId());
    }
}
