package io.github.zeroline00.refreshahead.cache;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.cache.support.SimpleValueWrapper;
import org.springframework.data.redis.cache.RedisCache;
import org.springframework.data.redis.cache.RedisCacheConfiguration;
import org.springframework.data.redis.cache.RedisCacheWriter;

import io.github.zeroline00.refreshahead.aop.MethodReplay;
import io.github.zeroline00.refreshahead.core.RefreshAheadExecutor;
import io.github.zeroline00.refreshahead.support.CacheContext;
import io.github.zeroline00.refreshahead.support.RedisScripts;
import io.github.zeroline00.refreshahead.support.RefreshEngine;

/**
 * A {@link RedisCache} whose values are reloaded before they expire. A value older than refresh-after is
 * still served, and whoever takes the lock first reloads it. Redis deletes it at expire-after.
 */
public class RefreshAheadCache extends RedisCache {

    private static final Logger log = LoggerFactory.getLogger(RefreshAheadCache.class);

    private final CacheContext context;

    public RefreshAheadCache(String name, RedisCacheWriter writer, RedisCacheConfiguration configuration,
            Duration refreshAfter, Duration expireAfter, Duration lockLease, Duration waitTimeout,
            RefreshAheadExecutor executor, MethodReplay replay) {
        super(name, writer, configuration);
        this.context = new CacheContext(name, new RedisScripts(writer),
                new RefreshEngine(executor, replay, waitTimeout.toNanos()), this::binaryKey, lockLease.toMillis(),
                expireAfter.toMillis() - refreshAfter.toMillis(), expireAfter.toMillis());
    }

    /** Internal: used by the data structure operations of this library. */
    public CacheContext context() {
        return context;
    }

    /** What {@code @Cacheable(sync = true)} and {@code cache.get(key, loader)} call. */
    @Override
    @SuppressWarnings("unchecked")
    public <T> T get(Object key, Callable<T> valueLoader) {
        byte[] binaryKey = binaryKey(key);
        return (T) context.engine().get(new StringEntry(binaryKey), () -> loadCacheValue(key, valueLoader),
                valueLoader);
    }

    /**
     * What {@code cache.get(key)} and {@code @Cacheable} without {@code sync} use. There is no loader here, so
     * the caller that takes the lock on an old value is told it is missing, and its put stores the new one.
     */
    @Override
    protected Object lookup(Object key) {
        RedisScripts.Read read = read(binaryKey(key), UUID.randomUUID().toString(), false);
        boolean reload = read.state() == RedisScripts.State.STALE_LOCKED;
        return read.value() == null || reload ? null : deserializeCacheValue((byte[]) read.value());
    }

    @Override
    public void put(Object key, Object value) {
        context.redis().put(binaryKey(key), serialize(value), context.expireMillis());
    }

    @Override
    public ValueWrapper putIfAbsent(Object key, Object value) {
        byte[] existing = context.redis().putIfAbsent(binaryKey(key), serialize(value), context.expireMillis());
        return existing == null ? null : new SimpleValueWrapper(value(existing));
    }

    @Override
    public void evict(Object key) {
        context.redis().evict(binaryKey(key));
    }

    @Override
    public boolean evictIfPresent(Object key) {
        return context.redis().evict(binaryKey(key));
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
        for (String suffix : new String[] { ":lock", ":meta" }) {
            getCacheWriter().invalidate(getName(), serializeCacheKey("{" + prefix + "*}" + suffix));
            getCacheWriter().invalidate(getName(), serializeCacheKey(prefix + "*" + suffix));
        }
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

    private RedisScripts.Read read(byte[] binaryKey, String token, boolean lockIfMissing) {
        return context.redis().read(binaryKey, token, context.leaseMillis(), context.freshAboveMillis(),
                context.expireMillis(), lockIfMissing);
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

    /** The value kept as one Redis string, in the ordinary {@link RedisCache} format. */
    private final class StringEntry implements RefreshEngine.Entry<Object, Object> {

        private final byte[] key;

        StringEntry(byte[] key) {
            this.key = key;
        }

        @Override
        public String cacheName() {
            return getName();
        }

        @Override
        public byte[] key() {
            return key;
        }

        @Override
        public RedisScripts.Read read(String token) {
            return RefreshAheadCache.this.read(key, token, true);
        }

        @Override
        public Object decode(Object stored) {
            return value((byte[]) stored);
        }

        @Override
        public Object store(String token, Object loaded) {
            Object storeValue = preProcessCacheValue(loaded);
            if (storeValue == null) {
                // null is not cacheable here: drop the old value rather than keep serving it
                context.redis().evict(key);
            }
            else if (!context.redis().save(key, token, serializeCacheValue(storeValue), context.expireMillis())) {
                log.warn("Discarded a load for cache '{}': the entry was changed, or the load outlived lock-lease",
                        getName());
            }
            return loaded;
        }

        @Override
        public Object unstored(Object loaded) {
            return loaded;
        }

        @Override
        public void release(String token) {
            context.redis().release(key, token);
        }
    }
}
