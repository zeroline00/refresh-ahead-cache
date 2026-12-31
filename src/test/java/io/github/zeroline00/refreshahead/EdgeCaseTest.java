package io.github.zeroline00.refreshahead;

import static io.github.zeroline00.refreshahead.CacheTestSupport.flush;
import static io.github.zeroline00.refreshahead.CacheTestSupport.start;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.cache.CacheManager;
import org.springframework.cache.annotation.CachingConfigurer;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.data.redis.cache.RedisCache;
import org.springframework.data.redis.cache.RedisCacheConfiguration;
import org.springframework.data.redis.cache.RedisCacheManager;
import org.springframework.data.redis.connection.ClusterSlotHashUtil;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import io.github.zeroline00.refreshahead.annotation.HashCacheable;
import io.github.zeroline00.refreshahead.annotation.ListCacheable;
import io.github.zeroline00.refreshahead.annotation.SetCacheable;
import io.github.zeroline00.refreshahead.annotation.ZSetCacheable;
import io.github.zeroline00.refreshahead.core.RefreshAheadTemplate;
import io.github.zeroline00.refreshahead.core.Scored;
import io.github.zeroline00.refreshahead.support.RedisScripts;

/** Sizes, types, names and failures that the ordinary tests do not reach. */
class EdgeCaseTest {

    private static ConfigurableApplicationContext open(Class<?> extra, String... properties) {
        var arguments = new java.util.ArrayList<>(List.of("--spring.cache.type=redis",
                "--refresh-ahead.caches.products.refresh-after=20s",
                "--refresh-ahead.caches.products.expire-after=30s",
                "--refresh-ahead.caches.shelf.refresh-after=20s",
                "--refresh-ahead.caches.shelf.expire-after=30s"));
        arguments.addAll(List.of(properties));
        var context = new SpringApplicationBuilder(TestApp.class, extra).run(arguments.toArray(String[]::new));
        flush(context);
        return context;
    }

    private static List<String> keysWithoutExpiry(ConfigurableApplicationContext context) {
        var redis = context.getBean(StringRedisTemplate.class);
        return redis.keys("*").stream().filter(key -> redis.getExpire(key) == -1).toList();
    }

    @Test
    void moreElementsThanOneRedisCallCanTake() {
        try (var context = open(Object.class)) {
            var template = context.getBean(RefreshAheadTemplate.class);
            var hash = template.opsForHash("shelf");
            var set = template.opsForSet("shelf");
            var zset = template.opsForZSet("shelf");
            Map<String, Integer> fields = new LinkedHashMap<>();
            IntStream.range(0, 10_000).forEach(i -> fields.put("f" + i, i));
            String[] names = fields.keySet().toArray(String[]::new);
            Object[] numbers = fields.values().toArray();

            assertThat(hash.multiGet("h", fields.keySet(), Integer.class, () -> fields))
                .containsExactlyEntriesOf(fields);
            assertThat(hash.multiGet("h", fields.keySet(), Integer.class, () -> fields)).hasSize(10_000);
            assertThat(hash.delete("h", names)).isTrue();
            assertThat(hash.size("h", () -> fields)).isZero();

            assertThat(set.size("s", () -> List.of(-1))).isEqualTo(1);
            assertThat(set.add("s", numbers)).isTrue();
            assertThat(set.size("s", () -> List.of())).isEqualTo(10_001);
            assertThat(set.remove("s", numbers)).isTrue();
            assertThat(set.size("s", () -> List.of())).isEqualTo(1);

            var scored = IntStream.range(0, 10_000).mapToObj(i -> new Scored<>(i, i)).toList();
            assertThat(zset.size("z", () -> scored)).isEqualTo(10_000);
            assertThat(zset.remove("z", numbers)).isTrue();
            assertThat(zset.size("z", () -> scored)).isZero();
            assertThat(keysWithoutExpiry(context)).isEmpty();
        }
    }

    @Test
    void aStoreThatFailsHalfwayLeavesNothingBehind() {
        try (var context = open(Object.class)) {
            var zset = context.getBean(RefreshAheadTemplate.class).opsForZSet("shelf");
            // the bad score comes after the first batch has been written
            var scored = IntStream.range(0, 2_000)
                .mapToObj(i -> new Scored<>(i, i == 1_500 ? Double.NaN : i))
                .toList();

            assertThatThrownBy(() -> zset.size("z", () -> scored)).hasStackTraceContaining("not a valid float");

            assertThat(context.getBean(StringRedisTemplate.class).keys("*")).isEmpty();
        }
    }

    @Test
    void aValueThatCannotBeStoredDoesNotKeepTheLock() {
        try (var context = open(Object.class)) {
            var cache = context.getBean(CacheManager.class).getCache("products");

            assertThatThrownBy(() -> cache.get("bad", Object::new)).hasStackTraceContaining("serialize");

            assertThat(context.getBean(StringRedisTemplate.class).keys("*")).isEmpty();
        }
    }

    @Test
    void aLateNullDoesNotDropANewerValue() {
        try (var context = open(Object.class, "--spring.cache.redis.cache-null-values=false")) {
            var cache = context.getBean(CacheManager.class).getCache("products");

            cache.get("n", () -> {
                cache.put("n", "written meanwhile");
                return null;
            });

            assertThat(cache.get("n")).isNotNull();
        }
    }

    @Test
    void lockAndMarkerKeysStayInTheSlotOfTheirValue() {
        for (String key : List.of("c::plain", "c::{tag}:x", "c::{}", "c::{}{y}", "c::a}b", "c::a{b", "c::}{")) {
            byte[] value = key.getBytes(StandardCharsets.UTF_8);
            int slot = ClusterSlotHashUtil.calculateSlot(value);

            assertThat(ClusterSlotHashUtil.calculateSlot(RedisScripts.lockKey(value))).as(key).isEqualTo(slot);
            assertThat(ClusterSlotHashUtil.calculateSlot(RedisScripts.metaKey(value))).as(key).isEqualTo(slot);
        }
    }

    @Test
    void aKeyThatLooksLikeALockKeyIsJustAKey() {
        try (var context = open(Object.class, "--refresh-ahead.wait-timeout=200ms")) {
            var cache = context.getBean(CacheManager.class).getCache("products");
            var loads = new AtomicInteger();
            cache.put("{u1}:lock", "another entry");

            cache.get("{u1}", () -> "v" + loads.incrementAndGet());
            cache.get("{u1}", () -> "v" + loads.incrementAndGet());

            assertThat(loads).hasValue(1);
        }
    }

    @Test
    void clearRemovesMarkersOfKeysWithBraces() {
        try (var context = open(Object.class)) {
            var list = context.getBean(RefreshAheadTemplate.class).opsForList("shelf");
            for (String key : List.of("plain", "{t}x", "a}b")) {
                list.size(key, () -> List.of(1));
            }

            context.getBean(CacheManager.class).getCache("shelf").invalidate();

            assertThat(context.getBean(StringRedisTemplate.class).keys("*")).isEmpty();
        }
    }

    @Test
    void annotationsInAGenericSuperclassKeepTheElementType() {
        try (var context = open(GenericShelves.class)) {
            var shelf = context.getBean(ItemShelf.class);
            Item item = new Item("a", 1);
            for (int call = 0; call < 2; call++) {
                assertThat(shelf.list()).containsExactly(item);
                assertThat(shelf.set()).containsExactly(item);
                assertThat(shelf.hash()).containsExactly(Map.entry("a", item));
                assertThat(shelf.ranking()).containsExactly(new Scored<>(item, 1));
            }
        }
    }

    public static class GenericShelf<T> {

        private final T element;

        GenericShelf(T element) {
            this.element = element;
        }

        @ListCacheable(cacheNames = "shelf", key = "'list'")
        public List<T> list() {
            return List.of(element);
        }

        @SetCacheable(cacheNames = "shelf", key = "'set'")
        public Set<T> set() {
            return Set.of(element);
        }

        @HashCacheable(cacheNames = "shelf", key = "'hash'")
        public Map<String, T> hash() {
            return Map.of("a", element);
        }

        @ZSetCacheable(cacheNames = "shelf", key = "'zset'")
        public List<Scored<T>> ranking() {
            return List.of(new Scored<>(element, 1));
        }
    }

    public static class ItemShelf extends GenericShelf<Item> {

        ItemShelf() {
            super(new Item("a", 1));
        }
    }

    static class GenericShelves {

        @Bean
        ItemShelf itemShelf() {
            return new ItemShelf();
        }
    }

    @Test
    void hashKeysMustBeStrings() {
        try (var context = open(NumberKeys.class)) {
            var shelf = context.getBean(NumberKeyShelf.class);

            assertThatThrownBy(shelf::byNumber).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Map<String, ...>");
            assertThat(shelf.calls()).hasValue(0);
        }
    }

    public static class NumberKeyShelf {

        final AtomicInteger calls = new AtomicInteger();

        @HashCacheable(cacheNames = "shelf")
        public Map<Long, String> byNumber() {
            calls.incrementAndGet();
            return Map.of(1L, "one");
        }

        public AtomicInteger calls() {
            return calls;
        }
    }

    static class NumberKeys {

        @Bean
        NumberKeyShelf numberKeyShelf() {
            return new NumberKeyShelf();
        }
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void aConfiguredNameThatNothingUsesIsReported(CapturedOutput output) {
        try (var context = open(Object.class, "--refresh-ahead.caches.produtcs.refresh-after=1s",
                "--refresh-ahead.caches.produtcs.expire-after=2s")) {
            assertThat(output).contains("No cache annotation or declared cache uses 'produtcs'")
                .doesNotContain("uses 'products'")
                .doesNotContain("uses 'shelf'");
        }
    }

    @Test
    void theTemplateUsesThePrimaryCacheManager() {
        try (var context = open(TwoManagers.class)) {
            context.getBean(RefreshAheadTemplate.class).opsForList("shelf").size("k", () -> List.of(1));

            assertThat(context.getBean(StringRedisTemplate.class).keys("*"))
                .isNotEmpty()
                .allMatch(key -> key.contains("primary:"));
        }
    }

    @Test
    void theTemplateDoesNotGuessBetweenCacheManagers() {
        try (var context = open(NoPrimaryManager.class)) {
            var template = context.getBean(RefreshAheadTemplate.class);

            assertThatThrownBy(() -> template.opsForList("shelf")).hasMessageContaining("@Primary");
        }
    }

    private static RedisCacheManager manager(RedisConnectionFactory connections, String prefix) {
        return RedisCacheManager.builder(connections)
            .cacheDefaults(RedisCacheConfiguration.defaultCacheConfig().prefixCacheNameWith(prefix))
            .build();
    }

    static class TwoManagers {

        @Bean
        RedisCacheManager otherCacheManager(RedisConnectionFactory connections) {
            return manager(connections, "other:");
        }

        @Bean
        RedisCacheManager cacheManagerOther(RedisConnectionFactory connections) {
            return manager(connections, "other2:");
        }

        @Bean
        @Primary
        RedisCacheManager mainCacheManager(RedisConnectionFactory connections) {
            return manager(connections, "primary:");
        }
    }

    static class NoPrimaryManager implements CachingConfigurer {

        @Bean
        RedisCacheManager first(RedisConnectionFactory connections) {
            return manager(connections, "first:");
        }

        @Bean
        RedisCacheManager second(RedisConnectionFactory connections) {
            return manager(connections, "second:");
        }

        @Override
        public org.springframework.cache.interceptor.CacheResolver cacheResolver() {
            return operation -> List.of();
        }
    }

    @Test
    void cacheStatisticsAreCounted() {
        try (var context = open(Object.class, "--spring.cache.redis.enable-statistics=true")) {
            var cache = (RedisCache) context.getBean(CacheManager.class).getCache("products");

            cache.get("k", () -> "v");
            cache.get("k", () -> "v");
            cache.get("k");
            cache.get("absent");
            cache.evict("k");

            var statistics = cache.getStatistics();
            assertThat(statistics.getGets()).isEqualTo(4);
            assertThat(statistics.getHits()).isEqualTo(2);
            assertThat(statistics.getMisses()).isEqualTo(2);
            assertThat(statistics.getPuts()).isEqualTo(1);
            assertThat(statistics.getDeletes()).isEqualTo(1);
        }
    }
}
