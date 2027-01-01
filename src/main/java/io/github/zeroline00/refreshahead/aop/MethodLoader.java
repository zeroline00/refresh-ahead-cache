package io.github.zeroline00.refreshahead.aop;

import java.util.function.Supplier;

/**
 * Marks a loader that is the body of an annotated method, so that a background refresh can
 * call the method again instead of running the loader on its own.
 *
 * @param <T> the type of the loaded value
 *
 *
 * @author zeroline00
 * @since 0.1.0
 */
public interface MethodLoader<T> extends Supplier<T> {
}
