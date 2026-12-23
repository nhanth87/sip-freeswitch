package et.epc.up.linux;

import com.microjainslee.ra.pfcp.PfcpUrr;
import java.util.Objects;

/**
 * PFCP session context of a URR: the owning session/URR identity plus the reporting triggers and
 * thresholds decoded from Create/Update URR (TS 29.244 §7.5.2.4 and §7.5.4.4).
 */
public record LinuxUrrSpec(UrrKey key, int reportingTriggers, long volumeThresholdBytes,
                           int timeThresholdSeconds, int measurementPeriodSeconds) {

    public LinuxUrrSpec {
        Objects.requireNonNull(key, "key");
        if (volumeThresholdBytes < 0) {
            throw new IllegalArgumentException("volumeThresholdBytes must be non-negative");
        }
        if (timeThresholdSeconds < 0) {
            throw new IllegalArgumentException("timeThresholdSeconds must be non-negative");
        }
        if (measurementPeriodSeconds < 0) {
            throw new IllegalArgumentException("measurementPeriodSeconds must be non-negative");
        }
    }

    public LinuxUrrSpec(UrrKey key, int reportingTriggers, long volumeThresholdBytes,
                        int timeThresholdSeconds) {
        this(key, reportingTriggers, volumeThresholdBytes, timeThresholdSeconds, 0);
    }

    /** Session context from a decoded Create URR IE. */
    public static LinuxUrrSpec of(UrrKey key, PfcpUrr urr) {
        Objects.requireNonNull(urr, "urr");
        if ((urr.reportingTriggers() & com.microjainslee.ra.pfcp.PfcpIe.UT_PERIO) != 0
                && urr.measurementPeriod() <= 0) {
            throw new IllegalArgumentException("PERIO requires a positive Measurement Period "
                    + "(TS 29.244 Table 7.5.9.2-1 :9125)");
        }
        return new LinuxUrrSpec(key, urr.reportingTriggers(), urr.volumeThresholdBytes(),
                urr.timeThresholdSeconds(), urr.measurementPeriod());
    }

    public long seid() {
        return key.seid();
    }

    public int urrId() {
        return key.urrId();
    }
}
