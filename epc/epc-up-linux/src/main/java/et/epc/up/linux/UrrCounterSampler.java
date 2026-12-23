package et.epc.up.linux;

import java.util.Map;

/**
 * Samples cumulative per-URR byte counters from the user-plane dataplane (the epc-upd STATS
 * reply today), per direction. {@link UrrPoller} derives deltas between successive samples and
 * feeds them into {@link LinuxUrrRegistry}. Runs off the forwarding path only.
 */
@FunctionalInterface
public interface UrrCounterSampler {

    /**
     * Cumulative byte counters keyed by {@link UrrKey}. Samplers omit URRs that are not
     * registered; a sampler failure is thrown, never hidden as an empty sample.
     */
    Map<UrrKey, UrrSample> sample();
}
