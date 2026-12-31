package io.github.zeroline00.refreshahead;

import java.nio.charset.StandardCharsets;
import java.util.List;

import org.springframework.data.redis.cache.RedisCacheWriter;
import org.springframework.data.redis.connection.ReturnType;

/** The Lua scripts. KEYS[1] is the value, KEYS[2] its lock. */
final class RedisScripts {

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
            return redis.call('DEL', KEYS[1])
            """);

    enum State {
        FRESH, STALE_LOCKED, STALE, MISSING_LOCKED, MISSING
    }

    record Read(State state, byte[] value) {
    }

    private final RedisCacheWriter writer;

    RedisScripts(RedisCacheWriter writer) {
        this.writer = writer;
    }

    Read read(byte[] key, String token, long leaseMillis, long freshAboveMillis, long expireMillis,
            boolean lockIfMissing) {
        List<Object> result = eval(READ, ReturnType.MULTI, key, bytes(token), bytes(leaseMillis),
                bytes(freshAboveMillis), bytes(expireMillis), bytes(lockIfMissing ? 1 : 0));
        State state = State.values()[((Number) result.get(0)).intValue()];
        boolean hasValue = state == State.FRESH || state == State.STALE || state == State.STALE_LOCKED;
        return new Read(state, hasValue ? (byte[]) result.get(1) : null);
    }

    boolean save(byte[] key, String token, byte[] value, long expireMillis) {
        Long saved = eval(SAVE, ReturnType.INTEGER, key, bytes(token), value, bytes(expireMillis));
        return saved == 1;
    }

    void release(byte[] key, String token) {
        eval(RELEASE, ReturnType.INTEGER, key, bytes(token));
    }

    void put(byte[] key, byte[] value, long expireMillis) {
        eval(PUT, ReturnType.INTEGER, key, value, bytes(expireMillis));
    }

    byte[] putIfAbsent(byte[] key, byte[] value, long expireMillis) {
        return eval(PUT_IF_ABSENT, ReturnType.VALUE, key, value, bytes(expireMillis));
    }

    boolean evict(byte[] key) {
        Long deleted = eval(EVICT, ReturnType.INTEGER, key);
        return deleted > 0;
    }

    /**
     * {@code {value-key}:lock} hashes to the same cluster slot as the value key. A key that already has a
     * hash tag keeps it, so only the suffix is added.
     */
    static byte[] lockKey(byte[] key) {
        String text = new String(key, StandardCharsets.ISO_8859_1);
        int open = text.indexOf('{');
        boolean tagged = open >= 0 && text.indexOf('}', open + 1) > open + 1;
        String lock = tagged ? text + ":lock" : "{" + text + "}:lock";
        return lock.getBytes(StandardCharsets.ISO_8859_1);
    }

    private <T> T eval(byte[] script, ReturnType type, byte[] key, byte[]... args) {
        byte[][] keysAndArgs = new byte[args.length + 2][];
        keysAndArgs[0] = key;
        keysAndArgs[1] = lockKey(key);
        System.arraycopy(args, 0, keysAndArgs, 2, args.length);
        return writer.execute(connection -> connection.scriptingCommands().eval(script, type, 2, keysAndArgs));
    }

    private static byte[] script(String source) {
        return source.getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] bytes(Object value) {
        return value.toString().getBytes(StandardCharsets.UTF_8);
    }
}
