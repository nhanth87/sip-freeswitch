package et.epc.api.cluster;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/** LOCAL mode and unit tests. DIST_SYNC host wraps this with a durable sink. */
public final class HeapSessionStore implements SessionStore {
    private final ConcurrentHashMap<String, SessionCheckpoint> map = new ConcurrentHashMap<>();

    @Override
    public void put(SessionCheckpoint checkpoint) {
        map.put(checkpoint.sessionId(), checkpoint);
    }

    @Override
    public Optional<SessionCheckpoint> get(String sessionId) {
        return Optional.ofNullable(map.get(sessionId));
    }

    @Override
    public void remove(String sessionId) {
        map.remove(sessionId);
    }

    @Override
    public int size() {
        return map.size();
    }

    @Override
    public List<SessionCheckpoint> list() {
        return List.copyOf(map.values());
    }

    @Override
    public Optional<SessionCheckpoint> findByS11cTeid(int s11cTeid) {
        List<SessionCheckpoint> all = findAllByS11cTeid(s11cTeid);
        return all.isEmpty() ? Optional.empty() : Optional.of(all.get(0));
    }

    @Override
    public List<SessionCheckpoint> findAllByS11cTeid(int s11cTeid) {
        List<SessionCheckpoint> out = new ArrayList<>();
        for (SessionCheckpoint cp : map.values()) {
            if ("sgw".equals(cp.role()) && cp.s11cTeid() == s11cTeid) {
                out.add(cp);
            }
        }
        return List.copyOf(out);
    }

    @Override
    public Optional<SessionCheckpoint> findByS5cTeid(int s5cTeid) {
        for (SessionCheckpoint cp : map.values()) {
            if ("pgw".equals(cp.role()) && s5cTeid != 0 && cp.s5cTeid() == s5cTeid) {
                return Optional.of(cp);
            }
        }
        return Optional.empty();
    }

    @Override
    public Optional<SessionCheckpoint> findByImsi(String imsiDigits, String role) {
        for (SessionCheckpoint cp : map.values()) {
            if (cp.role().equals(role) && cp.imsiDigits().equals(imsiDigits)) {
                return Optional.of(cp);
            }
        }
        return Optional.empty();
    }

    @Override
    public Optional<SessionCheckpoint> findByPfcpSeid(long pfcpSeid, String role) {
        for (SessionCheckpoint cp : map.values()) {
            if (cp.pfcpSeid() == pfcpSeid && cp.role().equals(role)) {
                return Optional.of(cp);
            }
        }
        return Optional.empty();
    }
}
