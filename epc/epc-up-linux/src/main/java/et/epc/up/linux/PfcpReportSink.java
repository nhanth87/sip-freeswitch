package et.epc.up.linux;

import com.microjainslee.api.RaCommandPort;
import com.microjainslee.ra.pfcp.PfcpIe;
import com.microjainslee.ra.pfcp.PfcpIes;
import com.microjainslee.ra.pfcp.PfcpMessage;
import com.microjainslee.ra.pfcp.PfcpUsageReport;
import com.microjainslee.ra.pfcp.command.SendPfcpMessage;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * Default {@link ReportSink}: PFCP Session Report Request carrying the encoded usage reports,
 * sent through the {@code pfcp-ra} command port to the CP peer that owns the session
 * ({@link UpfSessionTable#peer(long)}), never to a fixed configured address.
 */
public final class PfcpReportSink implements ReportSink {

    private static final Logger LOG = LogManager.getLogger(PfcpReportSink.class);

    private final RaCommandPort pfcpRa;
    private final UpfSessionTable sessions;
    private final AtomicInteger sequence = new AtomicInteger(1);

    public PfcpReportSink(RaCommandPort pfcpRa, UpfSessionTable sessions) {
        this.pfcpRa = Objects.requireNonNull(pfcpRa, "pfcpRa");
        this.sessions = Objects.requireNonNull(sessions, "sessions");
    }

    @Override
    public void report(long seid, List<PfcpUsageReport> reports) {
        if (reports == null || reports.isEmpty()) {
            return;
        }
        InetSocketAddress peer = sessions.peer(seid);
        if (peer == null) {
            LOG.warn("usage report for unknown seid={} dropped (no CP peer)", seid);
            return;
        }
        List<PfcpIe> ies = new ArrayList<>(reports.size() + 1);
        ies.add(PfcpIes.reportType(PfcpIe.REPORT_TYPE_USAR));
        for (PfcpUsageReport report : reports) {
            ies.add(PfcpIes.usageReport(PfcpIe.USAGE_REPORT_SRR, report));
        }
        int seq = sequence.getAndIncrement() & 0xff_ffff;
        PfcpMessage message = PfcpMessage.sessionReportRequest(seid, seq, ies);
        pfcpRa.sendCommand(new SendPfcpMessage(message, peer));
    }
}
