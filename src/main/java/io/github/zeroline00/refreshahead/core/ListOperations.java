package io.github.zeroline00.refreshahead.core;

import java.lang.reflect.Type;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

import org.springframework.core.ParameterizedTypeReference;

import io.github.zeroline00.refreshahead.serializer.JsonElementSerializer;
import io.github.zeroline00.refreshahead.support.CacheContext;

/** A cached Redis list. Indexes work as in Redis: the end is inclusive and -1 is the last element. */
public class ListOperations extends StructureOperations {

    ListOperations(CacheContext context, JsonElementSerializer json) {
        super(context, json);
    }

    public <T> List<T> range(Object key, long start, long end, Class<T> type, Supplier<? extends List<?>> loader) {
        return rangeOfType(key, start, end, type, loader);
    }

    public <T> List<T> range(Object key, long start, long end, ParameterizedTypeReference<T> type,
            Supplier<? extends List<?>> loader) {
        return rangeOfType(key, start, end, type.getType(), loader);
    }

    public <T> Optional<T> get(Object key, long index, Class<T> type, Supplier<? extends List<?>> loader) {
        return read(key, loader, "RPUSH", this::elements,
                reply -> Optional.ofNullable(json.<T>read(reply, type)), "LINDEX", raw(index));
    }

    public long size(Object key, Supplier<? extends List<?>> loader) {
        return read(key, loader, "RPUSH", this::elements, reply -> (Long) reply, "LLEN");
    }

    private <T> List<T> rangeOfType(Object key, long start, long end, Type type,
            Supplier<? extends List<?>> loader) {
        return read(key, loader, "RPUSH", this::elements, reply -> this.<T>decodeAll(reply, type), "LRANGE",
                raw(start), raw(end));
    }

    private List<byte[]> elements(List<?> loaded) {
        return loaded == null ? List.of() : loaded.stream().map(json::write).toList();
    }
}
