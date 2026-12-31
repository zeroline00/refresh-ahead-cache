package io.github.zeroline00.refreshahead;

import static io.github.zeroline00.refreshahead.CacheTestSupport.await;
import static io.github.zeroline00.refreshahead.CacheTestSupport.flush;
import static io.github.zeroline00.refreshahead.CacheTestSupport.passRefreshTime;
import static io.github.zeroline00.refreshahead.CacheTestSupport.sleep;
import static io.github.zeroline00.refreshahead.CacheTestSupport.start;
import static io.github.zeroline00.refreshahead.CacheTestSupport.together;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.cache.CacheManager;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.data.redis.cache.RedisCacheManager;
import org.springframework.data.redis.core.StringRedisTemplate;

import io.github.zeroline00.refreshahead.cache.RefreshAheadCache;

class RefreshAheadCacheTest {

    static ConfigurableApplicationContext context;
    static Catalog catalog;
    static Storage storage;

    @BeforeAll
    static void open() {
        context = start();
        catalog = context.getBean(Catalog.class);
        storage = context.getBean(Storage.class);
    }

    @AfterAll
    static void close() {
        context.close();
    }

    @BeforeEach
    void clean() {
        flush(context);
        storage.reset();
    }

    /** Puts v1 in the cache, moves storage to v2, and lets the entry become due for refresh. */
    private void dueForRefresh(java.util.function.Supplier<String> call) {
        call.get();
        storage.version = "v2";
        storage.loads.set(0);
        passRefreshTime();
    }

    @Test
    void freshValueIsServedWithoutLoading() {
        catalog.product("a");
        storage.version = "v2";

        assertThat(catalog.product("a")).isEqualTo("a:v1");
        assertThat(storage.loads).hasValue(1);
    }

    @Test
    void afterRefreshTimeEveryoneGetsTheOldValueWhileOneCallerRefreshes() {
        dueForRefresh(() -> catalog.product("a"));
        storage.gate = new CountDownLatch(1);

        // nobody can be waiting for the load: it is blocked until the gate opens
        var results = together(50, () -> catalog.product("a"));

        assertThat(results).containsOnly("a:v1");
        await(() -> storage.loads.get() == 1);
        sleep(100);
        assertThat(storage.loads).hasValue(1);
        storage.gate.countDown();
        await(() -> catalog.product("a").equals("a:v2"));
    }

    @Test
    void onAnEmptyCacheOnlyOneCallerLoads() {
        storage.delayMillis = 300;

        var results = together(50, () -> catalog.product("a"));

        assertThat(results).containsOnly("a:v1");
        assertThat(storage.loads).hasValue(1);
    }

    /** The problem this library is for, on a cache it does not manage. */
    @Test
    void aPlainRedisCacheLoadsManyTimesAtOnce() {
        storage.delayMillis = 300;

        together(50, () -> catalog.plain("a"));

        assertThat(storage.loads.get()).isGreaterThan(1);
    }

    @Test
    void secondApplicationInstanceSharesTheLock() {
        try (var second = start()) {
            Catalog other = second.getBean(Catalog.class);
            storage.delayMillis = 300;

            var results = together(20, () -> {
                var first = CompletableFuture.supplyAsync(() -> catalog.product("a"));
                return first.join() + other.product("a");
            });

            assertThat(results).containsOnly("a:v1a:v1");
            assertThat(storage.loads.get() + second.getBean(Storage.class).loads.get()).isEqualTo(1);
        }
    }

    @Test
    void evictDuringRefreshIsNotUndone() {
        refreshOvertakenBy(() -> catalog.evict("a"));
        storage.version = "v3";

        assertThat(catalog.product("a")).isEqualTo("a:v3");
    }

    @Test
    void clearDuringRefreshIsNotUndone() {
        refreshOvertakenBy(() -> catalog.evictAll());
        storage.version = "v3";

        assertThat(catalog.product("a")).isEqualTo("a:v3");
    }

    @Test
    void putDuringRefreshIsNotOverwritten() {
        refreshOvertakenBy(() -> catalog.update("a", "written"));

        assertThat(catalog.product("a")).isEqualTo("written");
    }

    /** A refresh has read v2 and is still running when {@code change} happens. */
    private void refreshOvertakenBy(Runnable change) {
        dueForRefresh(() -> catalog.product("a"));
        var gate = new CountDownLatch(1);
        storage.gate = gate;
        catalog.product("a");
        await(() -> storage.loads.get() == 1);

        change.run();

        storage.gate = null;
        gate.countDown();
        sleep(200);
    }

    @Test
    void failedRefreshKeepsTheOldValueAndDoesNotRetryUntilTheLeaseEnds() {
        dueForRefresh(() -> catalog.product("a"));
        storage.failure = new IllegalStateException("storage down");

        assertThat(catalog.product("a")).isEqualTo("a:v1");
        await(() -> storage.loads.get() == 1);
        sleep(100);

        assertThat(catalog.product("a")).isEqualTo("a:v1");
        sleep(100);
        assertThat(storage.loads).hasValue(1);
    }

    @Test
    void failedFirstLoadReachesTheCallerAndReleasesTheLock() {
        storage.failure = new IllegalArgumentException("no such product");
        assertThatThrownBy(() -> catalog.product("a")).isSameAs(storage.failure);

        storage.failure = null;
        long started = System.nanoTime();

        assertThat(catalog.product("a")).isEqualTo("a:v1");
        assertThat(System.nanoTime() - started).isLessThan(1_000_000_000L);
    }

    @Test
    void nullIsCachedAndRefreshed() {
        assertThat(catalog.nothing("null-1")).isNull();
        assertThat(catalog.nothing("null-1")).isNull();
        assertThat(storage.loads).hasValue(1);
    }

    @Test
    void refreshRunsInsideTheTransaction() {
        dueForRefresh(() -> catalog.transactional("a"));
        storage.lastLoadInTransaction = false;

        catalog.transactional("a");

        await(() -> catalog.transactional("a").equals("a:v2"));
        assertThat(storage.lastLoadInTransaction).isTrue();
    }

    @Test
    void refreshRunsThroughTheApplicationsAspects() {
        var auditor = context.getBean(TestApp.Auditor.class);
        dueForRefresh(() -> catalog.audited("a"));
        auditor.calls.set(0);

        catalog.audited("a");

        await(() -> catalog.audited("a").equals("a:v2"));
        assertThat(auditor.calls).hasValue(1);
    }

    @Test
    void withoutSyncOneCallerReloadsAndTheRestGetTheOldValue() {
        dueForRefresh(() -> catalog.productNoSync("a"));
        storage.delayMillis = 300;

        var results = together(20, () -> catalog.productNoSync("a"));

        assertThat(results).containsOnly("a:v1", "a:v2");
        assertThat(results).filteredOn("a:v2"::equals).hasSize(1);
        assertThat(catalog.productNoSync("a")).isEqualTo("a:v2");
    }

    @Test
    void programmaticGetWithALoaderRefreshesToo() {
        var cache = context.getBean(CacheManager.class).getCache("products");
        cache.get("p", () -> "old");
        passRefreshTime();

        assertThat(cache.get("p", () -> "new")).isEqualTo("old");
        await(() -> "new".equals(cache.get("p", () -> "new")));
    }

    @Test
    void putIfAbsentUsesExpireAfterAndLeavesAnExistingValue() {
        var cache = context.getBean(CacheManager.class).getCache("products");

        assertThat(cache.putIfAbsent("p", "first")).isNull();
        assertThat(cache.putIfAbsent("p", "second").get()).isEqualTo("first");
        assertThat(context.getBean(StringRedisTemplate.class).getExpire("products::p")).isBetween(20L, 30L);
    }

    @Test
    void cachesThatAreNotConfiguredBehaveAsBefore() {
        catalog.plain("a");
        storage.version = "v2";
        passRefreshTime();

        assertThat(catalog.plain("a")).isEqualTo("a:v1");
        assertThat(storage.loads).hasValue(1);
        assertThat(context.getBean(RedisCacheManager.class).getCache("plain"))
            .isNotInstanceOf(RefreshAheadCache.class);
        assertThat(context.getBean(RedisCacheManager.class).getCache("products"))
            .isInstanceOf(RefreshAheadCache.class);
    }

    @Test
    void asyncRetrievalIsRefusedInsteadOfSilentlyIgnoringRefresh() {
        var cache = context.getBean(CacheManager.class).getCache("products");

        assertThatThrownBy(() -> cache.retrieve("a")).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void theApplicationsDefaultTaskExecutorIsStillThere() {
        assertThat(context.containsBean("applicationTaskExecutor")).isTrue();
    }
}
