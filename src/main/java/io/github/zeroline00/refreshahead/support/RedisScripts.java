package io.github.zeroline00.refreshahead.support;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import org.springframework.data.redis.cache.RedisCacheWriter;
import org.springframework.data.redis.connection.ClusterSlotHashUtil;
import org.springframework.data.redis.connection.ReturnType;

/**
 * Internal: the Lua scripts, through which every read and write of an entry is atomic.
 *
 * <p>A string entry has its value key and a lock key. A data structure entry also has a
 * {@code :meta} key, which says that the entry is loaded and whether it is empty, because
 * Redis cannot hold an empty collection. The extra keys carry a hash tag so that they are
 * on the same cluster slot as the value key.
 *
 *
 * @author zeroline00
 * @since 0.1.0
 */
public final class RedisScripts {

    /*
     * Lua can unpack only a few thousand arguments into one call, so long argument lists are sent in batches
     * and the replies, lists or counts, are put together. Stops at the first error reply.
     */
    private static final String IN_BATCHES = """
            local function batched(run, command, key, from)
              if #ARGV - from < 1000 then return run(command, key, unpack(ARGV, from)) end
              local total
              for i = from, #ARGV, 1000 do
                local part = run(command, key, unpack(ARGV, i, math.min(i + 999, #ARGV)))
                if type(part) == 'table' then
                  if part.err then return part end
                  total = total or {}
                  for _, item in ipairs(part) do total[#total + 1] = item end
                else
                  total = (total or 0) + part
                end
              end
              return total
            end
            """;

    /*
     * ARGV: token, lease ms, PTTL above which the value is fresh, expire-after ms, lock if missing (0/1).
     * Returns {state, value}.
     */
    private static final byte[] READ = script("""
            local value = redis.call('GET', KEYS[1])
            if value then
              local left = redis.call('PTTL', KEYS[1])
              if left > tonumber(ARGV[3]) and left <= tonumber(ARGV[4]) then return {0, value} end
            elseif ARGV[5] == '0' then
              return {4, ''}
            end
            local locked = redis.call('SET', KEYS[2], ARGV[1], 'NX', 'PX', ARGV[2])
            if value then
              return {locked and 1 or 2, value}
            end
            return {locked and 3 or 4, ''}
            """);

    /* ARGV: token, value, expire-after ms. Stores only if the caller still holds the lock. */
    private static final byte[] SAVE = script("""
            if redis.call('GET', KEYS[2]) ~= ARGV[1] then return 0 end
            redis.call('SET', KEYS[1], ARGV[2], 'PX', ARGV[3])
            redis.call('DEL', KEYS[2])
            return 1
            """);

    private static final byte[] RELEASE = script("""
            if redis.call('GET', KEYS[2]) == ARGV[1] then return redis.call('DEL', KEYS[2]) end
            return 0
            """);

    /* ARGV: token. Removes the value only if the caller still holds the lock. */
    private static final byte[] DROP = script("""
            if redis.call('GET', KEYS[2]) ~= ARGV[1] then return 0 end
            redis.call('DEL', KEYS[2])
            return redis.call('DEL', KEYS[1])
            """);

    /* ARGV: value, expire-after ms. Also takes the lock away so a running load cannot overwrite this. */
    private static final byte[] PUT = script("""
            redis.call('SET', KEYS[1], ARGV[1], 'PX', ARGV[2])
            redis.call('DEL', KEYS[2])
            return 1
            """);

    /* ARGV: value, expire-after ms. Returns the value already there, or nothing after storing. */
    private static final byte[] PUT_IF_ABSENT = script("""
            local existing = redis.call('GET', KEYS[1])
            if existing then return existing end
            redis.call('SET', KEYS[1], ARGV[1], 'PX', ARGV[2])
            redis.call('DEL', KEYS[2])
            return false
            """);

    private static final byte[] EVICT = script("""
            redis.call('DEL', KEYS[2])
            local loaded = redis.call('DEL', KEYS[3])
            return redis.call('DEL', KEYS[1]) + loaded
            """);

    /* ARGV: token, lease ms, fresh above, expire-after ms, read command, its arguments. */
    private static final byte[] READ_STRUCTURE = script(IN_BATCHES + """
            local flag = redis.call('GET', KEYS[3])
            local present = flag == '0' or (flag == '1' and redis.call('EXISTS', KEYS[1]) == 1)
            local state
            if present then
              local left = redis.call('PTTL', KEYS[3])
              if left > tonumber(ARGV[3]) and left <= tonumber(ARGV[4]) then state = 0 end
            end
            if not state then
              local locked = redis.call('SET', KEYS[2], ARGV[1], 'NX', 'PX', ARGV[2])
              if not present then return {locked and 3 or 4} end
              state = locked and 1 or 2
            end
            return {state, batched(redis.call, ARGV[5], KEYS[1], 6)}
            """);

    /*
     * ARGV: token, expire-after ms, write command, number of elements arguments n, those n arguments, read
     * command, its arguments. The entry is built on a temporary key (KEYS[4]) and the read is answered from
     * it, so a failure never leaves half an entry. It then takes the place of the entry if the caller holds
     * the lock. Returns {stored, result}.
     */
    private static final byte[] STORE_STRUCTURE = script(IN_BATCHES + """
            local owner = redis.call('GET', KEYS[2]) == ARGV[1]
            local temporary = KEYS[4]
            redis.call('DEL', temporary)
            local n = tonumber(ARGV[4])
            local last = 4 + n
            for i = 5, last, 1000 do
              local written = redis.pcall(ARGV[3], temporary, unpack(ARGV, i, math.min(i + 999, last)))
              if type(written) == 'table' and written.err then
                redis.call('DEL', temporary)
                return written
              end
              if i == 5 then redis.call('PEXPIRE', temporary, ARGV[2]) end
            end
            local result = batched(redis.pcall, ARGV[last + 1], temporary, last + 2)
            if type(result) == 'table' and result.err then
              redis.call('DEL', temporary)
              return result
            end
            if owner then
              if n > 0 then redis.call('RENAME', temporary, KEYS[1]) else redis.call('DEL', KEYS[1]) end
              redis.call('SET', KEYS[3], n > 0 and '1' or '0', 'PX', ARGV[2])
              redis.call('DEL', KEYS[2])
            else
              redis.call('DEL', temporary)
            end
            return {owner and 1 or 0, result}
            """);

    /*
     * ARGV: write command, its arguments. Changes only an entry that is cached, keeps its expiry, and takes
     * the lock away so that a load which started earlier is discarded. Returns {applied, result}.
     */
    private static final byte[] CHANGE_STRUCTURE = script(IN_BATCHES + """
            redis.call('DEL', KEYS[2])
            local flag = redis.call('GET', KEYS[3])
            if not flag or (flag == '1' and redis.call('EXISTS', KEYS[1]) == 0) then return {0} end
            local left = redis.call('PTTL', KEYS[3])
            if left <= 0 then return {0} end
            local result = batched(redis.call, ARGV[1], KEYS[1], 2)
            local exists = redis.call('EXISTS', KEYS[1])
            if exists == 1 then redis.call('PEXPIRE', KEYS[1], left) end
            redis.call('SET', KEYS[3], exists == 1 and '1' or '0', 'PX', left)
            return {1, result}
            """);

    /**
     * What a read found.
     */
    public enum State {
        /** The value is younger than refresh-after. */
        FRESH,
        /** The value is due for refresh and this caller now holds the lock. */
        STALE_LOCKED,
        /** The value is due for refresh and someone else holds the lock. */
        STALE,
        /** There is no value and this caller now holds the lock. */
        MISSING_LOCKED,
        /** There is no value and this caller did not get the lock. */
        MISSING;

        /**
         * Whether there is a value to serve.
         * @return {@code true} for the fresh and due states
         */
        public boolean hasValue() {
            return this == FRESH || this == STALE_LOCKED || this == STALE;
        }
    }

    /**
     * The outcome of a read.
     *
     * @param state what was found
     * @param value the reply, or {@code null} if there is no value
     */
    public record Read(State state, Object value) {
    }

    /**
     * The outcome of a write.
     *
     * @param applied {@code false} if the entry was not cached, or the lock was lost
     * @param value the reply of the command, or {@code null}
     */
    public record Result(boolean applied, Object value) {
    }

    private final RedisCacheWriter writer;

    /**
     * Creates the scripts on a cache writer.
     * @param writer runs the scripts
     */
    public RedisScripts(RedisCacheWriter writer) {
        this.writer = writer;
    }

    /**
     * Reads a string entry and takes the lock if it is due for refresh.
     *
     * @param key the value key
     * @param token the lock token to use
     * @param leaseMillis how long the lock lasts
     * @param freshAboveMillis the value is fresh while its remaining time to live is above this
     * @param expireMillis the time to live of a stored value
     * @param lockIfMissing whether to take the lock when there is no value
     * @return the state and the value
     */
    public Read read(byte[] key, String token, long leaseMillis, long freshAboveMillis, long expireMillis,
            boolean lockIfMissing) {
        List<Object> reply = eval(READ, ReturnType.MULTI, keys(key), bytes(token), bytes(leaseMillis),
                bytes(freshAboveMillis), bytes(expireMillis), bytes(lockIfMissing ? 1 : 0));
        return toRead(reply);
    }

    /**
     * Stores a loaded value if the token still holds the lock, and releases it.
     *
     * @param key the value key
     * @param token the lock token
     * @param value the serialized value
     * @param expireMillis the time to live
     * @return {@code true} if it was stored
     */
    public boolean save(byte[] key, String token, byte[] value, long expireMillis) {
        Long saved = eval(SAVE, ReturnType.INTEGER, keys(key), bytes(token), value, bytes(expireMillis));
        return saved == 1;
    }

    /**
     * Releases the lock if the token holds it.
     * @param key the value key
     * @param token the lock token
     */
    public void release(byte[] key, String token) {
        eval(RELEASE, ReturnType.INTEGER, keys(key), bytes(token));
    }

    /**
     * Deletes the value if the token still holds the lock, and releases it.
     * @param key the value key
     * @param token the lock token
     * @return {@code true} if a value was deleted
     */
    public boolean drop(byte[] key, String token) {
        Long dropped = eval(DROP, ReturnType.INTEGER, keys(key), bytes(token));
        return dropped == 1;
    }

    /**
     * Stores a value and takes the lock away, whoever holds it.
     * @param key the value key
     * @param value the serialized value
     * @param expireMillis the time to live
     */
    public void put(byte[] key, byte[] value, long expireMillis) {
        eval(PUT, ReturnType.INTEGER, keys(key), value, bytes(expireMillis));
    }

    /**
     * Stores a value only if the key has none.
     * @param key the value key
     * @param value the serialized value
     * @param expireMillis the time to live
     * @return the existing value, or {@code null} if the given one was stored
     */
    public byte[] putIfAbsent(byte[] key, byte[] value, long expireMillis) {
        return eval(PUT_IF_ABSENT, ReturnType.VALUE, keys(key), value, bytes(expireMillis));
    }

    /**
     * Deletes the value, its lock and its marker.
     * @param key the value key
     * @return {@code true} if there was a value or a marker
     */
    public boolean evict(byte[] key) {
        Long deleted = eval(EVICT, ReturnType.INTEGER, new byte[][] { key, lockKey(key), metaKey(key) });
        return deleted > 0;
    }

    /**
     * Runs a read command on a data structure entry and takes the lock if it is missing or due
     * for refresh.
     *
     * @param key the value key
     * @param token the lock token to use
     * @param leaseMillis how long the lock lasts
     * @param freshAboveMillis the entry is fresh while its remaining time to live is above this
     * @param expireMillis the time to live of a stored entry
     * @param command the read command
     * @param arguments its arguments after the key
     * @return the state and the reply of the command
     */
    public Read readStructure(byte[] key, String token, long leaseMillis, long freshAboveMillis,
            long expireMillis, String command, List<byte[]> arguments) {
        List<byte[]> args = new ArrayList<>(List.of(bytes(token), bytes(leaseMillis), bytes(freshAboveMillis),
                bytes(expireMillis), bytes(command)));
        args.addAll(arguments);
        List<Object> reply = eval(READ_STRUCTURE, ReturnType.MULTI,
                new byte[][] { key, lockKey(key), metaKey(key) }, args.toArray(byte[][]::new));
        return toRead(reply);
    }

    /**
     * Replaces a data structure entry with loaded elements and answers a read command on it.
     * Without the lock, the command runs on a temporary copy that is deleted at once.
     *
     * @param key the value key
     * @param token the lock token
     * @param expireMillis the time to live
     * @param writeCommand the command that adds elements
     * @param elements the arguments of the write command
     * @param readCommand the read command
     * @param readArguments its arguments after the key
     * @return whether it was stored, and the reply of the read command
     */
    public Result storeStructure(byte[] key, String token, long expireMillis, String writeCommand,
            List<byte[]> elements, String readCommand, List<byte[]> readArguments) {
        List<byte[]> args = new ArrayList<>(List.of(bytes(token), bytes(expireMillis), bytes(writeCommand),
                bytes(elements.size())));
        args.addAll(elements);
        args.add(bytes(readCommand));
        args.addAll(readArguments);
        List<Object> reply = eval(STORE_STRUCTURE, ReturnType.MULTI,
                new byte[][] { key, lockKey(key), metaKey(key), suffixed(key, ":tmp") },
                args.toArray(byte[][]::new));
        return toResult(reply);
    }

    /**
     * Runs a write command on a cached entry, keeping its expiry and taking the lock away so
     * that a load that started earlier is discarded.
     *
     * @param key the value key
     * @param command the write command
     * @param arguments its arguments after the key
     * @return whether the entry was cached, and the reply of the command
     */
    public Result changeStructure(byte[] key, String command, List<byte[]> arguments) {
        List<byte[]> args = new ArrayList<>();
        args.add(bytes(command));
        args.addAll(arguments);
        List<Object> reply = eval(CHANGE_STRUCTURE, ReturnType.MULTI,
                new byte[][] { key, lockKey(key), metaKey(key) }, args.toArray(byte[][]::new));
        return toResult(reply);
    }

    /**
     * Returns the key of the lock of an entry.
     * @param key the value key
     * @return the lock key
     */
    public static byte[] lockKey(byte[] key) {
        return suffixed(key, ":lock");
    }

    /**
     * Returns the key of the marker of a data structure entry.
     * @param key the value key
     * @return the marker key
     */
    public static byte[] metaKey(byte[] key) {
        return suffixed(key, ":meta");
    }

    /**
     * A key in the same cluster slot as the value key. It starts with a hash tag of its own, so it cannot be
     * the value key of an entry: those start with the cache's prefix. Without a hash tag in the value key that
     * is {@code {value-key}:suffix}. Otherwise the whole value key follows a tag that hashes like it: its own
     * tag, or a number where it has none but contains a brace that would cut a tag short.
     */
    private static byte[] suffixed(byte[] key, String suffix) {
        String text = new String(key, StandardCharsets.ISO_8859_1);
        int open = text.indexOf('{');
        int close = open < 0 ? -1 : text.indexOf('}', open + 1);
        String result;
        if (close > open + 1) {
            result = text.substring(open, close + 1) + text + suffix;
        }
        else if (text.indexOf('}') < 0) {
            result = "{" + text + "}" + suffix;
        }
        else {
            result = "{" + SlotTags.BY_SLOT[ClusterSlotHashUtil.calculateSlot(key)] + "}" + text + suffix;
        }
        return result.getBytes(StandardCharsets.ISO_8859_1);
    }

    /** A short tag for every cluster slot, worked out the first time a key needs one. */
    private static final class SlotTags {

        static final String[] BY_SLOT = new String[ClusterSlotHashUtil.SLOT_COUNT];

        static {
            for (int number = 0, found = 0; found < BY_SLOT.length; number++) {
                String tag = Integer.toString(number);
                int slot = ClusterSlotHashUtil.calculateSlot(tag.getBytes(StandardCharsets.ISO_8859_1));
                if (BY_SLOT[slot] == null) {
                    BY_SLOT[slot] = tag;
                    found++;
                }
            }
        }
    }

    private static Read toRead(List<Object> reply) {
        State state = State.values()[((Number) reply.get(0)).intValue()];
        return new Read(state, state.hasValue() && reply.size() > 1 ? reply.get(1) : null);
    }

    private static Result toResult(List<Object> reply) {
        return new Result(((Number) reply.get(0)).intValue() == 1, reply.size() > 1 ? reply.get(1) : null);
    }

    private static byte[][] keys(byte[] key) {
        return new byte[][] { key, lockKey(key) };
    }

    private <T> T eval(byte[] script, ReturnType type, byte[][] keys, byte[]... args) {
        byte[][] keysAndArgs = new byte[keys.length + args.length][];
        System.arraycopy(keys, 0, keysAndArgs, 0, keys.length);
        System.arraycopy(args, 0, keysAndArgs, keys.length, args.length);
        return writer.execute(connection -> connection.scriptingCommands()
            .eval(script, type, keys.length, keysAndArgs));
    }

    private static byte[] script(String source) {
        return source.getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] bytes(Object value) {
        return value.toString().getBytes(StandardCharsets.UTF_8);
    }
}
