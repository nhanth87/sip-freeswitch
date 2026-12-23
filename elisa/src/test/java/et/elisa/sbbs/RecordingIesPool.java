package et.elisa.sbbs;

import com.microjainslee.core.ies.InitialEventSelectorDispatcher;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * In-memory implementation of the real {@link InitialEventSelectorDispatcher.SbbEntityPool}
 * contract (refs/IES/InitialEventSelectorDispatcher.java:62-74). Not a mock: the dispatcher
 * under test is the real class, this only stands in for the container's entity table and its
 * removal callback.
 */
final class RecordingIesPool implements InitialEventSelectorDispatcher.SbbEntityPool {

    private final AtomicInteger seq = new AtomicInteger();
    private final Set<String> alive = ConcurrentHashMap.newKeySet();
    private final Map<String, Consumer<String>> removalCallbacks = new ConcurrentHashMap<>();
    private final Map<String, Class<?>> allocatedBy = new ConcurrentHashMap<>();

    @Override
    public String allocateNew(Class<?> sbbClass) {
        String id = "ent-" + seq.incrementAndGet();
        alive.add(id);
        allocatedBy.put(id, sbbClass);
        return id;
    }

    @Override
    public boolean contains(String entityId) {
        return entityId != null && alive.contains(entityId);
    }

    @Override
    public void onEntityRemoved(String entityId, Consumer<String> callback) {
        if (entityId != null && callback != null) {
            removalCallbacks.put(entityId, callback);
        }
    }

    /** Entity removal as the container's removal bus does it: callback first, then gone. */
    void remove(String entityId) {
        alive.remove(entityId);
        Consumer<String> callback = removalCallbacks.remove(entityId);
        if (callback != null) {
            callback.accept(entityId);
        }
    }

    int live() {
        return alive.size();
    }

    Class<?> typeOf(String entityId) {
        return allocatedBy.get(entityId);
    }
}
