package io.github.zeroline00.refreshahead;

import static io.github.zeroline00.refreshahead.CacheTestSupport.await;
import static io.github.zeroline00.refreshahead.CacheTestSupport.flush;
import static io.github.zeroline00.refreshahead.CacheTestSupport.sleep;
import static io.github.zeroline00.refreshahead.CacheTestSupport.start;
import static io.github.zeroline00.refreshahead.CacheTestSupport.together;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.cache.CacheManager;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.data.redis.core.StringRedisTemplate;

import io.github.zeroline00.refreshahead.core.RefreshAheadTemplate;
import io.github.zeroline00.refreshahead.core.Scored;

class StructureTest {

    static ConfigurableApplicationContext context;
    static RefreshAheadTemplate template;
    static Storage storage;
    static Shelf shelf;
    static StringRedisTemplate redis;

    @BeforeAll
    static void open() {
        // "shelf" becomes due quickly, for the tests about refreshing. Everything else uses "kept", so that a
        // slow machine cannot start a refresh in the middle of a test that is not about one.
        context = start("--refresh-ahead.caches.shelf.refresh-after=1s",
                "--refresh-ahead.caches.shelf.expire-after=30s",
                "--refresh-ahead.caches.kept.refresh-after=20s",
                "--refresh-ahead.caches.kept.expire-after=30s");
        template = context.getBean(RefreshAheadTemplate.class);
        storage = context.getBean(Storage.class);
        shelf = context.getBean(Shelf.class);
        redis = context.getBean(StringRedisTemplate.class);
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

    // loaders: each reports the storage version it saw

    static Supplier<Map<String, ?>> fields() {
        return () -> {
            String seen = storage.load("h");
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("name", seen);
            map.put("price", 100);
            return map;
        };
    }

    static Supplier<List<String>> letters() {
        return () -> List.of(storage.load("l"), "b", "c");
    }

    static Supplier<Set<String>> targets() {
        return () -> Set.of(storage.load("s"), "kim");
    }

    static Supplier<List<Scored<String>>> scores() {
        return () -> List.of(new Scored<>("low", 1), new Scored<>(storage.load("z"), 5), new Scored<>("high", 9));
    }

    @Test
    void hashReadsOnlyWhatIsAskedFor() {
        var hash = template.opsForHash("kept");

        assertThat(hash.get("p", "price", Integer.class, fields())).contains(100);
        assertThat(hash.get("p", "name", String.class, fields())).contains("h:v1");
        assertThat(hash.get("p", "none", String.class, fields())).isEmpty();
        assertThat(hash.multiGet("p", List.of("name", "none"), String.class, fields()))
            .containsExactly(Map.entry("name", "h:v1"));
        assertThat(hash.entries("p", Object.class, fields())).containsEntry("price", 100).hasSize(2);
        assertThat(hash.size("p", fields())).isEqualTo(2);
        assertThat(storage.loads).hasValue(1);
        assertThat(redis.type("kept::p").code()).isEqualTo("hash");
    }

    @Test
    void listReadsRangesAndSingleElements() {
        var list = template.opsForList("kept");

        assertThat(list.range("p", 0, 1, String.class, letters())).containsExactly("l:v1", "b");
        assertThat(list.get("p", -1, String.class, letters())).contains("c");
        assertThat(list.get("p", 5, String.class, letters())).isEmpty();
        assertThat(list.size("p", letters())).isEqualTo(3);
        assertThat(storage.loads).hasValue(1);
        assertThat(redis.type("kept::p").code()).isEqualTo("list");
    }

    @Test
    void setChecksMembershipWithoutReadingEverything() {
        var set = template.opsForSet("kept");

        assertThat(set.contains("p", "kim", targets())).isTrue();
        assertThat(set.contains("p", "lee", targets())).isFalse();
        assertThat(set.members("p", String.class, targets())).containsExactlyInAnyOrder("s:v1", "kim");
        assertThat(set.size("p", targets())).isEqualTo(2);
        assertThat(storage.loads).hasValue(1);
        assertThat(redis.type("kept::p").code()).isEqualTo("set");
    }

    @Test
    void zsetReadsRanksAndPages() {
        var zset = template.opsForZSet("kept");

        assertThat(zset.reverseRange("p", 0, 1, String.class, scores()))
            .containsExactly(new Scored<>("high", 9), new Scored<>("z:v1", 5));
        assertThat(zset.range("p", 0, 0, String.class, scores())).containsExactly(new Scored<>("low", 1));
        assertThat(zset.rank("p", "high", scores())).hasValue(2);
        assertThat(zset.reverseRank("p", "high", scores())).hasValue(0);
        assertThat(zset.rank("p", "none", scores())).isEmpty();
        assertThat(zset.score("p", "low", scores())).hasValue(1);
        assertThat(zset.size("p", scores())).isEqualTo(3);
        assertThat(storage.loads).hasValue(1);
    }

    @Test
    void manyCallersOnAnEmptyStructureLoadOnce() {
        storage.delayMillis = 300;

        var results = together(50, () -> template.opsForHash("kept").get("p", "name", String.class, fields())
            .orElseThrow());

        assertThat(results).containsOnly("h:v1");
        assertThat(storage.loads).hasValue(1);
    }

    @Test
    void dueStructureAnswersWithTheOldValueAndRefreshesOnceInTheBackground() {
        Supplier<String> read = () -> template.opsForHash("shelf").get("p", "name", String.class, fields())
            .orElseThrow();
        read.get();
        storage.version = "v2";
        storage.loads.set(0);
        sleep(1200);
        var gate = new CountDownLatch(1);
        storage.gate = gate;

        var results = together(30, read);

        assertThat(results).containsOnly("h:v1");
        await(() -> storage.loads.get() == 1);
        sleep(100);
        assertThat(storage.loads).hasValue(1);
        storage.gate = null;
        gate.countDown();
        await(() -> read.get().equals("h:v2"));
    }

    @Test
    void emptyResultsAreCachedToo() {
        Supplier<List<String>> nothing = () -> {
            storage.load("empty");
            return List.of();
        };
        var list = template.opsForList("kept");

        assertThat(list.range("p", 0, -1, String.class, nothing)).isEmpty();
        assertThat(list.size("p", nothing)).isZero();
        assertThat(template.opsForHash("kept").get("h", "x", String.class, () -> {
            storage.load("empty");
            return Map.of();
        })).isEmpty();
        assertThat(template.opsForHash("kept").size("h", () -> Map.of("never", "loaded"))).isZero();
        assertThat(storage.loads).hasValue(2);
    }

    @Test
    void dataLostWithoutItsMarkerIsLoadedAgain() {
        var set = template.opsForSet("kept");
        set.contains("p", "kim", targets());
        redis.delete("kept::p");

        assertThat(set.contains("p", "kim", targets())).isTrue();
        assertThat(storage.loads).hasValue(2);
    }

    @Test
    void partialWritesChangeACachedEntryAndKeepItsExpiry() {
        var hash = template.opsForHash("kept");
        hash.size("p", fields());
        sleep(1100);

        assertThat(hash.put("p", "price", 120)).isTrue();

        assertThat(hash.get("p", "price", Integer.class, fields())).contains(120);
        assertThat(redis.getExpire("kept::p")).isBetween(20L, 29L);
        assertThat(hash.delete("p", "price", "name")).isTrue();
        assertThat(hash.size("p", () -> Map.of("reloaded", 1))).isZero();
        assertThat(hash.put("p", "price", 1)).isTrue();
        assertThat(hash.size("p", fields())).isEqualTo(1);
    }

    @Test
    void partialWritesDoNothingWhenTheEntryIsNotCached() {
        assertThat(template.opsForHash("kept").put("p", "price", 1)).isFalse();
        assertThat(template.opsForSet("kept").add("p", "lee")).isFalse();
        assertThat(template.opsForZSet("kept").incrementScore("p", "low", 1)).isEmpty();

        assertThat(redis.keys("*")).isEmpty();
    }

    @Test
    void setAndZsetCanBeChanged() {
        var set = template.opsForSet("kept");
        set.size("s", targets());
        assertThat(set.add("s", "lee")).isTrue();
        assertThat(set.remove("s", "kim")).isTrue();
        assertThat(set.contains("s", "lee", targets())).isTrue();
        assertThat(set.contains("s", "kim", targets())).isFalse();

        var zset = template.opsForZSet("kept");
        zset.size("z", scores());
        assertThat(zset.incrementScore("z", "low", 100)).hasValue(101);
        assertThat(zset.remove("z", "high")).isTrue();
        assertThat(zset.reverseRange("z", 0, 0, String.class, scores())).containsExactly(new Scored<>("low", 101));
    }

    @Test
    void aPartialWriteDiscardsARefreshThatStartedBeforeIt() {
        var hash = template.opsForHash("shelf");
        hash.size("p", fields());
        storage.version = "v2";
        storage.loads.set(0);
        sleep(1200);
        var gate = new CountDownLatch(1);
        storage.gate = gate;
        hash.size("p", fields());
        await(() -> storage.loads.get() == 1);

        hash.put("p", "price", 555);
        storage.gate = null;
        storage.version = "v3";
        gate.countDown();
        sleep(200);

        assertThat(redis.opsForHash().get("shelf::p", "price")).isEqualTo("555");
        assertThat(redis.opsForHash().get("shelf::p", "name")).isEqualTo("\"h:v1\"");
    }

    @Test
    void evictAndClearRemoveStructuresAndTheirMarkers() {
        var cache = context.getBean(CacheManager.class).getCache("kept");
        template.opsForList("kept").size("a", letters());
        template.opsForList("kept").size("b", letters());

        cache.evict("a");
        assertThat(redis.keys("*::a*")).isEmpty();

        cache.clear();
        assertThat(redis.keys("*")).isEmpty();
    }

    @Test
    void largeCollectionsAreStoredWhole() {
        Map<String, Integer> many = IntStream.range(0, 10_000).boxed()
            .collect(Collectors.toMap(i -> "f" + i, i -> i));
        var hash = template.opsForHash("kept");

        assertThat(hash.size("p", () -> many)).isEqualTo(10_000);
        assertThat(hash.get("p", "f9999", Integer.class, () -> many)).contains(9999);
    }

    @Test
    void structuresNeedAConfiguredCache() {
        assertThatThrownBy(() -> template.opsForHash("plain").size("p", fields()))
            .hasMessageContaining("refresh-ahead.caches.plain");
    }

    @Test
    void annotationsStoreTheWholeResultAsThatStructure() {
        assertThat(shelf.hash("h")).containsExactly(Map.entry("main", new Item("h:v1", 10)));
        assertThat(shelf.list("l")).containsExactly(new Item("l:v1", 1), new Item("second", 2));
        assertThat(shelf.set("s")).containsExactly("s:v1");
        assertThat(shelf.ranking("z")).containsExactly(new Scored<>("z:v1", 1), new Scored<>("high", 9));
        storage.version = "v2";

        assertThat(shelf.hash("h").get("main").name()).isEqualTo("h:v1");
        assertThat(shelf.list("l").get(0).name()).isEqualTo("l:v1");
        assertThat(shelf.set("s")).containsExactly("s:v1");
        assertThat(shelf.ranking("z").get(0).value()).isEqualTo("z:v1");
        assertThat(storage.loads).hasValue(4);
        assertThat(redis.type("shelf::h").code()).isEqualTo("hash");
        assertThat(redis.type("shelf::l").code()).isEqualTo("list");
        assertThat(redis.type("shelf::set:s").code()).isEqualTo("set");
        assertThat(redis.type("shelf::zset:z").code()).isEqualTo("zset");
        // part of what the annotation stored can be read with the template
        assertThat(template.opsForHash("shelf").get("h", "main", Item.class, Map::of))
            .contains(new Item("h:v1", 10));
    }

    @Test
    void annotatedMethodsRefreshInTheBackgroundInsideTheirTransaction() {
        shelf.hash("h");
        storage.version = "v2";
        sleep(1200);
        storage.lastLoadInTransaction = false;

        assertThat(shelf.hash("h").get("main").name()).isEqualTo("h:v1");

        await(() -> shelf.hash("h").get("main").name().equals("h:v2"));
        assertThat(storage.lastLoadInTransaction).isTrue();
    }

    @Test
    void cacheEvictWorksOnAnnotatedStructures() {
        shelf.list("l");
        storage.version = "v2";

        shelf.evict("l");

        assertThat(shelf.list("l").get(0).name()).isEqualTo("l:v2");
    }

    @Test
    void exceptionsFromAnAnnotatedMethodArriveUnchanged() {
        storage.failure = new IllegalArgumentException("no such shelf");

        assertThatThrownBy(() -> shelf.list("l")).isSameAs(storage.failure);
    }
}
