package et.epc.up.linux;

import java.time.Instant;
import java.util.Objects;

/**
 * A URR report: {@code uplinkBytes}/{@code downlinkBytes} are the deltas since the last report,
 * not cumulative totals (TS 29.244 §7.5.8.3 Usage Report).
 */
public record LinuxUrrReport(UrrKey key,
                             long uplinkBytes,
                             long downlinkBytes,
                             long uplinkCumulativeBytes,
                             long downlinkCumulativeBytes,
                             Instant reportedAt) {

    public LinuxUrrReport {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(reportedAt, "reportedAt");
        if (uplinkBytes < 0 || downlinkBytes < 0
                || uplinkCumulativeBytes < 0 || downlinkCumulativeBytes < 0) {
            throw new IllegalArgumentException("byte counts must be non-negative");
        }
    }

    /** Total reported volume (both directions), for threshold trigger selection. */
    public long reportedBytes() {
        return uplinkBytes + downlinkBytes;
    }
}
