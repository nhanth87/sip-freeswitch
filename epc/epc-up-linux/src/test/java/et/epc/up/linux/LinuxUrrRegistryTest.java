package et.epc.up.linux;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.microjainslee.ra.pfcp.PfcpIe;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** URR counters keyed by (SEID, URR-ID), per-direction baselines, restart safety. */
class LinuxUrrRegistryTest {

    private static LinuxUrrSpec spec(UrrKey key, int triggers, long volume) {
        return new LinuxUrrSpec(key, triggers, volume, 0,
                (triggers & PfcpIe.UT_PERIO) == 0 ? 0 : 60);
    }

    private static LinuxUrrReport report(List<LinuxUrrReport> reports, UrrKey key) {
        return reports.stream().filter(r -> r.key().equals(key)).findFirst().orElseThrow();
    }

    @Test
    void urrIdRepeatsBetweenSessionsWithoutMixingCounters() {
        LinuxUrrRegistry registry = new LinuxUrrRegistry(new HeapUrrDatastore());
        UrrKey session9 = new UrrKey(9, 1);
        UrrKey session10 = new UrrKey(10, 1);
        registry.create(session9, spec(session9, PfcpIe.UT_PERIO, 0));
        registry.create(session10, spec(session10, PfcpIe.UT_PERIO, 0));

        registry.addBytes(session9, 100, 10);
        registry.addBytes(session10, 200, 20);

        List<LinuxUrrReport> reports = registry.poll();
        assertEquals(2, reports.size());
        assertEquals(100, report(reports, session9).uplinkBytes());
        assertEquals(10, report(reports, session9).downlinkBytes());
        assertEquals(200, report(reports, session10).uplinkBytes());
        assertEquals(20, report(reports, session10).downlinkBytes());
    }

    @Test
    void pollReportsDeltaPerDirectionAndAdvancesBaseline() {
        LinuxUrrRegistry registry = new LinuxUrrRegistry(new HeapUrrDatastore());
        UrrKey key = new UrrKey(9, 5);
        registry.create(key, spec(key, PfcpIe.UT_PERIO, 0));
        registry.addBytes(key, 100, 40);

        LinuxUrrReport first = registry.poll().get(0);
        assertEquals(100, first.uplinkBytes());
        assertEquals(40, first.downlinkBytes());

        registry.addBytes(key, 20, 5);
        LinuxUrrReport second = registry.poll().get(0);
        assertEquals(20, second.uplinkBytes(), "only the delta since the last report");
        assertEquals(5, second.downlinkBytes());
        assertEquals(120, second.uplinkCumulativeBytes());
    }

    @Test
    void readCounterDoesNotAdvanceBaseline() {
        LinuxUrrRegistry registry = new LinuxUrrRegistry(new HeapUrrDatastore());
        UrrKey key = new UrrKey(9, 1);
        registry.create(key, spec(key, PfcpIe.UT_PERIO, 0));
        registry.addBytes(key, 42, 7);

        LinuxUrrUsage read = registry.readCounter(key).orElseThrow();
        assertEquals(42, read.deltaUplinkBytes());
        assertEquals(7, read.deltaDownlinkBytes());
        assertEquals(42, registry.poll().get(0).uplinkBytes(), "read did not consume the delta");
    }

    @Test
    void baselinesArePersistedAndRestoredPerDirection() {
        HeapUrrDatastore store = new HeapUrrDatastore();
        UrrKey key = new UrrKey(9, 1);
        LinuxUrrRegistry first = new LinuxUrrRegistry(store);
        first.create(key, spec(key, PfcpIe.UT_PERIO, 0));
        first.addBytes(key, 500, 50);
        first.poll();

        assertEquals(Optional.of(500L), store.loadBaseline(LinuxUrrRegistry.uplinkStoreKey(key)));
        assertEquals(Optional.of(50L), store.loadBaseline(LinuxUrrRegistry.downlinkStoreKey(key)));

        LinuxUrrRegistry restarted = new LinuxUrrRegistry(store);
        restarted.create(key, spec(key, PfcpIe.UT_PERIO, 0));
        LinuxUrrUsage restored = restarted.readCounter(key).orElseThrow();
        assertEquals(500, restored.uplinkBaselineBytes());
        assertEquals(50, restored.downlinkBaselineBytes());
        assertEquals(0, restored.deltaUplinkBytes(), "nothing re-reported after restart");
    }

    @Test
    void removeSessionOnlyDropsThatSeid() {
        HeapUrrDatastore store = new HeapUrrDatastore();
        LinuxUrrRegistry registry = new LinuxUrrRegistry(store);
        UrrKey a = new UrrKey(9, 1);
        UrrKey b = new UrrKey(10, 1);
        registry.create(a, spec(a, PfcpIe.UT_PERIO, 0));
        registry.create(b, spec(b, PfcpIe.UT_PERIO, 0));
        registry.poll();

        assertEquals(1, registry.removeSession(9));

        assertEquals(1, registry.size());
        assertTrue(registry.contains(b));
        assertTrue(store.loadBaseline(LinuxUrrRegistry.uplinkStoreKey(a)).isEmpty());
        assertEquals(Optional.of(0L), store.loadBaseline(LinuxUrrRegistry.uplinkStoreKey(b)),
                "the other session's baseline row is untouched");
    }

    @Test
    void removeDeletesCounterAndDatastoreEntries() {
        HeapUrrDatastore store = new HeapUrrDatastore();
        LinuxUrrRegistry registry = new LinuxUrrRegistry(store);
        UrrKey key = new UrrKey(9, 1);
        registry.create(key, spec(key, PfcpIe.UT_PERIO, 0));
        registry.addBytes(key, 1, 1);
        registry.poll();

        registry.remove(key);

        assertEquals(0, registry.size());
        assertTrue(store.loadBaseline(LinuxUrrRegistry.uplinkStoreKey(key)).isEmpty());
        assertTrue(store.loadBaseline(LinuxUrrRegistry.downlinkStoreKey(key)).isEmpty());
        assertTrue(registry.spec(key).isEmpty());
    }

    @Test
    void unknownKeyRejected() {
        LinuxUrrRegistry registry = new LinuxUrrRegistry(new HeapUrrDatastore());
        assertThrows(IllegalArgumentException.class,
                () -> registry.addBytes(new UrrKey(1, 1), 1, 1));
        assertTrue(registry.readCounter(new UrrKey(1, 1)).isEmpty());
    }

    @Test
    void createKeepsCounterAcrossRuleRenewal() {
        LinuxUrrRegistry registry = new LinuxUrrRegistry(new HeapUrrDatastore());
        UrrKey key = new UrrKey(9, 1);
        registry.create(key, spec(key, PfcpIe.UT_PERIO, 0));
        registry.addBytes(key, 100, 0);

        registry.create(key, spec(key, PfcpIe.UT_PERIO, 500));

        LinuxUrrUsage usage = registry.readCounter(key).orElseThrow();
        assertEquals(100, usage.uplinkCumulativeBytes(), "re-registration keeps the counter");
        assertEquals(500, registry.spec(key).orElseThrow().volumeThresholdBytes(),
                "spec is refreshed");
    }
}
