package et.epc.up.linux;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Objects;
import java.util.concurrent.Executor;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * Ordered task queue: tasks run one at a time, in submission order, on a shared executor. One
 * instance per PFCP SEID keeps the daemon exchanges of a session ordered without pinning a
 * thread to it.
 */
final class SerialQueue {

    private static final Logger LOG = LogManager.getLogger(SerialQueue.class);

    private final Executor executor;
    private final Deque<Runnable> tasks = new ArrayDeque<>();
    private boolean draining;

    SerialQueue(Executor executor) {
        this.executor = Objects.requireNonNull(executor, "executor");
    }

    void execute(Runnable task) {
        Objects.requireNonNull(task, "task");
        synchronized (tasks) {
            tasks.addLast(task);
            if (draining) {
                return;
            }
            draining = true;
        }
        executor.execute(this::drain);
    }

    private void drain() {
        while (true) {
            Runnable task;
            synchronized (tasks) {
                task = tasks.pollFirst();
                if (task == null) {
                    draining = false;
                    return;
                }
            }
            try {
                task.run();
            } catch (RuntimeException e) {
                // one failing exchange must not stall the rest of the session's queue
                LOG.warn("serial task failed: {}", e.toString());
            }
        }
    }
}
