package io.github.zeroline00.refreshahead.core;

import java.util.function.Function;
import java.util.function.Supplier;

import io.github.zeroline00.refreshahead.serializer.JsonElementSerializer;
import io.github.zeroline00.refreshahead.support.CacheContext;

/**
 * Entry point for data structure caches with the same refresh-ahead behaviour as
 * {@code @Cacheable}. Auto-configured as a bean.
 *
 * <p>Every read takes a loader that returns the <em>whole</em> structure; Redis then runs
 * the requested command on it:
 *
 * <pre class="code">
 * Optional&lt;Product&gt; product = template.opsForHash("products")
 *         .get(categoryId, productId, Product.class, () -&gt; repository.findByCategory(categoryId));</pre>
 *
 * <p>Each cache name is one configured under {@code refresh-ahead.caches}. Use one
 * structure per name. Elements are stored as JSON, which needs Jackson 3.
 *
 * <p>A loader given to these operations is also run by background refreshes, on another
 * thread and outside the caller's transaction. It should open what it needs itself and
 * must not depend on request-scoped state.
 *
 *
 * @author zeroline00
 * @since 0.1.0
 */
public class RefreshAheadTemplate {

    private final Function<String, CacheContext> caches;

    private final Supplier<JsonElementSerializer> serializer;

    /**
     * Creates the template.
     *
     * @param caches looks up a refresh-ahead cache by name
     * @param serializer supplies the element serializer on first use
     */
    public RefreshAheadTemplate(Function<String, CacheContext> caches, Supplier<JsonElementSerializer> serializer) {
        this.caches = caches;
        this.serializer = serializer;
    }

    /**
     * Returns the operations on a hash cache.
     *
     * @param cacheName a cache configured under {@code refresh-ahead.caches}
     * @return the hash operations
     * @throws IllegalStateException if the name is not a refresh-ahead cache, or Jackson is
     * missing
     */
    public HashOperations opsForHash(String cacheName) {
        return new HashOperations(caches.apply(cacheName), serializer.get());
    }

    /**
     * Returns the operations on a list cache.
     *
     * @param cacheName a cache configured under {@code refresh-ahead.caches}
     * @return the list operations
     * @throws IllegalStateException if the name is not a refresh-ahead cache, or Jackson is
     * missing
     */
    public ListOperations opsForList(String cacheName) {
        return new ListOperations(caches.apply(cacheName), serializer.get());
    }

    /**
     * Returns the operations on a set cache.
     *
     * @param cacheName a cache configured under {@code refresh-ahead.caches}
     * @return the set operations
     * @throws IllegalStateException if the name is not a refresh-ahead cache, or Jackson is
     * missing
     */
    public SetOperations opsForSet(String cacheName) {
        return new SetOperations(caches.apply(cacheName), serializer.get());
    }

    /**
     * Returns the operations on a sorted set cache.
     *
     * @param cacheName a cache configured under {@code refresh-ahead.caches}
     * @return the sorted set operations
     * @throws IllegalStateException if the name is not a refresh-ahead cache, or Jackson is
     * missing
     */
    public ZSetOperations opsForZSet(String cacheName) {
        return new ZSetOperations(caches.apply(cacheName), serializer.get());
    }
}
