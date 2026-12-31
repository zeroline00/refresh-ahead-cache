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

/**
 * Operations on a cached Redis set, obtained from {@link RefreshAheadTemplate#opsForSet}.
 *
 * <p>Members are compared by their JSON form, so two objects are the same member only if
 * they serialize to the same bytes. A {@code null} collection is cached as an empty set.
 *
 *
 * @author zeroline00
 * @since 0.1.0
 */
public class SetOperations extends StructureOperations {

    SetOperations(CacheContext context, JsonElementSerializer json) {
        super(context, json);
    }

    /**
     * Tests whether the set has a member.
     *
     * @param key the cache key
     * @param member the member to look for
     * @param loader loads the whole set when it is missing or due for refresh
     * @return {@code true} if it is a member
     */
    public boolean contains(Object key, Object member, Supplier<? extends Collection<?>> loader) {
        return read(key, loader, "SADD", this::elements, reply -> (Long) reply == 1, "SISMEMBER",
                json.write(member));
    }

    /**
     * Reads all members.
     *
     * @param key the cache key
     * @param type the type of the members
     * @param <T> the type of the members
     * @param loader loads the whole set when it is missing or due for refresh
     * @return the members, in no particular order
     */
    public <T> Set<T> members(Object key, Class<T> type, Supplier<? extends Collection<?>> loader) {
        return membersOfType(key, type, loader);
    }

    /**
     * Reads all members of a generic type.
     *
     * @param key the cache key
     * @param type the type of the members
     * @param <T> the type of the members
     * @param loader loads the whole set when it is missing or due for refresh
     * @return the members, in no particular order
     */
    public <T> Set<T> members(Object key, ParameterizedTypeReference<T> type,
            Supplier<? extends Collection<?>> loader) {
        return membersOfType(key, type.getType(), loader);
    }

    /**
     * Returns the number of members.
     *
     * @param key the cache key
     * @param loader loads the whole set when it is missing or due for refresh
     * @return the size of the set
     */
    public long size(Object key, Supplier<? extends Collection<?>> loader) {
        return read(key, loader, "SADD", this::elements, reply -> (Long) reply, "SCARD");
    }

    /**
     * Adds members to a cached set. The entry keeps its expiry, and a load that is running is
     * discarded. Nothing is written if the entry is not cached.
     *
     * @param key the cache key
     * @param members the members to add
     * @return {@code true} if the entry was cached and there was something to add
     */
    public boolean add(Object key, Object... members) {
        return changeAll(key, "SADD", Arrays.asList(members), json::write);
    }

    /**
     * Removes members from a cached set. The entry keeps its expiry, and a load that is
     * running is discarded.
     *
     * @param key the cache key
     * @param members the members to remove
     * @return {@code true} if the entry was cached and there was something to ask Redis to remove
     */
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
