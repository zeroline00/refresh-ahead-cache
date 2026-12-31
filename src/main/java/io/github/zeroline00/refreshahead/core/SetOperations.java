package io.github.zeroline00.refreshahead.core;

import java.lang.reflect.Type;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;

import org.springframework.core.ParameterizedTypeReference;

import io.github.zeroline00.refreshahead.serializer.JsonElementSerializer;
import io.github.zeroline00.refreshahead.support.CacheContext;

/** A cached Redis set. Members are compared by their JSON form. */
public class SetOperations extends StructureOperations {

    SetOperations(CacheContext context, JsonElementSerializer json) {
        super(context, json);
    }

    public boolean contains(Object key, Object member, Supplier<? extends Collection<?>> loader) {
        return read(key, loader, "SADD", this::elements, reply -> (Long) reply == 1, "SISMEMBER",
                json.write(member));
    }

    public <T> Set<T> members(Object key, Class<T> type, Supplier<? extends Collection<?>> loader) {
        return membersOfType(key, type, loader);
    }

    public <T> Set<T> members(Object key, ParameterizedTypeReference<T> type,
            Supplier<? extends Collection<?>> loader) {
        return membersOfType(key, type.getType(), loader);
    }

    public long size(Object key, Supplier<? extends Collection<?>> loader) {
        return read(key, loader, "SADD", this::elements, reply -> (Long) reply, "SCARD");
    }

    /** Adds to a cached set. Returns false, and writes nothing, if the entry is not cached. */
    public boolean add(Object key, Object... members) {
        return changeAll(key, "SADD", Arrays.asList(members), json::write);
    }

    public boolean remove(Object key, Object... members) {
        return changeAll(key, "SREM", Arrays.asList(members), json::write);
    }

    private <T> Set<T> membersOfType(Object key, Type type, Supplier<? extends Collection<?>> loader) {
        return read(key, loader, "SADD", this::elements,
                reply -> new LinkedHashSet<>(this.<T>decodeAll(reply, type)), "SMEMBERS");
    }

    private List<byte[]> elements(Collection<?> loaded) {
        return loaded == null ? List.of() : loaded.stream().map(json::write).toList();
    }
}
