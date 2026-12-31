package io.github.zeroline00.refreshahead.core;

import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

import org.springframework.core.ParameterizedTypeReference;

import io.github.zeroline00.refreshahead.serializer.JsonElementSerializer;
import io.github.zeroline00.refreshahead.support.CacheContext;

/**
 * Operations on a cached Redis hash, obtained from {@link RefreshAheadTemplate#opsForHash}.
 *
 * <p>The loader returns the whole map. The hash can hold the fields of one object, or many
 * records of which each is one field; either way it expires and is refreshed as a whole.
 * A {@code null} map is cached as an empty hash.
 *
 *
 * @author zeroline00
 * @since 0.1.0
 */
public class HashOperations extends StructureOperations {

    HashOperations(CacheContext context, JsonElementSerializer json) {
        super(context, json);
    }

    /**
     * Reads one field.
     *
     * @param key the cache key
     * @param field the field name
     * @param type the type of the value
     * @param <T> the type of the value
     * @param loader loads the whole hash when it is missing or due for refresh
     * @return the value, or empty if the hash has no such field
     */
    public <T> Optional<T> get(Object key, String field, Class<T> type, Supplier<? extends Map<String, ?>> loader) {
        return read(key, loader, "HSET", this::elements,
                reply -> Optional.ofNullable(json.<T>read(reply, type)), "HGET", raw(field));
    }

    /**
     * Reads several fields at once. Fields that are not there are left out of the result. An
     * empty field list returns an empty map without reading or loading anything.
     *
     * @param key the cache key
     * @param fields the field names
     * @param type the type of the values
     * @param <T> the type of the values
     * @param loader loads the whole hash when it is missing or due for refresh
     * @return the found fields, in the order asked for
     */
    public <T> Map<String, T> multiGet(Object key, Collection<String> fields, Class<T> type,
            Supplier<? extends Map<String, ?>> loader) {
        List<String> names = List.copyOf(fields);
        if (names.isEmpty()) {
            return new LinkedHashMap<>();
        }
        return read(key, loader, "HSET", this::elements, reply -> {
            List<?> values = (List<?>) reply;
            Map<String, T> result = new LinkedHashMap<>();
            for (int i = 0; i < names.size(); i++) {
                if (values.get(i) != null) {
                    result.put(names.get(i), json.read(values.get(i), type));
                }
            }
            return result;
        }, "HMGET", names.stream().map(StructureOperations::raw).toArray(byte[][]::new));
    }

    /**
     * Reads all fields.
     *
     * @param key the cache key
     * @param type the type of the values
     * @param <T> the type of the values
     * @param loader loads the whole hash when it is missing or due for refresh
     * @return all fields and values
     */
    public <T> Map<String, T> entries(Object key, Class<T> type, Supplier<? extends Map<String, ?>> loader) {
        return entriesOfType(key, type, loader);
    }

    /**
     * Reads all fields, for values of a generic type.
     *
     * @param key the cache key
     * @param type the type of the values
     * @param <T> the type of the values
     * @param loader loads the whole hash when it is missing or due for refresh
     * @return all fields and values
     */
    public <T> Map<String, T> entries(Object key, ParameterizedTypeReference<T> type,
            Supplier<? extends Map<String, ?>> loader) {
        return entriesOfType(key, type.getType(), loader);
    }

    /**
     * Returns the number of fields.
     *
     * @param key the cache key
     * @param loader loads the whole hash when it is missing or due for refresh
     * @return the number of fields
     */
    public long size(Object key, Supplier<? extends Map<String, ?>> loader) {
        return read(key, loader, "HSET", this::elements, reply -> (Long) reply, "HLEN");
    }

    /**
     * Sets a field of a cached entry. The entry keeps its expiry, and a load that is running
     * is discarded. Nothing is written if the entry is not cached.
     *
     * @param key the cache key
     * @param field the field name
     * @param value the new value
     * @return {@code true} if the field was written
     */
    public boolean put(Object key, String field, Object value) {
        return change(key, "HSET", List.of(raw(field), json.write(value))).applied();
    }

    /**
     * Deletes fields of a cached entry. The entry keeps its expiry, and a load that is
     * running is discarded.
     *
     * @param key the cache key
     * @param fields the field names
     * @return {@code true} if the entry was cached and there was something to ask Redis to delete;
     * not whether any of the fields existed
     */
    public boolean delete(Object key, String... fields) {
        return changeAll(key, "HDEL", Arrays.asList(fields), StructureOperations::raw);
    }

    private <T> Map<String, T> entriesOfType(Object key, Type type, Supplier<? extends Map<String, ?>> loader) {
        return read(key, loader, "HSET", this::elements, reply -> {
            List<?> flat = (List<?>) reply;
            Map<String, T> result = new LinkedHashMap<>();
            for (int i = 0; i < flat.size(); i += 2) {
                result.put(text(flat.get(i)), json.read(flat.get(i + 1), type));
            }
            return result;
        }, "HGETALL");
    }

    private List<byte[]> elements(Map<String, ?> loaded) {
        List<byte[]> elements = new ArrayList<>();
        if (loaded != null) {
            loaded.forEach((field, value) -> {
                elements.add(raw(field));
                elements.add(json.write(value));
            });
        }
        return elements;
    }
}
