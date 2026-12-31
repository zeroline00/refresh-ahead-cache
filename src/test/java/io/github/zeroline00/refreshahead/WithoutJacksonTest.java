package io.github.zeroline00.refreshahead;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.cache.autoconfigure.CacheAutoConfiguration;
import org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration;
import org.springframework.boot.test.context.FilteredClassLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.cache.CacheManager;
import org.springframework.cache.annotation.EnableCaching;
import org.springframework.context.annotation.Configuration;

import io.github.zeroline00.refreshahead.autoconfigure.RefreshAheadAutoConfiguration;
import io.github.zeroline00.refreshahead.core.RefreshAheadTemplate;

class WithoutJacksonTest {

    @Test
    void stringCachesWorkAndStructuresSayWhatIsMissing() {
        new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(DataRedisAutoConfiguration.class,
                    CacheAutoConfiguration.class, RefreshAheadAutoConfiguration.class))
            .withUserConfiguration(Caching.class)
            .withClassLoader(new FilteredClassLoader("tools.jackson"))
            .withPropertyValues("spring.data.redis.port=" + port(), "spring.cache.type=redis",
                    "refresh-ahead.caches.products.refresh-after=1s",
                    "refresh-ahead.caches.products.expire-after=10s")
            .run(context -> {
                assertThat(context).hasNotFailed();
                var cache = context.getBean(CacheManager.class).getCache("products");
                cache.evict("j");
                assertThat(cache.get("j", () -> "text")).isEqualTo("text");
                var template = context.getBean(RefreshAheadTemplate.class);
                assertThatThrownBy(() -> template.opsForHash("products")).hasMessageContaining("jackson-databind");
            });
    }

    private static String port() {
        return System.getenv().getOrDefault("REDIS_PORT", "16379");
    }

    @Configuration(proxyBeanMethods = false)
    @EnableCaching
    static class Caching {
    }
}
