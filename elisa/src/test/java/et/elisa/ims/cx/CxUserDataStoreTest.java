package et.elisa.ims.cx;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.Test;

/** Shared Cx profile plane: a profile stored by one S-CSCF is visible on every node. */
class CxUserDataStoreTest {

    private static CxUserData profile() {
        return new CxUserData("alice@ims.lab",
                List.of(new CxUserData.PublicId("sip:alice@ims.lab", false),
                        new CxUserData.PublicId("sip:alias@ims.lab", false)),
                List.of(), "123", 1L);
    }

    @Test
    void profileIsSharedAcrossNodes() {
        var shared = new ConcurrentHashMap<String, CxUserData>();
        CxUserDataStore nodeA = new CxUserDataStore().shareMemory(shared).mode("remote");
        CxUserDataStore nodeB = new CxUserDataStore().shareMemory(shared).mode("remote");

        nodeA.put(profile());

        assertTrue(nodeB.find("sip:alice@ims.lab").isPresent(), "N–N: node B sees node A's SAA profile");
        assertEquals("alice@ims.lab", nodeB.privateId("sip:alice@ims.lab").orElseThrow());
        assertEquals(List.of("sip:alice@ims.lab", "sip:alias@ims.lab"),
                nodeB.impusForPrivateId("alice@ims.lab"));
    }

    @Test
    void removeSubscriptionDropsEveryImpu() {
        var shared = new ConcurrentHashMap<String, CxUserData>();
        CxUserDataStore nodeA = new CxUserDataStore().shareMemory(shared);
        CxUserDataStore nodeB = new CxUserDataStore().shareMemory(shared);
        nodeA.put(profile());

        nodeB.removeSubscription("sip:alias@ims.lab");

        assertTrue(nodeA.find("sip:alice@ims.lab").isEmpty());
        assertTrue(nodeA.find("sip:alias@ims.lab").isEmpty());
        assertTrue(nodeA.impusForPrivateId("alice@ims.lab").isEmpty());
    }

    @Test
    void modeDefaultsToRemoteAndOnlyEmbeddedIsLocal() {
        assertEquals("remote", new CxUserDataStore().mode());
        assertEquals("embedded", new CxUserDataStore().mode("embedded").mode());
        assertEquals("remote", new CxUserDataStore().mode("REMOTE").mode());
    }

    /** A profile with a lifetime of 7200 ms instead of 7200 s: every call 8 s after the registration got 403. */
    @Test
    void profileLivesAsLongAsTheRegistration() throws Exception {
        try (var manager = new org.infinispan.manager.DefaultCacheManager()) {
            manager.defineConfiguration("t", new org.infinispan.configuration.cache.ConfigurationBuilder().build());
            org.infinispan.Cache<String, CxUserData> cache = manager.getCache("t");
            CxUserDataStore store = new CxUserDataStore().onCache(cache);
            CxUserData data = CxUserData.parse("<IMSSubscription><PrivateID>a@ims.lab</PrivateID><ServiceProfile>"
                    + "<PublicIdentity><Identity>sip:a@ims.lab</Identity></PublicIdentity></ServiceProfile></IMSSubscription>");

            store.put(data, 600);
            org.junit.jupiter.api.Assertions.assertEquals((600 + CxUserDataStore.MARGIN_SECONDS) * 1000,
                    cache.getAdvancedCache().getCacheEntry("impu:sip:a@ims.lab").getLifespan());

            store.put(data); // PPR
            long left = cache.getAdvancedCache().getCacheEntry("impu:sip:a@ims.lab").getLifespan();
            org.junit.jupiter.api.Assertions.assertTrue(left > 890_000 && left <= 900_000, "left=" + left);
        }
    }
}
