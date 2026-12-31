package io.github.zeroline00.refreshahead.annotation;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Caches the result as a Redis sorted set, refreshed ahead of expiry. The method must return a {@code List<Scored<T>>}, which comes back lowest score first.
 * Evict with Spring's {@code @CacheEvict}.
 */
@Documented
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface ZSetCacheable {

    /** A cache configured under {@code refresh-ahead.caches}. */
    String cacheNames();

    /** SpEL over the arguments, for example {@code #id}. Empty means the key {@code @Cacheable} would use. */
    String key() default "";
}
