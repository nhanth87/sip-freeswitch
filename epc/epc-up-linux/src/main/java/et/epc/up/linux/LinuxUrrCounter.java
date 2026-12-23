package et.epc.up.linux;

import java.time.Instant;
import java.util.concurrent.atomic.AtomicLong;

/** Mutable per-URR counter state; only {@link LinuxUrrRegistry} mutates it. */
final class LinuxUrrCounter {

    private final UrrKey key;
    private final AtomicLong uplinkCumulative = new AtomicLong();
    private final AtomicLong downlinkCumulative = new AtomicLong();
    private final AtomicLong uplinkBaseline = new AtomicLong();
    private final AtomicLong downlinkBaseline = new AtomicLong();
    private volatile Instant sampledAt = Instant.now();

    LinuxUrrCounter(UrrKey key, long uplinkBaseline, long downlinkBaseline) {
        this.key = key;
        this.uplinkBaseline.set(uplinkBaseline);
        this.downlinkBaseline.set(downlinkBaseline);
        this.uplinkCumulative.set(uplinkBaseline);
        this.downlinkCumulative.set(downlinkBaseline);
    }

    void add(long uplink, long downlink) {
        if (uplink < 0 || downlink < 0) {
            throw new IllegalArgumentException("byte counts must be non-negative");
        }
        uplinkCumulative.addAndGet(uplink);
        downlinkCumulative.addAndGet(downlink);
        sampledAt = Instant.now();
    }

    LinuxUrrUsage snapshot() {
        return new LinuxUrrUsage(key, uplinkCumulative.get(), downlinkCumulative.get(),
                uplinkBaseline.get(), downlinkBaseline.get(), sampledAt);
    }

    LinuxUrrReport poll() {
        long ul = uplinkCumulative.get();
        long dl = downlinkCumulative.get();
        long dUl = ul - uplinkBaseline.getAndSet(ul);
        long dDl = dl - downlinkBaseline.getAndSet(dl);
        return new LinuxUrrReport(key, dUl, dDl, ul, dl, Instant.now());
    }

    /** Advance the baseline to the current cumulative: the pending delta is reported. */
    void commit() {
        uplinkBaseline.set(uplinkCumulative.get());
        downlinkBaseline.set(downlinkCumulative.get());
    }

    UrrKey key() {
        return key;
    }

    long uplinkBaseline() {
        return uplinkBaseline.get();
    }

    long downlinkBaseline() {
        return downlinkBaseline.get();
    }
}
