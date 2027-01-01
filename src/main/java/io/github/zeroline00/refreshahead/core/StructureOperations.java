package io.github.zeroline00.refreshahead.core;

import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.function.Function;
import java.util.function.Supplier;

import io.github.zeroline00.refreshahead.serializer.JsonElementSerializer;
import io.github.zeroline00.refreshahead.support.CacheContext;
import io.github.zeroline00.refreshahead.support.RedisScripts;
import io.github.zeroline00.refreshahead.support.StructureEntry;

/**
 * What the operations on one data structure cache have in common.
 *
 *
 * @author zeroline00
 * @since 0.1.0
 */
abstract class StructureOperations {

    final CacheContext context;

    final JsonElementSerializer json;

    StructureOperations(CacheContext context, JsonElementSerializer json) {
        this.context = context;
        this.json = json;
    }

    <L, R> R read(Object key, Supplier<L> loader, String writeCommand, Function<L, List<byte[]>> elements,
            Function<Object, R> decoder, String readCommand, byte[]... arguments) {
        var entry = new StructureEntry<>(context, key, writeCommand, elements, readCommand, List.of(arguments),
                decoder);
        return context.engine().get(entry, loader, loader);
    }

    RedisScripts.Result change(Object key, String command, List<byte[]> arguments) {
        return context.redis().changeStructure(context.keys().apply(key), command, arguments);
    }

    /** Changes several members at once. Nothing to change is not sent to Redis. */
    boolean changeAll(Object key, String command, Collection<?> items, Function<Object, byte[]> encoder) {
        if (items.isEmpty()) {
            return false;
        }
        return change(key, command, items.stream().map(encoder).toList()).applied();
    }

    <T> List<T> decodeAll(Object reply, Type type) {
        List<T> result = new ArrayList<>();
        for (Object item : (List<?>) reply) {
            result.add(json.read(item, type));
        }
        return result;
    }

    static byte[] raw(Object text) {
        return text.toString().getBytes(StandardCharsets.UTF_8);
    }

    static String text(Object stored) {
        return new String((byte[]) stored, StandardCharsets.UTF_8);
    }
}
