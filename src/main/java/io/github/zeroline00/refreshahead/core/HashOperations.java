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
 * A cached Redis hash. The loader returns the whole map. It can be the fields of one object, or many records
 * of which each is one field; either way it expires and is refreshed as a whole.
 */
public class HashOperations extends StructureOperations {

    HashOperations(CacheContext context, JsonElementSerializer json) {
        super(context, json);
    }

    public <T> Optional<T> get(Object key, String field, Class<T> type, Supplier<? extends Map<String, ?>> loader) {
        return read(key, loader, "HSET", this::elements,
                reply -> Optional.ofNullable(json.<T>read(reply, type)), "HGET", raw(field));
    }

    /** Fields that are not there are left out of the result. */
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

    public <T> Map<String, T> entries(Object key, Class<T> type, Supplier<? extends Map<String, ?>> loader) {
        return entriesOfType(key, type, loader);
    }

    public <T> Map<String, T> entries(Object key, ParameterizedTypeReference<T> type,
            Supplier<? extends Map<String, ?>> loader) {
        return entriesOfType(key, type.getType(), loader);
    }

    public long size(Object key, Supplier<? extends Map<String, ?>> loader) {
        return read(key, loader, "HSET", this::elements, reply -> (Long) reply, "HLEN");
    }

    /** Sets a field of a cached entry. Returns false, and writes nothing, if the entry is not cached. */
    public boolean put(Object key, String field, Object value) {
        return change(key, "HSET", List.of(raw(field), json.write(value))).applied();
    }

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
