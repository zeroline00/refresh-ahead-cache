package io.github.zeroline00.refreshahead.annotation;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Caches the result of a method as a Redis sorted set, refreshed ahead of expiry.
 *
 * <p>The method must be declared to return {@code List<Scored<T>>}:
 *
 * <pre class="code">
 * &#064;ZSetCacheable(cacheNames = "example", key = "#p0")
 * public List&lt;Scored&lt;String&gt;&gt; ranking(String board) {
 *     // load the whole sorted set
 * }</pre>
 *
 * <p>The result comes back lowest score first, whatever order the method returned it in.
 * A {@code null} result is cached as an empty list.
 *
 * <p>A call always returns the whole sorted set. To read part of it, use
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
public @interface ZSetCacheable {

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
