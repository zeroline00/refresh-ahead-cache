package io.github.zeroline00.refreshahead.support;

import java.util.function.Function;

/** What the data structure operations need from a configured cache. */
public record CacheContext(String cacheName, RedisScripts redis, RefreshEngine engine,
        Function<Object, byte[]> keys, long leaseMillis, long freshAboveMillis, long expireMillis) {
}
