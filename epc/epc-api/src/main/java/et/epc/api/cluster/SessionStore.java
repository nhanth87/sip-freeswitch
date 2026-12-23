package et.epc.api.cluster;

import java.util.List;
import java.util.Optional;

public interface SessionStore {
    void put(SessionCheckpoint checkpoint);

    Optional<SessionCheckpoint> get(String sessionId);

    void remove(String sessionId);

    int size();

    /**
     * Every checkpoint this store holds, for the admin session view (read-only). Required, not a
     * default: a store that cannot enumerate its sessions must say so by failing to compile, not
     * answer an empty list that the console would render as "no session".
     */
    List<SessionCheckpoint> list();

    /** SGW session by its S11-C TEID (header TEID of every later S11 request). */
    default Optional<SessionCheckpoint> findByS11cTeid(int s11cTeid) {
        return Optional.empty();
    }

    /**
     * Every SGW session of the UE behind an S11-C TEID: the S11 tunnel is per UE
     * (TS 29.274 §5.5.2 / §7.2.21), so one TEID carries all its PDN connections.
     */
    default List<SessionCheckpoint> findAllByS11cTeid(int s11cTeid) {
        Optional<SessionCheckpoint> one = findByS11cTeid(s11cTeid);
        return one.isPresent() ? List.of(one.get()) : List.of();
    }

    /** PGW session by its S5-C TEID (header TEID of every later S5-C request). */
    default Optional<SessionCheckpoint> findByS5cTeid(int s5cTeid) {
        return Optional.empty();
    }

    /** Any session of the UE in that role (the S11 TEID is shared by its PDN connections). */
    default Optional<SessionCheckpoint> findByImsi(String imsiDigits, String role) {
        return Optional.empty();
    }

    /** Session by the CP SEID of its PFCP session (inbound PFCP report after a failover). */
    default Optional<SessionCheckpoint> findByPfcpSeid(long pfcpSeid, String role) {
        return Optional.empty();
    }
}
