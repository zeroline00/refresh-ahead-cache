package io.github.zeroline00.refreshahead.core;

import java.util.function.Function;
import java.util.function.Supplier;

import io.github.zeroline00.refreshahead.serializer.JsonElementSerializer;
import io.github.zeroline00.refreshahead.support.CacheContext;

/**
 * Data structure caches with the same refresh-ahead behaviour as {@code @Cacheable}. Each cache name is one
 * configured under {@code refresh-ahead.caches}; use one structure per name.
 */
public class RefreshAheadTemplate {

    private final Function<String, CacheContext> caches;

    private final Supplier<JsonElementSerializer> serializer;

    public RefreshAheadTemplate(Function<String, CacheContext> caches, Supplier<JsonElementSerializer> serializer) {
        this.caches = caches;
        this.serializer = serializer;
    }

    public HashOperations opsForHash(String cacheName) {
        return new HashOperations(caches.apply(cacheName), serializer.get());
    }

    public ListOperations opsForList(String cacheName) {
        return new ListOperations(caches.apply(cacheName), serializer.get());
    }

    public SetOperations opsForSet(String cacheName) {
        return new SetOperations(caches.apply(cacheName), serializer.get());
    }

    public ZSetOperations opsForZSet(String cacheName) {
        return new ZSetOperations(caches.apply(cacheName), serializer.get());
    }
}
