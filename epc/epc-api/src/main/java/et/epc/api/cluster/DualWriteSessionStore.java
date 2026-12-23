package et.epc.api.cluster;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.Executor;

/**
 * Heap/Infinispan first, then durable PG on a side executor — same dual-write
 * shape as Elisa {@code CallSessionStore}.
 */
public final class DualWriteSessionStore implements SessionStore {

    private final SessionStore hot;
    private final DurableSink durable;
    private final Executor offHotPath;

    public DualWriteSessionStore(SessionStore hot, DurableSink durable, Executor offHotPath) {
        this.hot = Objects.requireNonNull(hot);
        this.durable = Objects.requireNonNull(durable);
        this.offHotPath = Objects.requireNonNull(offHotPath);
    }

    @Override
    public void put(SessionCheckpoint checkpoint) {
        hot.put(checkpoint);
        offHotPath.execute(() -> durable.checkpoint(checkpoint));
    }

    @Override
    public Optional<SessionCheckpoint> get(String sessionId) {
        Optional<SessionCheckpoint> hotHit = hot.get(sessionId);
        if (hotHit.isPresent()) {
            return hotHit;
        }
        return durable.load(sessionId);
    }

    @Override
    public void remove(String sessionId) {
        hot.remove(sessionId);
        offHotPath.execute(() -> durable.forget(sessionId));
    }

    @Override
    public int size() {
        return hot.size();
    }

    /**
     * The hot store's view: the durable sink is a write-behind copy of the same checkpoints, so
     * unioning both would list one session twice (and the sink may lag a removal).
     */
    @Override
    public List<SessionCheckpoint> list() {
        return hot.list();
    }

    @Override
    public Optional<SessionCheckpoint> findByS11cTeid(int s11cTeid) {
        Optional<SessionCheckpoint> hotHit = hot.findByS11cTeid(s11cTeid);
        if (hotHit.isPresent()) {
            return hotHit;
        }
        return durable.findByS11cTeid(s11cTeid);
    }

    @Override
    public List<SessionCheckpoint> findAllByS11cTeid(int s11cTeid) {
        List<SessionCheckpoint> hotHit = hot.findAllByS11cTeid(s11cTeid);
        if (!hotHit.isEmpty()) {
            return hotHit;
        }
        return durable.findAllByS11cTeid(s11cTeid);
    }

    @Override
    public Optional<SessionCheckpoint> findByS5cTeid(int s5cTeid) {
        Optional<SessionCheckpoint> hotHit = hot.findByS5cTeid(s5cTeid);
        if (hotHit.isPresent()) {
            return hotHit;
        }
        return durable.findByS5cTeid(s5cTeid);
    }

    @Override
    public Optional<SessionCheckpoint> findByImsi(String imsiDigits, String role) {
        Optional<SessionCheckpoint> hotHit = hot.findByImsi(imsiDigits, role);
        if (hotHit.isPresent()) {
            return hotHit;
        }
        return durable.findByImsi(imsiDigits, role);
    }

    @Override
    public Optional<SessionCheckpoint> findByPfcpSeid(long pfcpSeid, String role) {
        Optional<SessionCheckpoint> hotHit = hot.findByPfcpSeid(pfcpSeid, role);
        if (hotHit.isPresent()) {
            return hotHit;
        }
        return durable.findByPfcpSeid(pfcpSeid, role);
    }
}
