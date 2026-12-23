package et.elisa.ims.rx;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.microjainslee.ra.diameter.avp.DiameterAvp;
import com.microjainslee.ra.diameter.command.SendDiameterRequest;
import com.microjainslee.ra.diameter.events.DiameterAnswerEvent;
import com.microjainslee.ra.diameter.events.DiameterRequestEvent;
import java.net.InetAddress;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Typed Rx command shapes (3GPP TS 29.214 §§5.3, 5.6). */
class RxCodecTest {

    private static final long RX = RxCodec.RX_APPLICATION_ID;

    private static DiameterAvp mcd() {
        return DiameterAvp.grouped3gpp(RxCodec.MEDIA_COMPONENT_DESCRIPTION, List.of(
                DiameterAvp.u32(RxCodec.MEDIA_COMPONENT_NUMBER, RxCodec.VENDOR_3GPP, 1, true),
                DiameterAvp.enum32(RxCodec.MEDIA_TYPE, RxCodec.VENDOR_3GPP,
                        RxCodec.MEDIA_TYPE_AUDIO, true)));
    }

    private static DiameterAvp baseU32(int code, long value) {
        return DiameterAvp.u32(code, 0L, value, true);
    }

    private static DiameterAvp child(List<DiameterAvp> avps, int code) {
        for (DiameterAvp a : avps) {
            if (a.code() == code) {
                return a;
            }
        }
        return null;
    }

    private static List<DiameterAvp> children(DiameterAvp avp) {
        return avp.children() == null ? List.of() : avp.children();
    }

    @Test
    void aarCarriesMandatoryRxAvpsTyped() throws Exception {
        SendDiameterRequest aar = RxCodec.aar("rx-1", InetAddress.getByName("10.65.0.2"),
                RxRequestType.INITIAL, List.of(mcd()), "pcrf.ims.lab", "ims.lab");

        assertEquals(RX, aar.applicationId());
        assertEquals(RxCodec.AAR, aar.commandCode());
        assertEquals("pcrf.ims.lab", aar.destinationHost());
        assertEquals("ims.lab", aar.destinationRealm());
        List<DiameterAvp> wire = aar.avpsStructured();
        assertEquals(RX, child(wire, RxCodec.AUTH_APPLICATION_ID).asUnsigned32());
        assertEquals(RxCodec.NO_STATE_MAINTAINED,
                child(wire, RxCodec.AUTH_SESSION_STATE).asUnsigned32());
        assertEquals(RxCodec.FINAL_SERVICE_INFORMATION,
                child(wire, RxCodec.SERVICE_INFO_STATUS).asUnsigned32());
        assertEquals(2, wire.stream().filter(a -> a.code() == RxCodec.SPECIFIC_ACTION).count());
        DiameterAvp requestType = child(wire, RxCodec.RX_REQUEST_TYPE);
        assertEquals(RxCodec.VENDOR_3GPP, requestType.vendorId());
        assertFalse(requestType.mandatory(), "TS 29.214 Table 5.3.0.1: Rx-Request-Type M-bit clear");
        assertEquals(RxRequestType.INITIAL.wireValue(), requestType.asUnsigned32());
    }

    @Test
    void ipv6UeAddressUsesRfc3162FullPrefixOctets() throws Exception {
        InetAddress v6 = InetAddress.getByName("2001:db8::1");
        SendDiameterRequest aar = RxCodec.aar("rx-1", v6, RxRequestType.INITIAL,
                List.of(mcd()), "pcrf.ims.lab", "ims.lab");
        DiameterAvp prefix = child(aar.avpsStructured(), RxCodec.FRAMED_IPV6_PREFIX);
        assertEquals(0L, prefix.vendorId());
        assertTrue(prefix.mandatory());
        assertArrayEquals(new byte[]{0, (byte) 128, 0x20, 0x01, 0x0d, (byte) 0xb8,
                        0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1}, prefix.asOctets());
        assertEquals(null, child(aar.avpsStructured(), RxCodec.FRAMED_IP_ADDRESS));
    }

    @Test
    void strCarriesTerminationCause() throws Exception {
        SendDiameterRequest str = RxCodec.str("rx-1", "pcrf.ims.lab", "ims.lab");
        assertEquals(RxCodec.STR, str.commandCode());
        assertEquals(RxCodec.DIAMETER_LOGOUT,
                child(str.avpsStructured(), RxCodec.TERMINATION_CAUSE).asUnsigned32());
        assertEquals(RX, child(str.avpsStructured(), RxCodec.AUTH_APPLICATION_ID).asUnsigned32());
    }

    @Test
    void aaaIsParsedWithAuthApplicationId() throws Exception {
        DiameterAnswerEvent event = new DiameterAnswerEvent("rx-1", RX, RxCodec.AAA, 2001L,
                7L, 8L, "pcrf.ims.lab", "ims.lab", Map.of(),
                List.of(baseU32(RxCodec.AUTH_APPLICATION_ID, RX),
                        DiameterAvp.enum32(RxCodec.AUTH_SESSION_STATE, 0L,
                                RxCodec.NO_STATE_MAINTAINED, true)));

        RxCodec.RxAnswer answer = RxCodec.parseAaa(event);

        assertTrue(answer.successful());
        assertEquals(2001L, answer.resultCode());
    }

    @Test
    void aaaExperimentalResultIsParsed() throws Exception {
        DiameterAvp experimental = DiameterAvp.grouped(RxCodec.EXPERIMENTAL_RESULT, 0L, true, List.of(
                DiameterAvp.u32(RxCodec.VENDOR_ID, 0L, RxCodec.VENDOR_3GPP, true),
                DiameterAvp.u32(RxCodec.EXPERIMENTAL_RESULT_CODE, 0L, 5065L, true)));
        DiameterAnswerEvent event = new DiameterAnswerEvent("rx-1", RX, RxCodec.AAA, 0L,
                7L, 8L, "pcrf.ims.lab", "ims.lab", Map.of(),
                List.of(baseU32(RxCodec.AUTH_APPLICATION_ID, RX), experimental));

        RxCodec.RxAnswer answer = RxCodec.parseAaa(event);

        assertFalse(answer.successful());
        assertEquals(5065L, answer.resultCode());
    }

    @Test
    void aaaWithoutAuthApplicationIdIsRefused() {
        DiameterAnswerEvent event = new DiameterAnswerEvent("rx-1", RX, RxCodec.AAA, 2001L,
                7L, 8L, "pcrf.ims.lab", "ims.lab", Map.of(), List.of());
        assertThrows(RxProtocolException.class, () -> RxCodec.parseAaa(event));
    }

    @Test
    void asrIsParsedWithMandatoryAbortCause() throws Exception {
        DiameterRequestEvent event = new DiameterRequestEvent("rx-1", RX, RxCodec.ASR,
                7L, 8L, "pcrf.ims.lab", "ims.lab", "pcscf.ims.lab", "ims.lab", Map.of(),
                List.of(baseU32(RxCodec.AUTH_APPLICATION_ID, RX),
                        DiameterAvp.enum32(RxCodec.ABORT_CAUSE, RxCodec.VENDOR_3GPP, 0L, true)));

        RxCodec.RxAsr asr = RxCodec.parseAsr(event);

        assertEquals(0, asr.abortCause());
        assertEquals(7L, asr.hopByHopId());
    }

    @Test
    void asrWithoutAbortCauseIsRefused() {
        DiameterRequestEvent event = new DiameterRequestEvent("rx-1", RX, RxCodec.ASR,
                7L, 8L, "pcrf.ims.lab", "ims.lab", "pcscf.ims.lab", "ims.lab", Map.of(),
                List.of(baseU32(RxCodec.AUTH_APPLICATION_ID, RX)));
        assertThrows(RxProtocolException.class, () -> RxCodec.parseAsr(event));
    }

    @Test
    void rarKeepsEverySpecificAction() throws Exception {
        DiameterRequestEvent event = new DiameterRequestEvent("rx-1", RX, RxCodec.RAR,
                7L, 8L, "pcrf.ims.lab", "ims.lab", "pcscf.ims.lab", "ims.lab", Map.of(),
                List.of(baseU32(RxCodec.AUTH_APPLICATION_ID, RX),
                        DiameterAvp.enum32(RxCodec.SPECIFIC_ACTION, RxCodec.VENDOR_3GPP, 1L, true),
                        DiameterAvp.enum32(RxCodec.SPECIFIC_ACTION, RxCodec.VENDOR_3GPP, 2L, true)));

        RxCodec.RxRar rar = RxCodec.parseRar(event);

        assertEquals(List.of(1, 2), rar.specificActions());
    }

    @Test
    void duplicateSingleAvpIsRefused() {
        DiameterAnswerEvent event = new DiameterAnswerEvent("rx-1", RX, RxCodec.AAA, 2001L,
                7L, 8L, "pcrf.ims.lab", "ims.lab", Map.of(),
                List.of(baseU32(RxCodec.AUTH_APPLICATION_ID, RX),
                        baseU32(RxCodec.AUTH_APPLICATION_ID, RX)));
        assertThrows(RxProtocolException.class, () -> RxCodec.parseAaa(event));
    }
}
