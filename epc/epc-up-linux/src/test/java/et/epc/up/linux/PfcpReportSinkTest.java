package et.epc.up.linux;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.microjainslee.api.OutboundCommand;
import com.microjainslee.api.RaCommandPort;
import com.microjainslee.ra.pfcp.PfcpIe;
import com.microjainslee.ra.pfcp.PfcpMessageType;
import com.microjainslee.ra.pfcp.PfcpSessionState;
import com.microjainslee.ra.pfcp.PfcpUsageReport;
import com.microjainslee.ra.pfcp.command.SendPfcpMessage;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Session Reports go to the CP peer that owns the session, never a fixed address. */
class PfcpReportSinkTest {

    private static final InetSocketAddress CP = new InetSocketAddress("192.0.2.20", 8805);

    private final List<OutboundCommand> sent = new ArrayList<>();
    private final RaCommandPort port = sent::add;
    private final UpfSessionTable sessions = new UpfSessionTable();

    @Test
    void reportGoesToTheOwningPeer() {
        sessions.put(9L, PfcpSessionState.empty(), CP);
        PfcpReportSink sink = new PfcpReportSink(port, sessions);

        sink.report(9L, List.of(new PfcpUsageReport(5, PfcpIe.UT_PERIO, 100L, 40L, 0)));

        SendPfcpMessage report = (SendPfcpMessage) sent.get(0);
        assertEquals(CP, report.peer());
        assertEquals(PfcpMessageType.SESSION_REPORT_REQUEST, report.message().type());
        assertEquals(9L, report.message().seid());
        assertTrue(report.message().ies().stream().anyMatch(ie ->
                ie.type() == PfcpIe.REPORT_TYPE && ie.value()[0] == PfcpIe.REPORT_TYPE_USAR));
        assertTrue(report.message().ies().stream().anyMatch(ie ->
                ie.type() == PfcpIe.USAGE_REPORT_SRR));
    }

    @Test
    void unknownSessionIsDroppedNotSentToAFixedPeer() {
        PfcpReportSink sink = new PfcpReportSink(port, sessions);

        sink.report(9L, List.of(new PfcpUsageReport(5, PfcpIe.UT_PERIO, 1L, 0L, 0)));

        assertTrue(sent.isEmpty());
    }
}
