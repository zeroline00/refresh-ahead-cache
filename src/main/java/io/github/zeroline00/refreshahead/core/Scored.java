package io.github.zeroline00.refreshahead.core;

/** A member of a sorted set and its score. */
public record Scored<T>(T value, double score) {
}
