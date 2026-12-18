package prebake.crac.client;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executor;

/** Queues tasks until release(target), then passes them, and every later one, to the target. */
public final class HeldExecutor implements Executor {
    private final List<Runnable> queue = new ArrayList<>();
    private Executor target;

    @Override
    public synchronized void execute(Runnable task) {
        if (target != null) target.execute(task);
        else queue.add(task);
    }

    public synchronized int held() {
        return queue.size();
    }

    public synchronized void release(Executor to) {
        target = to;
        for (Runnable task : queue) to.execute(task);
        queue.clear();
    }
}
