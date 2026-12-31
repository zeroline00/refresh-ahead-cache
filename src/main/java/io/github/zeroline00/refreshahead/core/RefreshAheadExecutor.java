package io.github.zeroline00.refreshahead.core;

import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Runs background refreshes.
 *
 * <p>It is deliberately not an {@link Executor} bean, so that it does not replace Spring
 * Boot's own task executor. Declare a bean of this type to use a different executor.
 *
 * <p>When a refresh is rejected, the lock is released and the old value stays until a later
 * caller refreshes it.
 *
 *
 * @author zeroline00
 * @since 0.1.0
 */
public class RefreshAheadExecutor implements AutoCloseable {

    private final Executor executor;

    private final ExecutorService owned;

    /**
     * Uses an existing executor, which the caller keeps managing. It should reject work rather
     * than queue it for long, because a queued refresh uses up its lock lease while waiting.
     *
     * @param executor the executor to run refreshes on
     */
    public RefreshAheadExecutor(Executor executor) {
        this.executor = executor;
        this.owned = null;
    }

    /**
     * Creates a pool of daemon threads without a queue, which {@link #close()} shuts down.
     *
     * @param threads how many refreshes may run at once
     */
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

    /**
     * Runs a refresh.
     *
     * @param task the refresh
     * @throws java.util.concurrent.RejectedExecutionException if it cannot be accepted
     */
    public void execute(Runnable task) {
        executor.execute(task);
    }

    /**
     * Shuts down the pool if this object created it, without waiting for running refreshes.
     */
    @Override
    public void close() {
        if (owned != null) {
            owned.shutdown();
        }
    }
}
