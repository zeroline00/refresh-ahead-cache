package io.github.zeroline00.refreshahead.core;

import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Runs background refreshes. It is deliberately not an {@link Executor} bean, so that it does not replace
 * Spring Boot's own task executor. Declare a bean of this type to use a different executor.
 */
public class RefreshAheadExecutor implements AutoCloseable {

    private final Executor executor;

    private final ExecutorService owned;

    public RefreshAheadExecutor(Executor executor) {
        this.executor = executor;
        this.owned = null;
    }

    public RefreshAheadExecutor(int threads) {
        AtomicInteger number = new AtomicInteger();
        // no queue: a queued refresh would use up its lock lease while waiting
        ThreadPoolExecutor pool = new ThreadPoolExecutor(threads, threads, 60, TimeUnit.SECONDS,
                new SynchronousQueue<>(), task -> {
                    Thread thread = new Thread(task, "refresh-ahead-" + number.incrementAndGet());
                    thread.setDaemon(true);
                    return thread;
                });
        pool.allowCoreThreadTimeOut(true);
        this.executor = pool;
        this.owned = pool;
    }

    public void execute(Runnable task) {
        executor.execute(task);
    }

    @Override
    public void close() {
        if (owned != null) {
            owned.shutdown();
        }
    }
}
