package et.epc.up.linux;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.microjainslee.ra.pfcp.PfcpIe;
import com.microjainslee.ra.pfcp.PfcpUsageReport;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import org.junit.jupiter.api.Test;

/** Fake STATS sampler + sink: per-direction deltas, VOLTH trigger, PERIO gating, SEID keys. */
class UrrPollerTest {

    private static final class FakeSampler implements UrrCounterSampler {
        final Map<UrrKey, UrrSample> counters = new LinkedHashMap<>();

        @Override
        public Map<UrrKey, UrrSample> sample() {
            return Map.copyOf(counters);
        }
    }

    record Reported(long seid, List<PfcpUsageReport> reports) {}

    private static final class RecordingSink implements ReportSink {
        final List<Reported> reported = new ArrayList<>();

        @Override
        public void report(long seid, List<PfcpUsageReport> reports) {
            reported.add(new Reported(seid, List.copyOf(reports)));
        }
    }

    private static LinuxUrrSpec spec(UrrKey key, int triggers, long volumeThreshold) {
        return new LinuxUrrSpec(key, triggers, volumeThreshold, 0,
                (triggers & PfcpIe.UT_PERIO) == 0 ? 0 : 2);
    }

    private static final class FakeClock extends Clock {
        private Instant now = Instant.parse("2026-01-01T00:00:00Z");

        void advanceSeconds(long seconds) {
            now = now.plusSeconds(seconds);
        }

        @Override public ZoneId getZone() { return ZoneId.of("UTC"); }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
    }

    @Test
    void deltaReportingAcrossTicksCarriesBothDirections() {
        UrrKey key = new UrrKey(9, 1);
        LinuxUrrRegistry registry = new LinuxUrrRegistry(new HeapUrrDatastore());
        registry.create(key, spec(key, PfcpIe.UT_PERIO, 0));
        FakeSampler sampler = new FakeSampler();
        RecordingSink sink = new RecordingSink();
        FakeClock clock = new FakeClock();
        UrrPoller poller = new UrrPoller(registry, sampler, 1000, sink, clock);

        sampler.counters.put(key, new UrrSample(100, 40));
        poller.tick();
        assertEquals(0, sink.reported.size(), "PERIO does not fire before the Measurement Period");
        clock.advanceSeconds(2);
        sampler.counters.put(key, new UrrSample(250, 60));
        poller.tick();
        assertEquals(1, sink.reported.size());
        assertEquals(9L, sink.reported.get(0).seid());
        PfcpUsageReport first = sink.reported.get(0).reports().get(0);
        assertEquals(1, first.urrId());
        assertEquals(250L, first.uplinkVolume(), "periodic report carries accumulated UL since prior report");
        assertEquals(60L, first.downlinkVolume());
        assertEquals(PfcpIe.UT_PERIO, first.usageReportTrigger());

        sampler.counters.put(key, new UrrSample(300, 90));
        clock.advanceSeconds(2);
        poller.tick();
        assertEquals(2, sink.reported.size());
        assertEquals(50L, sink.reported.get(1).reports().get(0).uplinkVolume(),
                "second report carries only the uplink delta");
        assertEquals(30L, sink.reported.get(1).reports().get(0).downlinkVolume(),
                "second report carries only the downlink delta");
    }

    @Test
    void volthTriggerWhenThresholdExceeded() {
        UrrKey key = new UrrKey(9, 1);
        LinuxUrrRegistry registry = new LinuxUrrRegistry(new HeapUrrDatastore());
        registry.create(key, spec(key, PfcpIe.UT_VOLTH, 1000));
        FakeSampler sampler = new FakeSampler();
        RecordingSink sink = new RecordingSink();
        FakeClock clock = new FakeClock();
        UrrPoller poller = new UrrPoller(registry, sampler, 1000, sink, clock);

        sampler.counters.put(key, new UrrSample(900, 300));
        poller.tick();

        assertEquals(1, sink.reported.size());
        PfcpUsageReport report = sink.reported.get(0).reports().get(0);
        assertEquals(PfcpIe.UT_VOLTH, report.usageReportTrigger());
        assertEquals(900L, report.uplinkVolume());
        assertEquals(300L, report.downlinkVolume());
    }

    @Test
    void noReportUntilTheVolumeThresholdIsReached() {
        UrrKey key = new UrrKey(9, 1);
        LinuxUrrRegistry registry = new LinuxUrrRegistry(new HeapUrrDatastore());
        registry.create(key, spec(key, PfcpIe.UT_VOLTH, 1000));
        FakeSampler sampler = new FakeSampler();
        RecordingSink sink = new RecordingSink();
        UrrPoller poller = new UrrPoller(registry, sampler, 1000, sink);

        sampler.counters.put(key, new UrrSample(100, 0));
        poller.tick();
        assertEquals(0, sink.reported.size(), "100 bytes below the 1000-byte threshold accumulate");

        sampler.counters.put(key, new UrrSample(900, 100));
        poller.tick();
        assertEquals(1, sink.reported.size(), "the accumulated delta reaches the threshold");
        PfcpUsageReport report = sink.reported.get(0).reports().get(0);
        assertEquals(PfcpIe.UT_VOLTH, report.usageReportTrigger());
        assertEquals(900L, report.uplinkVolume());
        assertEquals(100L, report.downlinkVolume());

        poller.tick();
        assertEquals(1, sink.reported.size(), "zero delta + no PERIO trigger -> silent");
    }

    @Test
    void reportsGroupBySeidWithRepeatedUrrIds() {
        UrrKey session9 = new UrrKey(9, 1);
        UrrKey session10 = new UrrKey(10, 1);
        LinuxUrrRegistry registry = new LinuxUrrRegistry(new HeapUrrDatastore());
        registry.create(session9, spec(session9, PfcpIe.UT_PERIO, 0));
        registry.create(session10, spec(session10, PfcpIe.UT_PERIO, 0));
        FakeSampler sampler = new FakeSampler();
        RecordingSink sink = new RecordingSink();
        FakeClock clock = new FakeClock();
        UrrPoller poller = new UrrPoller(registry, sampler, 1000, sink, clock);

        sampler.counters.put(session9, new UrrSample(10, 1));
        sampler.counters.put(session10, new UrrSample(0, 20));
        poller.tick();
        assertEquals(0, sink.reported.size());
        clock.advanceSeconds(2);
        poller.tick();

        assertEquals(2, sink.reported.size(), "one Session Report per SEID, even with the same URR id");
        Reported nine = sink.reported.stream().filter(r -> r.seid() == 9).findFirst().orElseThrow();
        Reported ten = sink.reported.stream().filter(r -> r.seid() == 10).findFirst().orElseThrow();
        assertEquals(10L, nine.reports().get(0).uplinkVolume());
        assertEquals(1L, nine.reports().get(0).downlinkVolume());
        assertEquals(20L, ten.reports().get(0).downlinkVolume(), "downlink counted separately");
        assertEquals(0L, ten.reports().get(0).uplinkVolume());
    }

    @Test
    void restoredBaselineKeepsFirstPollDeltaCorrect() {
        UrrKey key = new UrrKey(9, 1);
        HeapUrrDatastore datastore = new HeapUrrDatastore();
        datastore.saveBaseline(LinuxUrrRegistry.uplinkStoreKey(key), 1000L);
        datastore.saveBaseline(LinuxUrrRegistry.downlinkStoreKey(key), 200L);
        LinuxUrrRegistry registry = new LinuxUrrRegistry(datastore);
        registry.create(key, spec(key, PfcpIe.UT_PERIO, 0));
        FakeSampler sampler = new FakeSampler();
        RecordingSink sink = new RecordingSink();
        FakeClock clock = new FakeClock();
        UrrPoller poller = new UrrPoller(registry, sampler, 1000, sink, clock);

        sampler.counters.put(key, new UrrSample(1300, 260));
        poller.tick();
        assertTrue(sink.reported.isEmpty(), "restored baseline still waits for PERIO");
        clock.advanceSeconds(2);
        poller.tick();

        assertEquals(300L, sink.reported.get(0).reports().get(0).uplinkVolume(),
                "restart reports only bytes beyond the persisted baseline");
        assertEquals(60L, sink.reported.get(0).reports().get(0).downlinkVolume());
    }

    @Test
    void daemonRestartResetsAreNotReportedNegativeOrDoubleCounted() {
        UrrKey key = new UrrKey(9, 1);
        LinuxUrrRegistry registry = new LinuxUrrRegistry(new HeapUrrDatastore());
        registry.create(key, spec(key, PfcpIe.UT_VOLTH, 20));
        FakeSampler sampler = new FakeSampler();
        RecordingSink sink = new RecordingSink();
        UrrPoller poller = new UrrPoller(registry, sampler, 1000, sink);

        sampler.counters.put(key, new UrrSample(1000, 100));
        poller.tick();
        assertEquals(1, sink.reported.size(), "first sample exceeds the 20-byte threshold");

        sampler.counters.put(key, new UrrSample(10, 1));
        poller.tick();
        assertEquals(1, sink.reported.size(), "counter reset is a re-base, not a report");

        sampler.counters.put(key, new UrrSample(30, 4));
        poller.tick();
        assertEquals(2, sink.reported.size());
        assertEquals(20L, sink.reported.get(1).reports().get(0).uplinkVolume(),
                "counting restarts from the new daemon counter");
        assertEquals(3L, sink.reported.get(1).reports().get(0).downlinkVolume());
    }

    @Test
    void samplerFailureIsVisibleAndDoesNotKillThePoller() {
        LinuxUrrRegistry registry = new LinuxUrrRegistry(new HeapUrrDatastore());
        RecordingSink sink = new RecordingSink();
        UrrPoller poller = new UrrPoller(registry, () -> {
            throw new UpdException("daemon down");
        }, 1000, sink);

        poller.tick();
        assertTrue(sink.reported.isEmpty());
    }

    @Test
    void unknownSamplerUrrsAreSkipped() {
        UrrKey known = new UrrKey(9, 1);
        LinuxUrrRegistry registry = new LinuxUrrRegistry(new HeapUrrDatastore());
        registry.create(known, spec(known, PfcpIe.UT_VOLTH, 1_000_000));
        FakeSampler sampler = new FakeSampler();
        RecordingSink sink = new RecordingSink();
        UrrPoller poller = new UrrPoller(registry, sampler, 1000, sink);

        sampler.counters.put(new UrrKey(99, 7), new UrrSample(50, 50));
        poller.tick();
        assertTrue(sink.reported.isEmpty(), "unregistered URR produces no report and no error");
        assertEquals(0, registry.readCounter(known).orElseThrow().uplinkCumulativeBytes());
    }

    @Test
    void recreatedSessionDoesNotInheritTheOldSample() {
        UrrKey key = new UrrKey(9, 1);
        LinuxUrrRegistry registry = new LinuxUrrRegistry(new HeapUrrDatastore());
        registry.create(key, spec(key, PfcpIe.UT_VOLTH, 20));
        FakeSampler sampler = new FakeSampler();
        RecordingSink sink = new RecordingSink();
        UrrPoller poller = new UrrPoller(registry, sampler, 1000, sink);

        sampler.counters.put(key, new UrrSample(1000, 100));
        poller.tick();
        assertEquals(1, sink.reported.size(), "old session reported");

        registry.removeSession(9);
        registry.create(key, spec(key, PfcpIe.UT_VOLTH, 20));
        sampler.counters.put(key, new UrrSample(50, 5));
        poller.tick();

        assertEquals(2, sink.reported.size(), "new session counts from zero, not from the old sample");
        assertEquals(50L, sink.reported.get(1).reports().get(0).uplinkVolume());
        assertEquals(5L, sink.reported.get(1).reports().get(0).downlinkVolume());
    }

    @Test
    void startStopLifecycle() {
        LinuxUrrRegistry registry = new LinuxUrrRegistry(new HeapUrrDatastore());
        UrrPoller poller = new UrrPoller(registry, Map::of, 60_000, (seid, reports) -> {});

        assertFalse(poller.running());
        poller.start();
        assertTrue(poller.running());
        poller.start();
        assertTrue(poller.running(), "start is idempotent");
        poller.stop();
        assertFalse(poller.running());
    }
}
