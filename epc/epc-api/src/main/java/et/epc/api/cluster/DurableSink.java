package et.epc.api.cluster;

import java.util.List;
import java.util.Optional;

/** Off-hot-path durable checkpoint (Postgres). GTP receive loops must not call this synchronously. */
public interface DurableSink {
    void checkpoint(SessionCheckpoint session);

    void forget(String sessionId);

    Optional<SessionCheckpoint> load(String sessionId);

    List<SessionCheckpoint> loadByOwner(String nodeId);

    /**
     * Postgres (or LOCAL heap sink) lookup by S11-C TEID. Default empty —
     * GTP RAB must not assume a SQL engine other than PostgreSQL.
     */
    default Optional<SessionCheckpoint> findByS11cTeid(int s11cTeid) {
        return Optional.empty();
    }

    /** Every SGW session behind one S11-C TEID (the tunnel is per UE, TS 29.274 §5.5.2). */
    default List<SessionCheckpoint> findAllByS11cTeid(int s11cTeid) {
        Optional<SessionCheckpoint> one = findByS11cTeid(s11cTeid);
        return one.isPresent() ? List.of(one.get()) : List.of();
    }

    /** Postgres lookup of a PGW session by its S5-C TEID. */
    default Optional<SessionCheckpoint> findByS5cTeid(int s5cTeid) {
        return Optional.empty();
    }

    /** Postgres lookup of any session of a UE in a role (S11 TEID reuse after a failover). */
    default Optional<SessionCheckpoint> findByImsi(String imsiDigits, String role) {
        return Optional.empty();
    }

    /** Postgres lookup of a session by its PFCP CP SEID (inbound PFCP report after a failover). */
    default Optional<SessionCheckpoint> findByPfcpSeid(long pfcpSeid, String role) {
        return Optional.empty();
    }
}
