package et.epc.up.linux;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * {@link UrrCounterSampler} backed by the epc-upd {@code STATS} reply: one entry per (SEID,
 * URR-ID) with uplink and downlink inner IP bytes counted separately.
 */
public final class UpdStatsSampler implements UrrCounterSampler {

    private final UpdClient upd;

    public UpdStatsSampler(UpdClient upd) {
        this.upd = Objects.requireNonNull(upd, "upd");
    }

    @Override
    public Map<UrrKey, UrrSample> sample() {
        Map<UrrKey, UrrSample> out = new LinkedHashMap<>();
        for (UpdStatsEntry entry : upd.stats()) {
            out.put(entry.key(), new UrrSample(entry.uplinkBytes(), entry.downlinkBytes()));
        }
        return Map.copyOf(out);
    }
}
