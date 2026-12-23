package et.elisa.ims.cx;

import et.elisa.cluster.ElisaInfinispanManager;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import et.elisa.bootstrap.StartupOrder;
import io.quarkus.runtime.Startup;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.TimeUnit;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.infinispan.Cache;
import org.infinispan.configuration.cache.CacheMode;
import org.infinispan.configuration.cache.ConfigurationBuilder;

/**
 * SAA / PPR user profile cache (TS 29.228 Annex B), keyed by IMPU.
 *
 * <p>Backed by the shared Infinispan plane so an S-CSCF that did not terminate the
 * REGISTER still sees the profile ({@code DIST_SYNC} in N–N; {@code LOCAL} in the
 * lab single node). Without Infinispan it stays an in-JVM map, which is enough for
 * one node but not for N–N.</p>
 */
@Startup(StartupOrder.BEFORE_BOOTSTRAP)
@ApplicationScoped
public class CxUserDataStore {

    private static final Logger LOG = LogManager.getLogger(CxUserDataStore.class);

    /** Cache name on the shared {@link ElisaInfinispanManager}. */
    public static final String CACHE_NAME = "elisa-cx-user-data";

    @Inject ElisaInfinispanManager cluster;

    @ConfigProperty(name = "sf.ims.hss.mode", defaultValue = "remote")
    String hssMode;

    @ConfigProperty(name = "sf.ims.hss.profile-cache-ttl-seconds", defaultValue = "7200")
    long ttlSeconds;

    /** Longer than the sweep period, so the sweep still finds the private identity for its SAR. */
    static final long MARGIN_SECONDS = 300;

    private Cache<String, CxUserData> cache;
    private ConcurrentMap<String, CxUserData> memory = new ConcurrentHashMap<>();
    private boolean memoryOnly = true;

    /** Unit-test hook: share one map between two stores (simulated DIST_SYNC plane). */
    public CxUserDataStore shareMemory(ConcurrentMap<String, CxUserData> shared) {
        this.memory = shared;
        this.memoryOnly = true;
        this.cluster = null;
        return this;
    }

    /** Unit-test hook: set the Cx mode without MicroProfile config. */
    public CxUserDataStore mode(String mode) {
        this.hssMode = mode;
        return this;
    }

    @PostConstruct
    void start() {
        if (cluster == null || !cluster.enabled() || cluster.manager() == null) {
            LOG.info("CxUserDataStore memory-only (Infinispan off) mode={}", mode());
            return;
        }
        try {
            ConfigurationBuilder cb = new ConfigurationBuilder();
            cb.clustering().cacheMode(cluster.distSync() ? CacheMode.DIST_SYNC : CacheMode.LOCAL)
                    .expiration().lifespan(Math.max(60L, ttlSeconds), TimeUnit.SECONDS);
            cluster.manager().defineConfiguration(CACHE_NAME, cb.build());
            cache = cluster.cache(CACHE_NAME);
            memoryOnly = cache == null;
        } catch (RuntimeException ex) {
            LOG.error("CxUserDataStore Infinispan cache failed: {}", ex.toString(), ex);
            memoryOnly = true;
        }
        LOG.info("CxUserDataStore ready mode={} ispn={} ttl={}s", mode(),
                memoryOnly ? "memory" : cluster.modeLabel(), ttlSeconds);
    }

    @PreDestroy
    void stop() {
        cache = null;
    }

    /** True when Cx must go to the HSS over Diameter (no HSS-lite short circuit). */
    public boolean remote() {
        return hssMode == null || !"embedded".equalsIgnoreCase(hssMode.trim());
    }

    public String mode() {
        return remote() ? CxClient.MODE_REMOTE : CxClient.MODE_EMBEDDED;
    }

    /** Unit-test hook: a real Infinispan cache without CDI. */
    CxUserDataStore onCache(Cache<String, CxUserData> cache) {
        this.cache = cache;
        this.memoryOnly = false;
        return this;
    }

    /**
     * A profile that replaces the cached one (PPR): it keeps the remaining lifetime of the registration, or gets
     * the default lifetime when there is none.
     */
    public void put(CxUserData data) {
        store(data, 0);
    }

    /**
     * The profile of a registration. The S-CSCF needs it for as long as the user is registered, so it outlives
     * the binding by {@link #MARGIN_SECONDS}; the expiry sweep removes it earlier.
     */
    public void put(CxUserData data, long registrationSeconds) {
        store(data, Math.max(0, registrationSeconds) + MARGIN_SECONDS);
    }

    private void store(CxUserData data, long seconds) {
        if (data == null) {
            return;
        }
        for (String impu : data.impus()) {
            store(key(impu), data, seconds);
        }
        store(privateKey(data.privateId()), data, seconds);
    }

    private void store(String key, CxUserData data, long seconds) {
        if (key == null) {
            return;
        }
        if (memoryOnly || cache == null) {
            memory.put(key, data);
            return;
        }
        long millis = seconds * 1000;
        if (millis == 0) {
            var existing = cache.getAdvancedCache().getCacheEntry(key);
            if (existing != null && existing.getLifespan() > 0) {
                millis = Math.max(1000, existing.getCreated() + existing.getLifespan() - System.currentTimeMillis());
            }
        }
        if (millis == 0) {
            cache.put(key, data);
        } else {
            cache.put(key, data, millis, TimeUnit.MILLISECONDS);
        }
    }

    public Optional<CxUserData> find(String identity) {
        String key = key(identity);
        if (key == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(memoryOnly || cache == null ? memory.get(key) : cache.get(key));
    }

    /** The IMPI of the cached subscription of {@code identity}, if any. */
    public Optional<String> privateId(String identity) {
        return find(identity).map(CxUserData::privateId).filter(p -> p != null && !p.isBlank());
    }

    /** IMPUs of the cached subscription of {@code privateId}. */
    public java.util.List<String> impusForPrivateId(String privateId) {
        if (privateId == null || privateId.isBlank()) {
            return java.util.List.of();
        }
        String key = privateKey(privateId);
        if (key == null) {
            return java.util.List.of();
        }
        CxUserData d = memoryOnly || cache == null ? memory.get(key) : cache.get(key);
        return d == null ? java.util.List.of() : d.impus();
    }

    public void remove(String identity) {
        String key = key(identity);
        if (key == null) {
            return;
        }
        if (memoryOnly || cache == null) {
            memory.remove(key);
        } else {
            cache.remove(key);
        }
    }

    /** Remove a whole subscription: every IMPU and the private-id index. */
    public void removeSubscription(String identity) {
        Optional<CxUserData> data = find(identity);
        data.ifPresent(d -> {
            for (String impu : d.impus()) {
                remove(impu);
            }
            if (d.privateId() != null) {
                String impiKey = privateKey(d.privateId());
                if (impiKey != null) {
                    if (memoryOnly || cache == null) {
                        memory.remove(impiKey);
                    } else {
                        cache.remove(impiKey);
                    }
                }
            }
        });
        remove(identity);
    }

    public long size() {
        return memoryOnly || cache == null ? memory.size() : cache.size();
    }

    private static String key(String identity) {
        String n = CxUserData.normalize(identity);
        return n == null ? null : "impu:" + n;
    }

    private static String privateKey(String privateId) {
        return privateId == null || privateId.isBlank() ? null : "impi:" + privateId.trim().toLowerCase(java.util.Locale.ROOT);
    }
}
