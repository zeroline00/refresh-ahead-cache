package io.github.zeroline00.refreshahead.autoconfigure;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** Settings under {@code refresh-ahead}. Only the caches listed in {@code caches} are changed. */
@ConfigurationProperties("refresh-ahead")
public class RefreshAheadProperties {

    /** How long one caller may take to load a value. Make it longer than the slowest load. */
    private Duration lockLease = Duration.ofSeconds(10);

    /** How long a caller waits for someone else's load when there is no value to serve. */
    private Duration waitTimeout = Duration.ofSeconds(3);

    /** How many refreshes may run in the background at once. */
    private int refreshThreads = 4;

    private final Map<String, CacheSpec> caches = new LinkedHashMap<>();

    public Duration getLockLease() {
        return lockLease;
    }

    public void setLockLease(Duration lockLease) {
        this.lockLease = lockLease;
    }

    public Duration getWaitTimeout() {
        return waitTimeout;
    }

    public void setWaitTimeout(Duration waitTimeout) {
        this.waitTimeout = waitTimeout;
    }

    public int getRefreshThreads() {
        return refreshThreads;
    }

    public void setRefreshThreads(int refreshThreads) {
        this.refreshThreads = refreshThreads;
    }

    public Map<String, CacheSpec> getCaches() {
        return caches;
    }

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

    public static class CacheSpec {

        /** Age at which a value is still served but reloaded in the background. */
        private Duration refreshAfter;

        /** Age at which Redis deletes the value. */
        private Duration expireAfter;

        public Duration getRefreshAfter() {
            return refreshAfter;
        }

        public void setRefreshAfter(Duration refreshAfter) {
            this.refreshAfter = refreshAfter;
        }

        public Duration getExpireAfter() {
            return expireAfter;
        }

        public void setExpireAfter(Duration expireAfter) {
            this.expireAfter = expireAfter;
        }
    }
}
