package io.github.zeroline00.refreshahead.support;

import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.cache.CacheStatistics;
import org.springframework.data.redis.cache.CacheStatisticsCollector;

import io.github.zeroline00.refreshahead.aop.MethodReplay;
import io.github.zeroline00.refreshahead.core.RefreshAheadExecutor;

/**
 * Internal: decides who loads, who waits and who refreshes. The same for every kind of
 * value.
 *
 * <table border="1">
 * <caption>What a caller does, by the state of the entry</caption>
 * <tr><th>State</th><th>Action</th></tr>
 * <tr><td>fresh, or old but locked by someone else</td><td>return the value</td></tr>
 * <tr><td>old, lock taken</td><td>return the value, reload in the background</td></tr>
 * <tr><td>missing, lock taken</td><td>load and store</td></tr>
 * <tr><td>missing, locked by someone else</td><td>poll; after the wait timeout, load
 * without storing</td></tr>
 * </table>
 *
 *
 * @author zeroline00
 * @since 0.1.0
 */
public final class RefreshEngine {

    private static final Logger log = LoggerFactory.getLogger(RefreshEngine.class);

    private static final long POLL_MILLIS = 50;

    /**
     * One cached value, as one caller wants to see it.
     *
     * @param <L> what the loader returns
     * @param <R> what the caller gets
     */
    public interface Entry<L, R> {

        /**
         * Returns the name of the cache.
         * @return the cache name
         */
        String cacheName();

        /**
         * Returns the Redis key.
         * @return the serialized key
         */
        byte[] key();

        /**
         * Reads the value, taking the lock if it is missing or due for refresh.
         * @param token identifies the lock if it is taken
         * @return the state of the entry and the stored value
         */
        RedisScripts.Read read(String token);

        /**
         * Turns the value of a read into the caller's answer.
         * @param stored what {@link #read} returned
         * @return the answer
         */
        R decode(Object stored);

        /**
         * Stores the loaded value if the token still holds the lock.
         * @param token the lock token
         * @param loaded the loaded value
         * @return the answer
         */
        R store(String token, L loaded);

        /**
         * The answer for a caller that loaded without the lock.
         * @param loaded the loaded value
         * @return the answer
         */
        R unstored(L loaded);

        /**
         * Releases the lock if the token holds it.
         * @param token the lock token
         */
        void release(String token);
    }

    private final String cacheName;

    private final CacheStatisticsCollector statistics = CacheStatisticsCollector.create();

    private final RefreshAheadExecutor executor;

    private final MethodReplay replay;

    private final long waitNanos;

    /**
     * Creates the engine of one cache.
     *
     * @param cacheName the name of the cache
     * @param executor runs background refreshes
     * @param replay repeats cached method calls
     * @param waitNanos how long to wait for someone else's load
     */
    public RefreshEngine(String cacheName, RefreshAheadExecutor executor, MethodReplay replay, long waitNanos) {
        this.cacheName = cacheName;
        this.executor = executor;
        this.replay = replay;
        this.waitNanos = waitNanos;
    }

    /**
     * Returns the caller's answer for an entry, loading or refreshing it as needed.
     *
     * <p>If the loader fails on the calling thread, the lock is released at once. If a
     * background refresh fails, the failure is logged and the lock is left until its lease
     * ends, so that a failing storage is not called again immediately.
     *
     * @param entry the entry
     * @param loader loads the value
     * @param origin where the loader came from, which decides whether a refresh can repeat the
     * method call
     * @param <L> what the loader returns
     * @param <R> what the caller gets
     * @return the answer
     */
    public <L, R> R get(Entry<L, R> entry, Supplier<L> loader, Object origin) {
        String replayed = replay.claim(entry.cacheName(), entry.key());
        if (replayed != null) {
            // a background refresh: an exception leaves the lock in place until its lease ends
            return entry.store(replayed, loader.get());
        }
        String token = UUID.randomUUID().toString();
        long started = System.nanoTime();
        boolean counted = false;
        while (true) {
            RedisScripts.Read read = entry.read(token);
            if (!counted) {
                countGet(read.state().hasValue());
                counted = true;
            }
            switch (read.state()) {
                case FRESH, STALE:
                    return entry.decode(read.value());
                case STALE_LOCKED:
                    R old = entry.decode(read.value());
                    refresh(entry, token, loader, origin);
                    return old;
                case MISSING_LOCKED:
                    return loadAndStore(entry, token, loader);
                case MISSING:
                    if (System.nanoTime() - started >= waitNanos || !pause()) {
                        // gave up waiting: answer this caller, but leave storing to the lock holder
                        return entry.unstored(loader.get());
                    }
            }
        }
    }

    /**
     * Counts one read of the cache.
     * @param hit whether there was a value to return
     */
    public void countGet(boolean hit) {
        statistics.incGets(cacheName);
        if (hit) {
            statistics.incHits(cacheName);
        }
        else {
            statistics.incMisses(cacheName);
        }
    }

    /** Counts one stored entry. */
    public void countPut() {
        statistics.incPuts(cacheName);
    }

    /** Counts one removed entry. */
    public void countDelete() {
        statistics.incDeletesBy(cacheName, 1);
    }

    /**
     * Returns the counts so far.
     * @return the statistics of the cache
     */
    public CacheStatistics statistics() {
        return statistics.getCacheStatistics(cacheName);
    }

    private <L, R> void refresh(Entry<L, R> entry, String token, Supplier<L> loader, Object origin) {
        Callable<Object> again = replay.of(origin, entry.cacheName(), entry.key(), token);
        try {
            executor.execute(() -> {
                try {
                    if (again != null) {
                        again.call();
                    }
                    else {
                        entry.store(token, loader.get());
                    }
                }
                catch (Throwable ex) {
                    // the lock stays until its lease ends, so a failing storage is not hammered
                    log.warn("Refresh failed for cache '{}', serving the old value", entry.cacheName(), ex);
                }
            });
        }
        catch (RejectedExecutionException ex) {
            entry.release(token);
        }
    }

    private <L, R> R loadAndStore(Entry<L, R> entry, String token, Supplier<L> loader) {
        try {
            return entry.store(token, loader.get());
        }
        catch (Throwable ex) {
            // nothing was stored, so the next caller does not have to wait for the lease to end
            entry.release(token);
            throw ex;
        }
    }

    private static boolean pause() {
        try {
            Thread.sleep(POLL_MILLIS / 2 + ThreadLocalRandom.current().nextLong(POLL_MILLIS));
            return true;
        }
        catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
