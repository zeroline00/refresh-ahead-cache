package io.github.zeroline00.refreshahead;

import static io.github.zeroline00.refreshahead.CacheTestSupport.await;
import static io.github.zeroline00.refreshahead.CacheTestSupport.flush;
import static io.github.zeroline00.refreshahead.CacheTestSupport.passRefreshTime;
import static io.github.zeroline00.refreshahead.CacheTestSupport.sleep;
import static io.github.zeroline00.refreshahead.CacheTestSupport.start;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;

import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.cache.autoconfigure.RedisCacheManagerBuilderCustomizer;
import org.springframework.cache.CacheManager;
import org.springframework.cache.transaction.TransactionAwareCacheDecorator;
import org.springframework.data.redis.cache.RedisCacheManager;

import io.github.zeroline00.refreshahead.cache.RefreshAheadCache;
import org.springframework.context.annotation.Bean;
import org.springframework.data.redis.cache.RedisCacheConfiguration;

/** Behaviour that needs its own settings. */
class ConfigurationTest {

    @Test
    void waitingCallerLoadsForItselfAfterTheTimeout() {
        try (var context = start("--refresh-ahead.wait-timeout=200ms")) {
            flush(context);
            Catalog catalog = context.getBean(Catalog.class);
            Storage storage = context.getBean(Storage.class);
            var gate = new CountDownLatch(1);
            storage.gate = gate;
            var holder = CompletableFuture.supplyAsync(() -> catalog.product("a"));
            await(() -> storage.loads.get() == 1);
            storage.gate = null;
            storage.version = "v2";

            assertThat(catalog.product("a")).isEqualTo("a:v2");

            gate.countDown();
            // the value the waiter loaded was not stored; the lock holder's was
            assertThat(holder.join()).isEqualTo("a:v1");
            assertThat(catalog.product("a")).isEqualTo("a:v1");
        }
    }

    @Test
    void resultArrivingAfterTheLeaseIsDiscarded() {
        try (var context = start("--refresh-ahead.lock-lease=300ms")) {
            flush(context);
            Catalog catalog = context.getBean(Catalog.class);
            Storage storage = context.getBean(Storage.class);
            var gate = new CountDownLatch(1);
            storage.gate = gate;
            var slow = CompletableFuture.supplyAsync(() -> catalog.product("a"));
            await(() -> storage.loads.get() == 1);
            storage.gate = null;
            sleep(400);
            storage.version = "v2";
            assertThat(catalog.product("a")).isEqualTo("a:v2");

            gate.countDown();
            slow.join();

            assertThat(catalog.product("a")).isEqualTo("a:v2");
        }
    }

    @Test
    void whenRefreshThreadsAreBusyTheOldValueIsServedAndTheNextCallTriesAgain() {
        try (var context = start("--refresh-ahead.refresh-threads=1")) {
            flush(context);
            Catalog catalog = context.getBean(Catalog.class);
            Storage storage = context.getBean(Storage.class);
            catalog.product("a");
            catalog.product("b");
            storage.version = "v2";
            passRefreshTime();
            var gate = new CountDownLatch(1);
            storage.gate = gate;
            catalog.product("a");

            assertThat(catalog.product("b")).isEqualTo("b:v1");

            storage.gate = null;
            gate.countDown();
            await(() -> catalog.product("b").equals("b:v2"));
        }
    }

    @Test
    void transactionAwareCacheManagerIsRefreshAheadToo() {
        var app = new SpringApplicationBuilder(TestApp.class, TransactionAware.class);
        try (var context = app.run("--spring.cache.type=redis",
                "--refresh-ahead.caches.products.refresh-after=300ms",
                "--refresh-ahead.caches.products.expire-after=30s")) {
            flush(context);
            Catalog catalog = context.getBean(Catalog.class);
            Storage storage = context.getBean(Storage.class);
            catalog.product("a");
            storage.version = "v2";
            passRefreshTime();

            assertThat(catalog.product("a")).isEqualTo("a:v1");
            await(() -> catalog.product("a").equals("a:v2"));
            var cache = context.getBean(CacheManager.class).getCache("products");
            assertThat(cache).isInstanceOf(TransactionAwareCacheDecorator.class);
            assertThat(((TransactionAwareCacheDecorator) cache).getTargetCache())
                .isInstanceOf(RefreshAheadCache.class);
        }
    }

    static class TransactionAware {

        @Bean
        RedisCacheManagerBuilderCustomizer transactionAwareCaches() {
            return RedisCacheManager.RedisCacheManagerBuilder::transactionAware;
        }
    }

    @Test
    void whenNullIsNotCacheableARefreshThatFindsNothingDropsTheOldValue() {
        try (var context = start("--spring.cache.redis.cache-null-values=false")) {
            flush(context);
            Catalog catalog = context.getBean(Catalog.class);
            Storage storage = context.getBean(Storage.class);
            assertThat(catalog.nothing("a")).isEqualTo("v1");
            storage.version = null;
            passRefreshTime();

            assertThat(catalog.nothing("a")).isEqualTo("v1");
            await(() -> catalog.nothing("a") == null);
        }
    }

    @Test
    void refreshAfterMustBeShorterThanExpireAfter() {
        assertThatThrownBy(() -> start("--refresh-ahead.caches.products.refresh-after=30s"))
            .rootCause()
            .hasMessageContaining("refresh-after")
            .hasMessageContaining("products");
    }

    @Test
    void timeToIdleIsRejected() {
        var app = new SpringApplicationBuilder(TestApp.class, TimeToIdle.class);

        assertThatThrownBy(() -> app.run("--spring.cache.type=redis",
                "--refresh-ahead.caches.products.refresh-after=1s",
                "--refresh-ahead.caches.products.expire-after=2s"))
            .hasStackTraceContaining("time-to-idle");
    }

    static class TimeToIdle {

        @Bean
        RedisCacheConfiguration idle() {
            return RedisCacheConfiguration.defaultCacheConfig().enableTimeToIdle();
        }
    }

    @Test
    void configuringACacheWithoutARedisCacheManagerFails() {
        assertThatThrownBy(() -> start("--spring.cache.type=simple"))
            .hasStackTraceContaining("RedisCacheManager");
    }
}
