package io.github.zeroline00.refreshahead.support;

import java.util.function.Function;

/**
 * Internal: what the data structure operations need from a configured cache.
 *
 * @param cacheName the cache name
 * @param redis the scripts bound to the cache's writer
 * @param engine decides who loads, waits and refreshes
 * @param keys turns a cache key into the Redis key
 * @param leaseMillis how long a lock lasts
 * @param freshAboveMillis a value is fresh while its remaining time to live is above this
 * @param expireMillis the time to live of a stored value
 *
 *
 * @author zeroline00
 * @since 0.1.0
 */
public record CacheContext(String cacheName, RedisScripts redis, RefreshEngine engine,
        Function<Object, byte[]> keys, long leaseMillis, long freshAboveMillis, long expireMillis) {
}
