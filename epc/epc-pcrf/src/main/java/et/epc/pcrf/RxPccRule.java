package et.epc.pcrf;

import java.util.List;
import java.util.Objects;

/** Complete dynamic PCC rule derived from one Rx media subcomponent. */
public record RxPccRule(
        long mediaComponentNumber,
        long flowNumber,
        boolean rtcp,
        String name,
        int qci,
        int arpPriority,
        boolean preemptionCapable,
        boolean preemptionVulnerable,
        long mbrUlBps,
        long mbrDlBps,
        long gbrUlBps,
        long gbrDlBps,
        long flowStatus,
        List<RxFlow> flows,
        Long contentVersion) {

    public RxPccRule(long mediaComponentNumber, long flowNumber, boolean rtcp, String name,
                     int qci, int arpPriority, boolean preemptionCapable,
                     boolean preemptionVulnerable, long mbrUlBps, long mbrDlBps,
                     long gbrUlBps, long gbrDlBps, long flowStatus, List<RxFlow> flows) {
        this(mediaComponentNumber, flowNumber, rtcp, name, qci, arpPriority,
                preemptionCapable, preemptionVulnerable, mbrUlBps, mbrDlBps,
                gbrUlBps, gbrDlBps, flowStatus, flows, null);
    }

    public RxPccRule {
        Objects.requireNonNull(name);
        flows = flows == null ? List.of() : List.copyOf(flows);
        if (name.isBlank() || flows.size() > 2) {
            throw new IllegalArgumentException("a dynamic rule needs a name and at most UL/DL filters");
        }
        if (qci < 1 || qci > 255 || arpPriority < 1 || arpPriority > 15) {
            throw new IllegalArgumentException("invalid dynamic QoS");
        }
        if (mbrUlBps <= 0 || mbrDlBps <= 0 || gbrUlBps <= 0 || gbrDlBps <= 0) {
            throw new IllegalArgumentException("dynamic media bandwidth must be positive");
        }
        if (flowStatus < 0 || flowStatus > 3) {
            throw new IllegalArgumentException("REMOVED is not a Gx Flow-Status");
        }
    }
}
