package et.epc.api.cluster;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/** Test / LOCAL durable sink with a read path. */
public final class HeapDurableSink implements DurableSink {

    private final Map<String, SessionCheckpoint> rows = new ConcurrentHashMap<>();

    @Override
    public void checkpoint(SessionCheckpoint session) {
        rows.put(session.sessionId(), session);
    }

    @Override
    public void forget(String sessionId) {
        rows.remove(sessionId);
    }

    @Override
    public Optional<SessionCheckpoint> load(String sessionId) {
        return Optional.ofNullable(rows.get(sessionId));
    }

    @Override
    public List<SessionCheckpoint> loadByOwner(String nodeId) {
        List<SessionCheckpoint> out = new CopyOnWriteArrayList<>();
        for (SessionCheckpoint cp : rows.values()) {
            if (cp.ownerNodeId().equals(nodeId)) {
                out.add(cp);
            }
        }
        return List.copyOf(out);
    }

    @Override
    public Optional<SessionCheckpoint> findByS11cTeid(int s11cTeid) {
        List<SessionCheckpoint> all = findAllByS11cTeid(s11cTeid);
        return all.isEmpty() ? Optional.empty() : Optional.of(all.get(0));
    }

    @Override
    public List<SessionCheckpoint> findAllByS11cTeid(int s11cTeid) {
        List<SessionCheckpoint> out = new ArrayList<>();
        for (SessionCheckpoint cp : rows.values()) {
            if ("sgw".equals(cp.role()) && cp.s11cTeid() == s11cTeid) {
                out.add(cp);
            }
        }
        return List.copyOf(out);
    }

    @Override
    public Optional<SessionCheckpoint> findByS5cTeid(int s5cTeid) {
        for (SessionCheckpoint cp : rows.values()) {
            if ("pgw".equals(cp.role()) && s5cTeid != 0 && cp.s5cTeid() == s5cTeid) {
                return Optional.of(cp);
            }
        }
        return Optional.empty();
    }

    @Override
    public Optional<SessionCheckpoint> findByImsi(String imsiDigits, String role) {
        for (SessionCheckpoint cp : rows.values()) {
            if (cp.role().equals(role) && cp.imsiDigits().equals(imsiDigits)) {
                return Optional.of(cp);
            }
        }
        return Optional.empty();
    }

    @Override
    public Optional<SessionCheckpoint> findByPfcpSeid(long pfcpSeid, String role) {
        for (SessionCheckpoint cp : rows.values()) {
            if (cp.pfcpSeid() == pfcpSeid && cp.role().equals(role)) {
                return Optional.of(cp);
            }
        }
        return Optional.empty();
    }
}
