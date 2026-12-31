package io.github.zeroline00.refreshahead;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.cache.support.SimpleValueWrapper;
import org.springframework.data.redis.cache.RedisCache;
import org.springframework.data.redis.cache.RedisCacheConfiguration;
import org.springframework.data.redis.cache.RedisCacheWriter;

/**
 * A {@link RedisCache} whose values are reloaded before they expire. A value older than refresh-after is
 * still served, and whoever takes the lock first reloads it. Redis deletes it at expire-after.
 */
public class RefreshAheadCache extends RedisCache {

    private static final Logger log = LoggerFactory.getLogger(RefreshAheadCache.class);

    private static final long POLL_MILLIS = 50;

    private final RedisScripts redis;

    private final RefreshAheadExecutor executor;

    private final MethodReplay replay;

    private final long leaseMillis;

    private final long waitNanos;

    private final long expireMillis;

    private final long freshAboveMillis;

    RefreshAheadCache(String name, RedisCacheWriter writer, RedisCacheConfiguration configuration,
            RefreshAheadProperties properties, RefreshAheadExecutor executor, MethodReplay replay) {
        super(name, writer, configuration);
        RefreshAheadProperties.CacheSpec spec = properties.getCaches().get(name);
        this.redis = new RedisScripts(writer);
        this.executor = executor;
        this.replay = replay;
        this.leaseMillis = properties.getLockLease().toMillis();
        this.waitNanos = properties.getWaitTimeout().toNanos();
        this.expireMillis = spec.getExpireAfter().toMillis();
        this.freshAboveMillis = expireMillis - spec.getRefreshAfter().toMillis();
    }

    /** What {@code @Cacheable(sync = true)} and {@code cache.get(key, loader)} call. */
    @Override
    @SuppressWarnings("unchecked")
    public <T> T get(Object key, Callable<T> valueLoader) {
        byte[] binaryKey = binaryKey(key);
        String replayed = replay.claim(getName(), binaryKey);
        if (replayed != null) {
            // a background refresh: an exception leaves the lock in place until its lease ends
            T value = loadCacheValue(key, valueLoader);
            save(binaryKey, replayed, value);
            return value;
        }
        String token = UUID.randomUUID().toString();
        long started = System.nanoTime();
        while (true) {
            RedisScripts.Read read = read(binaryKey, token, true);
            switch (read.state()) {
                case FRESH, STALE:
                    return (T) value(read.value());
                case STALE_LOCKED:
                    refresh(key, binaryKey, token, valueLoader);
                    return (T) value(read.value());
                case MISSING_LOCKED:
                    return loadAndSave(key, binaryKey, token, valueLoader);
                case MISSING:
                    if (System.nanoTime() - started >= waitNanos || !pause()) {
                        // gave up waiting: answer this caller, but leave storing to the lock holder
                        return loadCacheValue(key, valueLoader);
                    }
            }
        }
    }

    /**
     * What {@code cache.get(key)} and {@code @Cacheable} without {@code sync} use. There is no loader here, so
     * the caller that takes the lock on an old value is told it is missing, and its put stores the new one.
     */
    @Override
    protected Object lookup(Object key) {
        RedisScripts.Read read = read(binaryKey(key), UUID.randomUUID().toString(), false);
        boolean reload = read.state() == RedisScripts.State.STALE_LOCKED;
        return read.value() == null || reload ? null : deserializeCacheValue(read.value());
    }

    @Override
    public void put(Object key, Object value) {
        redis.put(binaryKey(key), serialize(value), expireMillis);
    }

    @Override
    public ValueWrapper putIfAbsent(Object key, Object value) {
        byte[] existing = redis.putIfAbsent(binaryKey(key), serialize(value), expireMillis);
        return existing == null ? null : new SimpleValueWrapper(value(existing));
    }

    @Override
    public void evict(Object key) {
        redis.evict(binaryKey(key));
    }

    @Override
    public boolean evictIfPresent(Object key) {
        return redis.evict(binaryKey(key));
    }

    @Override
    public void clear() {
        invalidate();
    }

    @Override
    public boolean invalidate() {
        // locks go first, so that no load that is still running can store after the values are gone
        String prefix = getCacheConfiguration().usePrefix()
                ? getCacheConfiguration().getKeyPrefixFor(getName()) : "";
        getCacheWriter().invalidate(getName(), serializeCacheKey("{" + prefix + "*}:lock"));
        getCacheWriter().invalidate(getName(), serializeCacheKey(prefix + "*:lock"));
        return super.invalidate();
    }

    @Override
    public CompletableFuture<ValueWrapper> retrieve(Object key) {
        throw asyncNotSupported();
    }

    @Override
    public <T> CompletableFuture<T> retrieve(Object key, Supplier<CompletableFuture<T>> valueLoader) {
        throw asyncNotSupported();
    }

    private UnsupportedOperationException asyncNotSupported() {
        return new UnsupportedOperationException("Cache '" + getName()
                + "' is refresh-ahead, which does not support CompletableFuture, Mono or Flux yet");
    }

    private void refresh(Object key, byte[] binaryKey, String token, Callable<?> valueLoader) {
        Callable<Object> again = replay.of(valueLoader, getName(), binaryKey, token);
        try {
            executor.execute(() -> {
                try {
                    if (again != null) {
                        again.call();
                    }
                    else {
                        save(binaryKey, token, valueLoader.call());
                    }
                }
                catch (Throwable ex) {
                    // the lock stays until its lease ends, so a failing storage is not hammered
                    log.warn("Refresh failed for cache '{}', serving the old value", getName(), ex);
                }
            });
        }
        catch (RejectedExecutionException ex) {
            redis.release(binaryKey, token);
        }
    }

    private <T> T loadAndSave(Object key, byte[] binaryKey, String token, Callable<T> valueLoader) {
        T value;
        try {
            value = loadCacheValue(key, valueLoader);
        }
        catch (Throwable ex) {
            redis.release(binaryKey, token);
            throw ex;
        }
        save(binaryKey, token, value);
        return value;
    }

    private void save(byte[] binaryKey, String token, Object value) {
        Object storeValue = preProcessCacheValue(value);
        if (storeValue == null) {
            // null is not cacheable here: drop the old value rather than keep serving it
            redis.evict(binaryKey);
        }
        else if (!redis.save(binaryKey, token, serializeCacheValue(storeValue), expireMillis)) {
            log.warn("Discarded a load for cache '{}': the entry was changed, or the load outlived lock-lease",
                    getName());
        }
    }

    private RedisScripts.Read read(byte[] binaryKey, String token, boolean lockIfMissing) {
        return redis.read(binaryKey, token, leaseMillis, freshAboveMillis, expireMillis, lockIfMissing);
    }

    private byte[] serialize(Object value) {
        Object storeValue = preProcessCacheValue(value);
        if (storeValue == null) {
            throw new IllegalArgumentException("Cache '" + getName() + "' does not allow null values");
        }
        return serializeCacheValue(storeValue);
    }

    private Object value(byte[] stored) {
        return fromStoreValue(deserializeCacheValue(stored));
    }

    private byte[] binaryKey(Object key) {
        return serializeCacheKey(createCacheKey(key));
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
