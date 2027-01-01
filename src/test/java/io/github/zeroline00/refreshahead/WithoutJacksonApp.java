package io.github.zeroline00.refreshahead;

import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.cache.CacheManager;
import org.springframework.cache.annotation.EnableCaching;

import io.github.zeroline00.refreshahead.core.RefreshAheadTemplate;

/** Started by {@link WithoutJacksonTest}. */
@SpringBootConfiguration(proxyBeanMethods = false)
@EnableAutoConfiguration
@EnableCaching
public class WithoutJacksonApp {

    public static String run() {
        try (var context = new SpringApplicationBuilder(WithoutJacksonApp.class).run("--spring.cache.type=redis",
                "--refresh-ahead.caches.products.refresh-after=1s",
                "--refresh-ahead.caches.products.expire-after=10s")) {
            var cache = context.getBean(CacheManager.class).getCache("products");
            cache.evict("j");
            String cached = cache.get("j", () -> "text");
            try {
                context.getBean(RefreshAheadTemplate.class).opsForHash("products");
                return cached + " / no error";
            }
            catch (IllegalStateException ex) {
                return cached + " / " + ex.getMessage();
            }
        }
    }
}
