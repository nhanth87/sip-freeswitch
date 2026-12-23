package et.elisa.ims.hss;

import java.util.Optional;

/**
 * Durable store of the S-CSCF name and Diameter route per (IMPI, IMPU), written at
 * Cx MAR (TS 29.228 §6.3.1 step 5, §8.1.1) and read back for the resynchronisation
 * S-CSCF-name comparison (step 4) and for RTR/PPR addressing.
 */
public interface ScscfRouteStore {

    /** Store (or replace) the route of one private/public identity pair. */
    void save(String impi, String impu, ScscfRoute route);

    /** The stored route, or empty when the pair has none. */
    Optional<ScscfRoute> find(String impi, String impu);

    /**
     * The most recent route of any Public User Identity of one private identity. TS 29.228
     * §6.3.1 steps 4-5 speak of the S-CSCF name stored for the IMS subscription, so a
     * resynchronisation that presents another IMPU of the implicit set still finds it.
     */
    Optional<ScscfRoute> findByImpi(String impi);

    /** Remove the route (deregistration / RTR). */
    void clear(String impi, String impu);
}
