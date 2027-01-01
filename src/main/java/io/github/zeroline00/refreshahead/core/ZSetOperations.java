package io.github.zeroline00.refreshahead.core;

import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalDouble;
import java.util.OptionalLong;
import java.util.function.Supplier;

import org.springframework.core.ParameterizedTypeReference;

import io.github.zeroline00.refreshahead.serializer.JsonElementSerializer;
import io.github.zeroline00.refreshahead.support.CacheContext;
import io.github.zeroline00.refreshahead.support.RedisScripts;

/**
 * Operations on a cached Redis sorted set, for rankings and paging. Obtained from
 * {@link RefreshAheadTemplate#opsForZSet}.
 *
 * <p>Ranges work as in Redis: ranks start at 0, the end is inclusive and -1 is the last
 * one, so the top ten of {@link #reverseRange} is 0 to 9. A {@code null} list is cached as
 * an empty sorted set.
 *
 *
 * @author zeroline00
 * @since 0.1.0
 */
public class ZSetOperations extends StructureOperations {

    ZSetOperations(CacheContext context, JsonElementSerializer json) {
        super(context, json);
    }

    /**
     * Reads a range of ranks, lowest score first.
     *
     * @param key the cache key
     * @param start the first rank
     * @param end the last rank, inclusive
     * @param type the type of the members
     * @param <T> the type of the members
     * @param loader loads the whole sorted set when it is missing or due for refresh
     * @return the members and scores
     */
    public <T> List<Scored<T>> range(Object key, long start, long end, Class<T> type,
            Supplier<? extends List<? extends Scored<?>>> loader) {
        return rangeOfType(key, "ZRANGE", start, end, type, loader);
    }

    /**
     * Reads a range of ranks of a generic type, lowest score first.
     *
     * @param key the cache key
     * @param start the first rank
     * @param end the last rank, inclusive
     * @param type the type of the members
     * @param <T> the type of the members
     * @param loader loads the whole sorted set when it is missing or due for refresh
     * @return the members and scores
     */
    public <T> List<Scored<T>> range(Object key, long start, long end, ParameterizedTypeReference<T> type,
            Supplier<? extends List<? extends Scored<?>>> loader) {
        return rangeOfType(key, "ZRANGE", start, end, type.getType(), loader);
    }

    /**
     * Reads a range of ranks, highest score first.
     *
     * @param key the cache key
     * @param start the first rank
     * @param end the last rank, inclusive
     * @param type the type of the members
     * @param <T> the type of the members
     * @param loader loads the whole sorted set when it is missing or due for refresh
     * @return the members and scores
     */
    public <T> List<Scored<T>> reverseRange(Object key, long start, long end, Class<T> type,
            Supplier<? extends List<? extends Scored<?>>> loader) {
        return rangeOfType(key, "ZREVRANGE", start, end, type, loader);
    }

    /**
     * Returns the rank of a member counted from the lowest score.
     *
     * @param key the cache key
     * @param member the member
     * @param loader loads the whole sorted set when it is missing or due for refresh
     * @return the rank starting at 0, or empty if it is not a member
     */
    public OptionalLong rank(Object key, Object member, Supplier<? extends List<? extends Scored<?>>> loader) {
        return rankBy(key, "ZRANK", member, loader);
    }

    /**
     * Returns the rank of a member counted from the highest score.
     *
     * @param key the cache key
     * @param member the member
     * @param loader loads the whole sorted set when it is missing or due for refresh
     * @return the rank starting at 0, or empty if it is not a member
     */
    public OptionalLong reverseRank(Object key, Object member,
            Supplier<? extends List<? extends Scored<?>>> loader) {
        return rankBy(key, "ZREVRANK", member, loader);
    }

    /**
     * Returns the score of a member.
     *
     * @param key the cache key
     * @param member the member
     * @param loader loads the whole sorted set when it is missing or due for refresh
     * @return the score, or empty if it is not a member
     */
    public OptionalDouble score(Object key, Object member, Supplier<? extends List<? extends Scored<?>>> loader) {
        return read(key, loader, "ZADD", this::elements, ZSetOperations::number, "ZSCORE", json.write(member));
    }

    /**
     * Returns the number of members.
     *
     * @param key the cache key
     * @param loader loads the whole sorted set when it is missing or due for refresh
     * @return the size of the sorted set
     */
    public long size(Object key, Supplier<? extends List<? extends Scored<?>>> loader) {
        return read(key, loader, "ZADD", this::elements, reply -> (Long) reply, "ZCARD");
    }

    /**
     * Adds to the score of a member of a cached sorted set, adding the member if necessary.
     * The entry keeps its expiry, and a load that is running is discarded.
     *
     * @param key the cache key
     * @param member the member
     * @param delta the amount to add
     * @return the new score, or empty, with nothing written, if the entry is not cached
     */
    public OptionalDouble incrementScore(Object key, Object member, double delta) {
        RedisScripts.Result result = change(key, "ZINCRBY", List.of(raw(delta), json.write(member)));
        return result.applied() ? number(result.value()) : OptionalDouble.empty();
    }

    /**
     * Removes members from a cached sorted set. The entry keeps its expiry, and a load that
     * is running is discarded.
     *
     * @param key the cache key
     * @param members the members to remove
     * @return {@code true} if the entry was cached and there was something to ask Redis to remove
     */
    public boolean remove(Object key, Object... members) {
        return changeAll(key, "ZREM", List.of(members), json::write);
    }

    private <T> List<Scored<T>> rangeOfType(Object key, String command, long start, long end, Type type,
            Supplier<? extends List<? extends Scored<?>>> loader) {
        return read(key, loader, "ZADD", this::elements, reply -> {
            List<?> flat = (List<?>) reply;
            List<Scored<T>> result = new ArrayList<>();
            for (int i = 0; i < flat.size(); i += 2) {
                result.add(new Scored<>(json.read(flat.get(i), type), number(flat.get(i + 1)).getAsDouble()));
            }
            return result;
        }, command, raw(start), raw(end), raw("WITHSCORES"));
    }

    private OptionalLong rankBy(Object key, String command, Object member,
            Supplier<? extends List<? extends Scored<?>>> loader) {
        return read(key, loader, "ZADD", this::elements,
                reply -> reply == null ? OptionalLong.empty() : OptionalLong.of((Long) reply), command,
                json.write(member));
    }

    private List<byte[]> elements(List<? extends Scored<?>> loaded) {
        List<byte[]> elements = new ArrayList<>();
        if (loaded != null) {
            for (Scored<?> scored : loaded) {
                elements.add(raw(scored.score()));
                elements.add(json.write(scored.value()));
            }
        }
        return elements;
    }

    private static OptionalDouble number(Object reply) {
        if (reply == null) {
            return OptionalDouble.empty();
        }
        String value = text(reply);
        return OptionalDouble.of(switch (value) {
            case "inf" -> Double.POSITIVE_INFINITY;
            case "-inf" -> Double.NEGATIVE_INFINITY;
            default -> Double.parseDouble(value);
        });
    }
}
