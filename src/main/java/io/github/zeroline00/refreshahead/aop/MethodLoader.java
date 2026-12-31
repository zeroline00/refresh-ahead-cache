package io.github.zeroline00.refreshahead.aop;

import java.util.function.Supplier;

/** A loader that is the body of an annotated method, so a refresh can call the method again. */
public interface MethodLoader<T> extends Supplier<T> {
}
