package et.epc.host;

import et.epc.api.cluster.SessionCheckpoint;
import et.epc.api.cluster.SessionStore;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.infinispan.Cache;

/**
 * {@link SessionStore} backed by the shared Infinispan {@code epc-sessions} cache.
 * TEID lookups go through {@code epc-session-index}: in {@code DIST_SYNC} a scan
 * of {@code values()} would walk every node's segment on each S11 / S5-C request.
 * The S11 tunnel is per UE (TS 29.274 §5.5.2 per-UE Control TEID, §7.2.1, §7.2.21), so its index entry holds every
 * PDN connection of that UE (comma-separated session ids, like the IMSI entry);
 * the S5-C and PFCP SEID entries are single. TEIDs carry the node index in
 * their top byte, so keys never collide across nodes.
 */
public final class IspnSessionStore implements SessionStore {

    private static final org.apache.logging.log4j.Logger LOG =
            org.apache.logging.log4j.LogManager.getLogger(IspnSessionStore.class);

    private final Cache<String, SessionCheckpoint> cache;
    private final Cache<String, String> index;

    public IspnSessionStore(Cache<String, SessionCheckpoint> cache) {
        this(cache, null);
    }

    public IspnSessionStore(Cache<String, SessionCheckpoint> cache, Cache<String, String> index) {
        this.cache = Objects.requireNonNull(cache);
        this.index = index;
    }

    static String s11Key(int teid) {
        return "s11|" + Integer.toHexString(teid);
    }

    static String s5cKey(int teid) {
        return "s5c|" + Integer.toHexString(teid);
    }

    static String ueKey(String imsi) {
        return "ue|" + imsi;
    }

    static String pfcpKey(String role, long seid) {
        return "pfcp|" + role + "|" + Long.toUnsignedString(seid);
    }

    @Override
    public void put(SessionCheckpoint checkpoint) {
        SessionCheckpoint old = cache.put(checkpoint.sessionId(), checkpoint);
        if (index != null && old != null) {
            deindex(old);
        }
        if (index != null) {
            indexAdd(ueKey(checkpoint.imsiDigits()), checkpoint.sessionId());
            if ("sgw".equals(checkpoint.role())) {
                if (checkpoint.s11cTeid() != 0) {
                    indexAdd(s11Key(checkpoint.s11cTeid()), checkpoint.sessionId());
                }
                if (checkpoint.pfcpSeid() != 0) {
                    indexAdd(pfcpKey(checkpoint.role(), checkpoint.pfcpSeid()), checkpoint.sessionId());
                }
            }
            if ("pgw".equals(checkpoint.role()) && checkpoint.s5cTeid() != 0) {
                indexAdd(s5cKey(checkpoint.s5cTeid()), checkpoint.sessionId());
            }
        }
    }

    @Override
    public Optional<SessionCheckpoint> get(String sessionId) {
        return Optional.ofNullable(load(sessionId));
    }

    @Override
    public void remove(String sessionId) {
        SessionCheckpoint old;
        try {
            old = cache.remove(sessionId);
        } catch (RuntimeException e) {
            LOG.warn("dropping unreadable session checkpoint {}: {}", sessionId, e.toString());
            return;
        }
        if (index != null && old != null) {
            deindex(old);
        }
    }

    @Override
    public int size() {
        return cache.size();
    }

    @Override
    public List<SessionCheckpoint> list() {
        List<SessionCheckpoint> out = new ArrayList<>();
        for (String id : cache.keySet()) {
            SessionCheckpoint cp = load(id);
            if (cp != null) {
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
        if (index == null) {
            List<SessionCheckpoint> out = new ArrayList<>();
            for (SessionCheckpoint cp : cache.values()) {
                if ("sgw".equals(cp.role()) && cp.s11cTeid() == s11cTeid) {
                    out.add(cp);
                }
            }
            return List.copyOf(out);
        }
        List<SessionCheckpoint> out = new ArrayList<>();
        for (String id : ids(index.get(s11Key(s11cTeid)))) {
            SessionCheckpoint cp = load(id);
            if (cp != null && "sgw".equals(cp.role()) && cp.s11cTeid() == s11cTeid) {
                out.add(cp);
            }
        }
        return List.copyOf(out);
    }

    @Override
    public Optional<SessionCheckpoint> findByS5cTeid(int s5cTeid) {
        if (index != null) {
            return byIndex(s5cKey(s5cTeid));
        }
        for (SessionCheckpoint cp : cache.values()) {
            if ("pgw".equals(cp.role()) && s5cTeid != 0 && cp.s5cTeid() == s5cTeid) {
                return Optional.of(cp);
            }
        }
        return Optional.empty();
    }

    @Override
    public Optional<SessionCheckpoint> findByImsi(String imsiDigits, String role) {
        if (index == null) {
            for (SessionCheckpoint cp : cache.values()) {
                if (cp.role().equals(role) && cp.imsiDigits().equals(imsiDigits)) {
                    return Optional.of(cp);
                }
            }
            return Optional.empty();
        }
        for (String id : ids(index.get(ueKey(imsiDigits)))) {
            SessionCheckpoint cp = load(id);
            if (cp != null && cp.role().equals(role)) {
                return Optional.of(cp);
            }
        }
        return Optional.empty();
    }

    @Override
    public Optional<SessionCheckpoint> findByPfcpSeid(long pfcpSeid, String role) {
        if (index != null) {
            return byIndex(pfcpKey(role, pfcpSeid));
        }
        for (SessionCheckpoint cp : cache.values()) {
            if (cp.pfcpSeid() == pfcpSeid && cp.role().equals(role)) {
                return Optional.of(cp);
            }
        }
        return Optional.empty();
    }

    private void deindex(SessionCheckpoint cp) {
        indexRemove(ueKey(cp.imsiDigits()), cp.sessionId());
        indexRemove(s11Key(cp.s11cTeid()), cp.sessionId());
        indexRemove(s5cKey(cp.s5cTeid()), cp.sessionId());
        indexRemove(pfcpKey(cp.role(), cp.pfcpSeid()), cp.sessionId());
    }

    private void indexAdd(String key, String id) {
        index.compute(key, (k, old) -> old == null || old.isEmpty() ? id
                : ids(old).contains(id) ? old : old + "," + id);
    }

    private void indexRemove(String key, String id) {
        if (id == null) {
            return;
        }
        index.computeIfPresent(key, (k, old) -> {
            List<String> keep = new ArrayList<>();
            for (String s : ids(old)) {
                if (!s.equals(id)) {
                    keep.add(s);
                }
            }
            return keep.isEmpty() ? null : String.join(",", keep);
        });
    }

    private static List<String> ids(String value) {
        if (value == null || value.isBlank()) {
            return List.of();
        }
        return List.of(value.split(","));
    }

    private Optional<SessionCheckpoint> byIndex(String key) {
        List<String> all = ids(index.get(key));
        return all.isEmpty() ? Optional.empty() : Optional.ofNullable(load(all.get(0)));
    }

    /**
     * Cache read that survives a checkpoint written by an older build: after a class change a
     * stored entry can no longer be deserialized. It is logged and dropped (the UE rebuilds its
     * context with the next request) instead of failing the event.
     */
    private SessionCheckpoint load(String id) {
        try {
            return cache.get(id);
        } catch (RuntimeException e) {
            LOG.warn("dropping unreadable session checkpoint {}: {}", id, e.toString());
            return null;
        }
    }
}
