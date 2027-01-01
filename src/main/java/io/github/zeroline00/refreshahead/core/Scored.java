package io.github.zeroline00.refreshahead.core;

/**
 * A member of a sorted set and its score.
 *
 * @param value the member
 * @param score the score
 * @param <T> the type of the member
 *
 *
 * @author zeroline00
 * @since 0.1.0
 */
public record Scored<T>(T value, double score) {
}
