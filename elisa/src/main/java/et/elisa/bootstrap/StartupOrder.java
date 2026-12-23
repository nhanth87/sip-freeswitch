package et.elisa.bootstrap;

import jakarta.enterprise.inject.spi.ObserverMethod;

/**
 * Start order of the beans that must be built before the node takes traffic.
 *
 * <p>An {@code @ApplicationScoped} bean is created on its first method call. A store whose
 * {@code @PostConstruct} opens an Infinispan cache was therefore built inside the first
 * REGISTER or INVITE of a run: the S-CSCF defined the Cx user-data cache and opened the
 * dialog-checkpoint and registration-home caches while the UE's REGISTER waited, and the UE
 * retransmitted (W30 / P1-24, run {@code logs-20261223-002505}: "... ready" lines at
 * 17:20:57-58, inside the first REGISTER). Those beans carry
 * {@code @Startup(BEFORE_BOOTSTRAP)}: they are built at {@code StartupEvent}, before
 * {@link ElisaBootstrap#onStart} (default observer priority) starts the SIP RA and prints
 * "Elisa Ready". {@code @Startup}'s value is the priority of its synthetic
 * {@code StartupEvent} observer (default 2500 = {@link ObserverMethod#DEFAULT_PRIORITY});
 * CDI notifies observers with the smaller priority value first.
 */
public final class StartupOrder {

    /** Before {@link ElisaBootstrap} and every other default-priority startup observer. */
    public static final int BEFORE_BOOTSTRAP = ObserverMethod.DEFAULT_PRIORITY - 1;

    /** {@link ClassPreloader}: before the stores, so their first use finds its classes loaded. */
    public static final int PRELOAD = BEFORE_BOOTSTRAP - 1;

    private StartupOrder() {
    }
}
