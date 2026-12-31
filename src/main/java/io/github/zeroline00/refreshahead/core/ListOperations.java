package io.github.zeroline00.refreshahead.core;

import java.lang.reflect.Type;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

import org.springframework.core.ParameterizedTypeReference;

import io.github.zeroline00.refreshahead.serializer.JsonElementSerializer;
import io.github.zeroline00.refreshahead.support.CacheContext;

/**
 * Operations on a cached Redis list, obtained from {@link RefreshAheadTemplate#opsForList}.
 *
 * <p>Indexes work as in Redis: they start at 0, the end of a range is inclusive and -1 is
 * the last element. A {@code null} list is cached as an empty one.
 *
 *
 * @author zeroline00
 * @since 0.1.0
 */
public class ListOperations extends StructureOperations {

    ListOperations(CacheContext context, JsonElementSerializer json) {
        super(context, json);
    }

    /**
     * Reads a range of elements.
     *
     * @param key the cache key
     * @param start the first index
     * @param end the last index, inclusive
     * @param type the type of the elements
     * @param <T> the type of the elements
     * @param loader loads the whole list when it is missing or due for refresh
     * @return the elements in the range
     */
    public <T> List<T> range(Object key, long start, long end, Class<T> type, Supplier<? extends List<?>> loader) {
        return rangeOfType(key, start, end, type, loader);
    }

    /**
     * Reads a range of elements of a generic type.
     *
     * @param key the cache key
     * @param start the first index
     * @param end the last index, inclusive
     * @param type the type of the elements
     * @param <T> the type of the elements
     * @param loader loads the whole list when it is missing or due for refresh
     * @return the elements in the range
     */
    public <T> List<T> range(Object key, long start, long end, ParameterizedTypeReference<T> type,
            Supplier<? extends List<?>> loader) {
        return rangeOfType(key, start, end, type.getType(), loader);
    }

    /**
     * Reads the element at an index.
     *
     * @param key the cache key
     * @param index the index
     * @param type the type of the element
     * @param <T> the type of the element
     * @param loader loads the whole list when it is missing or due for refresh
     * @return the element, or empty if the index is out of range
     */
    public <T> Optional<T> get(Object key, long index, Class<T> type, Supplier<? extends List<?>> loader) {
        return read(key, loader, "RPUSH", this::elements,
                reply -> Optional.ofNullable(json.<T>read(reply, type)), "LINDEX", raw(index));
    }

    /**
     * Returns the number of elements.
     *
     * @param key the cache key
     * @param loader loads the whole list when it is missing or due for refresh
     * @return the length of the list
     */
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
