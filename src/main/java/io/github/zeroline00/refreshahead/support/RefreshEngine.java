package io.github.zeroline00.refreshahead.support;

import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.github.zeroline00.refreshahead.aop.MethodReplay;
import io.github.zeroline00.refreshahead.core.RefreshAheadExecutor;

/** Who loads, who waits and who refreshes. The same for every kind of value. */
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

        String cacheName();

        byte[] key();

        /** Reads the value, taking the lock if it is missing or due for refresh. */
        RedisScripts.Read read(String token);

        /** Turns the value of a read into the caller's answer. */
        R decode(Object stored);

        /** Stores the loaded value if the token still holds the lock. */
        R store(String token, L loaded);

        /** The answer for a caller that loaded without the lock. */
        R unstored(L loaded);

        void release(String token);
    }

    private final RefreshAheadExecutor executor;

    private final MethodReplay replay;

    private final long waitNanos;

    public RefreshEngine(RefreshAheadExecutor executor, MethodReplay replay, long waitNanos) {
        this.executor = executor;
        this.replay = replay;
        this.waitNanos = waitNanos;
    }

    /**
     * @param origin where the loader came from, which decides whether a refresh can repeat the method call
     */
    public <L, R> R get(Entry<L, R> entry, Supplier<L> loader, Object origin) {
        String replayed = replay.claim(entry.cacheName(), entry.key());
        if (replayed != null) {
            // a background refresh: an exception leaves the lock in place until its lease ends
            return entry.store(replayed, loader.get());
        }
        String token = UUID.randomUUID().toString();
        long started = System.nanoTime();
        while (true) {
            RedisScripts.Read read = entry.read(token);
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
        L loaded;
        try {
            loaded = loader.get();
        }
        catch (Throwable ex) {
            entry.release(token);
            throw ex;
        }
        return entry.store(token, loaded);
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
