package io.github.zeroline00.refreshahead.support;

import java.util.List;
import java.util.function.Function;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Internal: a data structure entry, seen through one read command.
 *
 * <p>The loader always returns the whole structure and Redis runs the read command on it,
 * also for a caller whose load is not stored.
 *
 * @param <L> what the loader returns
 * @param <R> what the caller gets
 *
 *
 * @author zeroline00
 * @since 0.1.0
 */
public final class StructureEntry<L, R> implements RefreshEngine.Entry<L, R> {

    private static final Logger log = LoggerFactory.getLogger(StructureEntry.class);

    private final CacheContext context;

    private final byte[] key;

    private final String writeCommand;

    private final Function<L, List<byte[]>> elements;

    private final String readCommand;

    private final List<byte[]> readArguments;

    private final Function<Object, R> decoder;

    /**
     * Creates the view of one entry for one read.
     *
     * @param context the cache
     * @param key the cache key, not yet serialized
     * @param writeCommand the Redis command that adds elements, such as {@code HSET}
     * @param elements turns the loaded value into the arguments of the write command
     * @param readCommand the Redis command that answers the caller
     * @param readArguments the arguments of the read command after the key
     * @param decoder turns the reply of the read command into the answer
     */
    public StructureEntry(CacheContext context, Object key, String writeCommand, Function<L, List<byte[]>> elements,
            String readCommand, List<byte[]> readArguments, Function<Object, R> decoder) {
        this.context = context;
        this.key = context.keys().apply(key);
        this.writeCommand = writeCommand;
        this.elements = elements;
        this.readCommand = readCommand;
        this.readArguments = readArguments;
        this.decoder = decoder;
    }

    @Override
    public String cacheName() {
        return context.cacheName();
    }

    @Override
    public byte[] key() {
        return key;
    }

    @Override
    public RedisScripts.Read read(String token) {
        return context.redis().readStructure(key, token, context.leaseMillis(), context.freshAboveMillis(),
                context.expireMillis(), readCommand, readArguments);
    }

    @Override
    public R decode(Object stored) {
        return decoder.apply(stored);
    }

    @Override
    public R store(String token, L loaded) {
        RedisScripts.Result result = write(token, loaded);
        if (result.applied()) {
            context.engine().countPut();
        }
        else {
            log.warn("Discarded a load for cache '{}': the entry was changed, or the load outlived lock-lease",
                    context.cacheName());
        }
        return decoder.apply(result.value());
    }

    @Override
    public R unstored(L loaded) {
        // no token ever matches an empty one
        return decoder.apply(write("", loaded).value());
    }

    @Override
    public void release(String token) {
        context.redis().release(key, token);
    }

    private RedisScripts.Result write(String token, L loaded) {
        return context.redis().storeStructure(key, token, context.expireMillis(), writeCommand,
                elements.apply(loaded), readCommand, readArguments);
    }
}
