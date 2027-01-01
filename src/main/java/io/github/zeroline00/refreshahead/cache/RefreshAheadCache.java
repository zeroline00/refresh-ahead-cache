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
import org.springframework.data.redis.cache.CacheStatistics;

import io.github.zeroline00.refreshahead.aop.MethodReplay;
import io.github.zeroline00.refreshahead.core.RefreshAheadExecutor;
import io.github.zeroline00.refreshahead.support.CacheContext;
import io.github.zeroline00.refreshahead.support.RedisScripts;
import io.github.zeroline00.refreshahead.support.RefreshEngine;

/**
 * A {@link RedisCache} whose values are reloaded before they expire.
 *
 * <p>A value older than refresh-after is still served, and whoever takes the lock first
 * reloads it. Redis deletes it at expire-after, which replaces the time-to-live of the
 * {@link RedisCacheConfiguration}. Values are stored in the ordinary {@code RedisCache}
 * format.
 *
 * <p>How much protection a caller gets depends on the method it uses:
 *
 * <ul>
 * <li>{@link #get(Object, Callable)}, which {@code @Cacheable(sync = true)} uses: an old
 * value is returned at once and reloaded in the background. When there is no value, one
 * caller loads and the others wait. A load is stored only if the entry has not been
 * written or evicted meanwhile.</li>
 * <li>{@link #get(Object)}, which {@code @Cacheable} without {@code sync} uses: the caller
 * that takes the lock on an old value is told the value is missing, and is expected to
 * load and {@link #put} it.</li>
 * </ul>
 *
 * <p>{@link #getStatistics()} counts gets, hits, misses, puts and evictions, whether or
 * not statistics are enabled on the cache manager. Removals by {@link #clear()} are not
 * counted.
 *
 * <p>{@code CompletableFuture} and reactive return types are not supported.
 *
 *
 * @author zeroline00
 * @since 0.1.0
 */
public class RefreshAheadCache extends RedisCache {

    private static final Logger log = LoggerFactory.getLogger(RefreshAheadCache.class);

    private final CacheContext context;

    /**
     * Creates the cache. Auto-configuration does this for every cache listed under
     * {@code refresh-ahead.caches}.
     *
     * @param name the cache name
     * @param writer the writer of the cache being replaced
     * @param configuration the configuration of the cache being replaced
     * @param refreshAfter the age at which a value is reloaded; shorter than
     * {@code expireAfter}
     * @param expireAfter the age at which Redis deletes a value
     * @param lockLease how long one caller may take to load before another may try
     * @param waitTimeout how long a caller waits for someone else's load
     * @param executor runs the background refreshes
     * @param replay repeats cached method calls for background refreshes
     */
    public RefreshAheadCache(String name, RedisCacheWriter writer, RedisCacheConfiguration configuration,
            Duration refreshAfter, Duration expireAfter, Duration lockLease, Duration waitTimeout,
            RefreshAheadExecutor executor, MethodReplay replay) {
        super(name, writer, configuration);
        this.context = new CacheContext(name, new RedisScripts(writer),
                new RefreshEngine(name, executor, replay, waitTimeout.toNanos()), this::binaryKey, lockLease.toMillis(),
                expireAfter.toMillis() - refreshAfter.toMillis(), expireAfter.toMillis());
    }

    /**
     * Internal: what the data structure operations of this library need from this cache.
     *
     * @return the context of this cache
     */
    public CacheContext context() {
        return context;
    }

    /**
     * Returns the value for the key, loading it if necessary. This is what
     * {@code @Cacheable(sync = true)} calls.
     *
     * <p>If another caller is loading a missing value for longer than the wait timeout, this
     * caller runs the loader itself and does not store the result.
     *
     * @param key the cache key
     * @param valueLoader loads the value
     * @return the cached or loaded value
     * @throws org.springframework.cache.Cache.ValueRetrievalException if the loader fails on
     * the calling thread; a failed background refresh is only logged
     */
    @Override
    @SuppressWarnings("unchecked")
    public <T> T get(Object key, Callable<T> valueLoader) {
        byte[] binaryKey = binaryKey(key);
        return (T) context.engine().get(new StringEntry(binaryKey), () -> loadCacheValue(key, valueLoader),
                valueLoader);
    }

    /**
     * Reads a value when there is no loader, as {@code cache.get(key)} and {@code @Cacheable}
     * without {@code sync} do.
     *
     * <p>Once per refresh period, the caller that takes the lock on a value due for refresh
     * gets {@code null} although the value is still in Redis, so that it loads and puts a new
     * one. Code that only reads, and treats {@code null} as "does not exist", has to allow for
     * this.
     *
     * @param key the cache key
     * @return the stored value, or {@code null} if it is missing or this caller should reload
     */
    @Override
    protected Object lookup(Object key) {
        RedisScripts.Read read = read(binaryKey(key), UUID.randomUUID().toString(), false);
        boolean reload = read.state() == RedisScripts.State.STALE_LOCKED;
        boolean missing = read.value() == null || reload;
        context.engine().countGet(!missing);
        return missing ? null : deserializeCacheValue((byte[]) read.value());
    }

    /**
     * Stores a value with a new expire-after and releases any lock on the key, so that a load
     * that started earlier cannot overwrite it.
     *
     * @throws IllegalArgumentException if the value is {@code null} and the cache does not
     * allow null values
     */
    @Override
    public void put(Object key, Object value) {
        context.redis().put(binaryKey(key), serialize(value), context.expireMillis());
        context.engine().countPut();
    }

    /**
     * Stores a value only if the key has none. The check and the write are atomic.
     *
     * @return {@code null} if the value was stored, otherwise the value already there
     */
    @Override
    public ValueWrapper putIfAbsent(Object key, Object value) {
        byte[] existing = context.redis().putIfAbsent(binaryKey(key), serialize(value), context.expireMillis());
        if (existing == null) {
            context.engine().countPut();
            return null;
        }
        return new SimpleValueWrapper(value(existing));
    }

    /**
     * Removes the value and its lock, so that a load that is still running is discarded.
     */
    @Override
    public void evict(Object key) {
        evictIfPresent(key);
    }

    /**
     * Like {@link #evict}, and reports whether there was anything to remove.
     *
     * @return {@code true} if the key had a value
     */
    @Override
    public boolean evictIfPresent(Object key) {
        boolean evicted = context.redis().evict(binaryKey(key));
        if (evicted) {
            context.engine().countDelete();
        }
        return evicted;
    }

    /**
     * Removes all entries of this cache.
     *
     * @see #invalidate()
     */
    @Override
    public void clear() {
        invalidate();
    }

    /**
     * Removes all entries of this cache before returning. Locks and markers are removed first,
     * so that no load that is still running can store after the values are gone. The keys are
     * found by pattern, according to the writer's batch strategy.
     *
     * @return {@code true} if the cache had entries
     */
    @Override
    public boolean invalidate() {
        // locks go first, so that no load that is still running can store after the values are gone
        String prefix = getCacheConfiguration().usePrefix()
                ? getCacheConfiguration().getKeyPrefixFor(getName()) : "";
        for (String suffix : new String[] { ":lock", ":meta" }) {
            getCacheWriter().invalidate(getName(), serializeCacheKey("{" + prefix + "*}" + suffix));
            getCacheWriter().invalidate(getName(), serializeCacheKey("{*}" + prefix + "*" + suffix));
        }
        return super.invalidate();
    }

    /**
     * Returns what this cache has counted since it was created.
     *
     * @return the statistics
     */
    @Override
    public CacheStatistics getStatistics() {
        return context.engine().statistics();
    }

    /**
     * Not supported yet.
     *
     * @throws UnsupportedOperationException always
     */
    @Override
    public CompletableFuture<ValueWrapper> retrieve(Object key) {
        throw asyncNotSupported();
    }

    /**
     * Not supported yet.
     *
     * @throws UnsupportedOperationException always
     */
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
                if (context.redis().drop(key, token)) {
                    context.engine().countDelete();
                }
            }
            else if (context.redis().save(key, token, serializeCacheValue(storeValue), context.expireMillis())) {
                context.engine().countPut();
            }
            else {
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
