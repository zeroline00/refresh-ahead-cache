package io.github.zeroline00.refreshahead.annotation;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Caches the result of a method as a Redis hash, refreshed ahead of expiry.
 *
 * <p>The method must be declared to return {@code Map<String, V>}:
 *
 * <pre class="code">
 * &#064;HashCacheable(cacheNames = "example", key = "#p0")
 * public Map&lt;String, Product&gt; products(String category) {
 *     // load the whole hash
 * }</pre>
 *
 * <p>The map keys become hash field names, so they have to be strings. A {@code null}
 * result is cached as an empty map.
 *
 * <p>A call always returns the whole hash. To read part of it, use
 * {@link io.github.zeroline00.refreshahead.core.RefreshAheadTemplate}.
 *
 * <p>A background refresh calls the method again through its proxy, with the same
 * arguments, on another thread. Thread-bound state such as a security context or the
 * logging MDC is not carried over.
 *
 * <p>Evict with Spring's {@code @CacheEvict}. Use one cache name for one structure only.
 *
 * @author zeroline00
 * @since 0.1.0
 */
@Documented
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface HashCacheable {

    /**
     * The cache to use. It has to be configured under {@code refresh-ahead.caches}.
     * @return the cache name
     */
    String cacheNames();

    /**
     * SpEL expression over the method arguments that gives the cache key, for example
     * {@code #id} or {@code #p0}. The root object is the target bean, so the
     * {@code #root.methodName} style properties of {@code @Cacheable} are not available.
     * <p>Empty means the key that Spring's {@code SimpleKeyGenerator} makes from the
     * arguments. A custom {@code KeyGenerator} is not consulted.
     * @return the key expression
     */
    String key() default "";
}
