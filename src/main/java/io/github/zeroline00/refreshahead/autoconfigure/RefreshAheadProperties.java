package io.github.zeroline00.refreshahead.autoconfigure;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Settings under {@code refresh-ahead}. Only the caches listed in {@code caches} are
 * changed:
 *
 * <pre class="code">
 * refresh-ahead:
 *   lock-lease: 10s
 *   wait-timeout: 3s
 *   refresh-threads: 4
 *   caches:
 *     products:
 *       refresh-after: 1m
 *       expire-after: 10m</pre>
 *
 *
 * @author zeroline00
 * @since 0.1.0
 */
@ConfigurationProperties("refresh-ahead")
public class RefreshAheadProperties {

    /** How long one caller may take to load a value. Make it longer than the slowest load. */
    private Duration lockLease = Duration.ofSeconds(10);

    /** How long a caller waits for someone else's load when there is no value to serve. */
    private Duration waitTimeout = Duration.ofSeconds(3);

    /** How many refreshes may run in the background at once. */
    private int refreshThreads = 4;

    private final Map<String, CacheSpec> caches = new LinkedHashMap<>();

    /**
     * Creates settings with the default values.
     */
    public RefreshAheadProperties() {
    }

    /**
     * Returns the lock lease.
     * @return how long one caller may take to load a value
     */
    public Duration getLockLease() {
        return lockLease;
    }

    /**
     * Sets the lock lease. Make it longer than the slowest load: a load that outlives it is
     * not stored.
     * @param lockLease how long one caller may take to load a value
     */
    public void setLockLease(Duration lockLease) {
        this.lockLease = lockLease;
    }

    /**
     * Returns the wait timeout.
     * @return how long a caller waits for someone else's load
     */
    public Duration getWaitTimeout() {
        return waitTimeout;
    }

    /**
     * Sets how long a caller waits for someone else's load when there is no value to serve,
     * before loading by itself.
     * @param waitTimeout the wait timeout
     */
    public void setWaitTimeout(Duration waitTimeout) {
        this.waitTimeout = waitTimeout;
    }

    /**
     * Returns the number of refresh threads.
     * @return how many refreshes may run in the background at once
     */
    public int getRefreshThreads() {
        return refreshThreads;
    }

    /**
     * Sets how many refreshes may run in the background at once. It has no effect if the
     * application declares its own executor bean.
     * @param refreshThreads the number of threads
     */
    public void setRefreshThreads(int refreshThreads) {
        this.refreshThreads = refreshThreads;
    }

    /**
     * Returns the refresh-ahead caches.
     * @return the settings by cache name
     */
    public Map<String, CacheSpec> getCaches() {
        return caches;
    }

    /**
     * Checks the settings.
     * @throws IllegalStateException if a duration or the thread count is invalid, or a cache
     * does not have a refresh-after shorter than its expire-after
     */
    public void validate() {
        require(isPositive(lockLease), "refresh-ahead.lock-lease must be at least 1ms");
        require(isPositive(waitTimeout), "refresh-ahead.wait-timeout must be at least 1ms");
        require(refreshThreads > 0, "refresh-ahead.refresh-threads must be at least 1");
        caches.forEach((name, spec) -> require(isPositive(spec.refreshAfter) && spec.expireAfter != null
                && spec.refreshAfter.toMillis() < spec.expireAfter.toMillis(),
                "Cache '" + name + "' needs refresh-after and expire-after, with refresh-after the shorter one"));
    }

    private static boolean isPositive(Duration duration) {
        return duration != null && duration.toMillis() > 0;
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new IllegalStateException(message);
        }
    }

    /**
     * The two ages of one cache.
     */
    public static class CacheSpec {

        /** Age at which a value is still served but reloaded in the background. */
        private Duration refreshAfter;

        /** Age at which Redis deletes the value. */
        private Duration expireAfter;

        /**
         * Creates empty settings, to be filled by binding.
         */
        public CacheSpec() {
        }

        /**
         * Returns refresh-after.
         * @return the age at which a value is reloaded
         */
        public Duration getRefreshAfter() {
            return refreshAfter;
        }

        /**
         * Sets the age at which a value is still served but reloaded in the background.
         * @param refreshAfter the age, shorter than expire-after
         */
        public void setRefreshAfter(Duration refreshAfter) {
            this.refreshAfter = refreshAfter;
        }

        /**
         * Returns expire-after.
         * @return the age at which Redis deletes the value
         */
        public Duration getExpireAfter() {
            return expireAfter;
        }

        /**
         * Sets the age at which Redis deletes the value.
         * @param expireAfter the age
         */
        public void setExpireAfter(Duration expireAfter) {
            this.expireAfter = expireAfter;
        }
    }
}
