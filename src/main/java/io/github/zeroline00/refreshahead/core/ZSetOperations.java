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
 * A cached Redis sorted set, for rankings and paging. Ranges work as in Redis: ranks start at 0, the end is
 * inclusive and -1 is the last one.
 */
public class ZSetOperations extends StructureOperations {

    ZSetOperations(CacheContext context, JsonElementSerializer json) {
        super(context, json);
    }

    /** Lowest score first. */
    public <T> List<Scored<T>> range(Object key, long start, long end, Class<T> type,
            Supplier<? extends List<? extends Scored<?>>> loader) {
        return rangeOfType(key, "ZRANGE", start, end, type, loader);
    }

    public <T> List<Scored<T>> range(Object key, long start, long end, ParameterizedTypeReference<T> type,
            Supplier<? extends List<? extends Scored<?>>> loader) {
        return rangeOfType(key, "ZRANGE", start, end, type.getType(), loader);
    }

    /** Highest score first. */
    public <T> List<Scored<T>> reverseRange(Object key, long start, long end, Class<T> type,
            Supplier<? extends List<? extends Scored<?>>> loader) {
        return rangeOfType(key, "ZREVRANGE", start, end, type, loader);
    }

    public OptionalLong rank(Object key, Object member, Supplier<? extends List<? extends Scored<?>>> loader) {
        return rankBy(key, "ZRANK", member, loader);
    }

    public OptionalLong reverseRank(Object key, Object member,
            Supplier<? extends List<? extends Scored<?>>> loader) {
        return rankBy(key, "ZREVRANK", member, loader);
    }

    public OptionalDouble score(Object key, Object member, Supplier<? extends List<? extends Scored<?>>> loader) {
        return read(key, loader, "ZADD", this::elements, ZSetOperations::number, "ZSCORE", json.write(member));
    }

    public long size(Object key, Supplier<? extends List<? extends Scored<?>>> loader) {
        return read(key, loader, "ZADD", this::elements, reply -> (Long) reply, "ZCARD");
    }

    /** Returns the new score, or nothing, and writes nothing, if the entry is not cached. */
    public OptionalDouble incrementScore(Object key, Object member, double delta) {
        RedisScripts.Result result = change(key, "ZINCRBY", List.of(raw(delta), json.write(member)));
        return result.applied() ? number(result.value()) : OptionalDouble.empty();
    }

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
