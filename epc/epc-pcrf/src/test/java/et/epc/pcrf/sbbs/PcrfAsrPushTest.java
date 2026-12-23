package et.epc.pcrf.sbbs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.microjainslee.api.OutboundCommand;
import com.microjainslee.api.RaCommandPort;
import com.microjainslee.ra.diameter.avp.DiameterAvp;
import com.microjainslee.ra.diameter.command.SendDiameterRequest;
import et.epc.pcrf.GxHandler;
import et.epc.pcrf.PcrfService;
import et.epc.pcrf.RxHandler;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Server-initiated Rx push: PcrfSbb.fireAsr / fireRxRar emit typed SendDiameterRequest on diameter-ra. */
class PcrfAsrPushTest {

    private final List<OutboundCommand> sent = new ArrayList<>();
    private final RaCommandPort recordingPort = sent::add;
    private PcrfSbb.$Concrete sbb;

    @BeforeEach
    void setUp() throws Exception {
        sbb = new PcrfSbb.$Concrete(PcrfService.withHeapPolicy());
        inject(sbb, "diameterRa", recordingPort);
        sbb.setServerInitEnabled(true);
        sent.clear();
    }

    /** TS 29.214 §5.6.7: ASR carries Auth-Application-Id and the mandatory Abort-Cause. */
    @Test
    void asrEmitsRxAbortSessionRequestWithAbortCause() {
        sbb.fireAsr("af-1");

        SendDiameterRequest req = lastRequest();
        assertEquals(PcrfSbb.RX, req.applicationId());
        assertEquals(PcrfSbb.ASR_CMD, req.commandCode());
        assertEquals(274, req.commandCode());
        assertEquals("af-1", req.sessionId());
        DiameterAvp cause = child(req.avpsStructured(), RxHandler.ABORT_CAUSE);
        assertNotNull(cause, "Abort-Cause(500) is mandatory in ASR");
        assertEquals(GxHandler.VENDOR_3GPP, cause.vendorId());
        assertEquals(1L, cause.asUnsigned32());
        assertEquals(RxHandler.APP_ID,
                child(req.avpsStructured(), RxHandler.AUTH_APPLICATION_ID).asUnsigned32());
    }

    /** TS 29.214 §5.6.3: Rx RAR uses Specific-Action, not Re-Auth-Request-Type. */
    @Test
    void rxRarEmitsReAuthRequestWithSpecificAction() {
        sbb.fireRxRar("af-2");

        SendDiameterRequest req = lastRequest();
        assertEquals(PcrfSbb.RX, req.applicationId());
        assertEquals(PcrfSbb.RX_RAR_CMD, req.commandCode());
        assertNotNull(child(req.avpsStructured(), RxHandler.SPECIFIC_ACTION));
        assertEquals(null, child(req.avpsStructured(), RxHandler.RE_AUTH_REQUEST_TYPE));
        assertEquals(RxHandler.APP_ID,
                child(req.avpsStructured(), RxHandler.AUTH_APPLICATION_ID).asUnsigned32());
    }

    @Test
    void disabledServerInitDropsAsrPush() {
        sbb.setServerInitEnabled(false);
        sbb.fireAsr("af-3");
        assertTrue(sent.isEmpty());
    }

    @Test
    void unboundDiameterRaDropsAsrPush() throws Exception {
        inject(sbb, "diameterRa", null);
        sbb.fireAsr("af-4");
        assertTrue(sent.isEmpty());
    }

    private SendDiameterRequest lastRequest() {
        assertFalse(sent.isEmpty(), "expected an outbound SendDiameterRequest");
        return (SendDiameterRequest) sent.get(sent.size() - 1);
    }

    private static DiameterAvp child(List<DiameterAvp> avps, int code) {
        for (DiameterAvp avp : avps) {
            if (avp.code() == code) {
                return avp;
            }
        }
        return null;
    }

    private static void inject(Object target, String name, Object value) throws Exception {
        Field f = PcrfSbb.class.getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }
}
