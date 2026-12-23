package et.epc.host;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.microjainslee.ra.diameter.command.SendDiameterAnswer;
import com.microjainslee.ra.diameter.events.DiameterRequestEvent;
import et.epc.pcef.sbbs.PcefSbb;
import et.epc.pcrf.sbbs.PcrfSbb;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Role ownership for the W12 Gx/Rx request route. */
class EpcDiameterRxRoutingTest {

    @Test
    void gxRarGoesToPcefNotPcrf() {
        PcrfSbb.$Concrete pcrf = new PcrfSbb.$Concrete();
        PcefSbb.$Concrete pcef = new PcefSbb.$Concrete();
        // The RAR names a live Gx session of this PCEF (the route decides who owns the RAR).
        pcef.pcef().startGxSession("route-test", new et.epc.api.Imsi("001010000000001"),
                "internet", null, 1L, 5);
        DiameterRequestEvent rar = request(PcrfSbb.GX, PcrfSbb.GX_RAR_CMD);

        SendDiameterAnswer answer = EpcBootstrap.routeDiameterRequest(pcrf, pcef, rar);

        // TS 29.212 §5.6.5: the PCEF answers the PCRF's RAR with RAA 2001.
        assertEquals(2001L, answer.resultCode());
        assertEquals(PcrfSbb.GX_RAR_CMD, answer.commandCode());
    }

    @Test
    void gxRarWithoutPcefIsNotHandledByPcrfRole() {
        SendDiameterAnswer answer = EpcBootstrap.routeDiameterRequest(
                new PcrfSbb.$Concrete(), null, request(PcrfSbb.GX, PcrfSbb.GX_RAR_CMD));

        assertEquals(3005L, answer.resultCode());
    }

    @Test
    void rxWithoutPcrfRoleFailsVisibly() {
        SendDiameterAnswer answer = EpcBootstrap.routeDiameterRequest(
                null, new PcefSbb.$Concrete(), request(PcrfSbb.RX, 265));

        assertEquals(3007L, answer.resultCode());
    }

    private static DiameterRequestEvent request(long applicationId, int commandCode) {
        return new DiameterRequestEvent("route-test", applicationId, commandCode, 11L, 12L,
                "peer.epc.lab", "epc.lab", "host.epc.lab", "epc.lab", Map.of());
    }
}
