package et.epc.up.linux;

import java.time.Instant;
import java.util.Objects;

/**
 * On-demand URR counter snapshot (PFCP Query URR, TS 29.244 §7.5.4.10): cumulative bytes per
 * direction plus the last reported baseline. Does not advance the baseline.
 */
public record LinuxUrrUsage(UrrKey key,
                            long uplinkCumulativeBytes,
                            long downlinkCumulativeBytes,
                            long uplinkBaselineBytes,
                            long downlinkBaselineBytes,
                            Instant sampledAt) {

    public LinuxUrrUsage {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(sampledAt, "sampledAt");
        if (uplinkCumulativeBytes < 0 || downlinkCumulativeBytes < 0
                || uplinkBaselineBytes < 0 || downlinkBaselineBytes < 0) {
            throw new IllegalArgumentException("byte counts must be non-negative");
        }
    }

    /** Uplink bytes accumulated since the last reported baseline. */
    public long deltaUplinkBytes() {
        return uplinkCumulativeBytes - uplinkBaselineBytes;
    }

    /** Downlink bytes accumulated since the last reported baseline. */
    public long deltaDownlinkBytes() {
        return downlinkCumulativeBytes - downlinkBaselineBytes;
    }
}
