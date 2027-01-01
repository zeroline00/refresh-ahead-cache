# refresh-ahead-cache

**Your `@Cacheable` entry expires, and every request that arrives at that moment goes to the database.**

[한국어](README.ko.md)

`refresh-ahead-cache` gives a Redis cache two ages instead of one. Your `@Cacheable` code stays as it is,
and Redis hashes, lists, sets and sorted sets can be cached the same way.

- `refresh-after`: the value is due. It is still served, and **one** caller reloads it in the background.
- `expire-after`: Redis deletes it.

```java
@Cacheable(cacheNames = "products", sync = true)
public Product product(String id) { ... }
```

```yaml
refresh-ahead:
  lock-lease: 10s      # how long one caller may take to load; longer than your slowest load
  wait-timeout: 3s     # how long to wait for someone else's load when there is nothing to serve
  refresh-threads: 4   # background refreshes running at once
  caches:
    products:
      refresh-after: 1m
      expire-after: 10m
```

Caches that are not listed behave exactly as before.

## What happens on a read

| State of the entry | The caller that gets the lock | Everyone else |
| --- | --- | --- |
| younger than `refresh-after` | value | value |
| older than `refresh-after` | old value, and starts a reload | old value |
| not there | loads it and stores it | waits, up to `wait-timeout`, then loads without storing |

The lock is per key and lives in Redis, so this holds across all instances of your application.

A load stores its result **only if it still holds the lock**. So a refresh that was running while the entry
was evicted, cleared or `@CachePut` is thrown away instead of bringing old data back, and so is one that
took longer than `lock-lease`.

If a refresh fails, the old value keeps being served and nothing retries until `lock-lease` has passed.

## Hashes, lists, sets and sorted sets

`@Cacheable` keeps a value as one string and always reads all of it. `RefreshAheadTemplate` keeps it as a
Redis data structure and reads the part you ask for. The loader always returns the whole thing; it is called
when the entry is missing or due, with the same locking as above.

```java
Optional<Integer> price = template.opsForHash("products")
        .get(id, "price", Integer.class, () -> repository.fields(id));

List<Scored<Item>> top10 = template.opsForZSet("ranking")
        .reverseRange("daily", 0, 9, Item.class, () -> repository.ranking());

boolean targeted = template.opsForSet("coupon-targets")
        .contains(couponId, userId, () -> repository.targets(couponId));
```

| | reads | changes to a cached entry | annotation |
| --- | --- | --- | --- |
| Hash | `get`, `multiGet`, `entries`, `size` | `put`, `delete` | `@HashCacheable` |
| List | `range`, `get`, `size` | | `@ListCacheable` |
| Set | `contains`, `members`, `size` | `add`, `remove` | `@SetCacheable` |
| Sorted set | `range`, `reverseRange`, `rank`, `reverseRank`, `score`, `size` | `incrementScore`, `remove` | `@ZSetCacheable` |

The annotations store what the method returns and give all of it back. Evict with `@CacheEvict`.

```java
@HashCacheable(cacheNames = "products", key = "#id")
public Map<String, Object> product(String id) { ... }

@CacheEvict(cacheNames = "products", key = "#id")
public void changed(String id) { }
```

- A hash can be the fields of one object, or many records with one field each. Either way it expires and is
  refreshed as a whole.
- A change (`put`, `add`, ...) applies only if the entry is cached, keeps its expiry, and returns whether it
  applied. It never creates an entry, which would look complete while holding only your change.
- Empty results are cached too. A second key, `{name::key}:meta`, records that the entry is loaded.
- Elements are stored as JSON, so you need `tools.jackson.core:jackson-databind` (Jackson 3). A
  `JsonMapper` bean is used if you have one.
- Indexes and ranges work as in Redis: the end is inclusive, `-1` is the last one.
- `@EnableCaching` is needed, and the name must be listed under `refresh-ahead.caches`.
- A method cached as a hash has to return `Map<String, V>`.

## Install

Not on Maven Central yet. Build it into your local repository (JDK 21):

```bash
git clone https://github.com/zeroline00/refresh-ahead-cache
cd refresh-ahead-cache && ./gradlew publishToMavenLocal
```

```groovy
repositories { mavenLocal(); mavenCentral() }
dependencies {
    implementation 'io.github.zeroline00:refresh-ahead-cache:0.1.0' // x-release-please-version
}
```

```xml
<dependency>
  <groupId>io.github.zeroline00</groupId>
  <artifactId>refresh-ahead-cache</artifactId>
  <version>0.1.0</version> <!-- x-release-please-version -->
</dependency>
```

Spring Boot 4.1 and 4.2, Java 17+, with `spring.cache.type=redis`. Tested against a single Redis 8.

## Things to know

- **A background refresh calls your method again**, with the same arguments, through the Spring proxy. So
  `@Transactional` and your aspects apply, and so does everything else on the method: logging, metrics,
  rate limits run again. Do not mutate the arguments after the call.
- The refresh runs on another thread, without `SecurityContext`, MDC or other thread locals. A method that
  needs them will fail to refresh and be loaded by a caller after `expire-after`. To use your own executor,
  declare a `RefreshAheadExecutor` bean.
- **Use `sync = true`.** Without it there is no loader to run in the background: the caller that gets the
  lock on a due entry sees a miss and reloads it itself, and an empty entry is not protected from a stampede.
- `cache.get(key)` without a loader returns nothing, once, for the caller that gets the lock on a due entry.
- Methods returning `CompletableFuture`, `Mono` or `Flux` are not supported and throw.
- Refresh happens on reads. An entry nobody reads simply expires.
- Loading exactly once is not guaranteed: after `wait-timeout` or `lock-lease` another caller loads too.
- Statistics are available from `RedisCache.getStatistics()`, which is what Micrometer's cache metrics read.
  They are counted whether or not `enable-statistics` is set; removals by `clear()` are not counted.
- A name under `refresh-ahead.caches` that no annotation and no declared cache uses is logged as a warning at
  startup. Check the spelling; in YAML a name with characters such as `:` needs brackets, `"[a:b]"`.
- With several `RedisCacheManager` beans, the template and the data structure annotations use the `@Primary`
  one.
- A change to an entry discards any refresh that is running. A key that is changed all the time will not be
  refreshed; this is a cache, not the place to keep live counters.
- A template loader runs as you wrote it. If it needs a transaction in the background, open one inside it.
- Storing a very large collection blocks Redis for that moment.
- Use one kind per cache name: `@Cacheable` and the data structures do not mix.
- Redis Cluster: the lock key is put in the same slot as its value, but this has not been tested on a cluster.
- Changing the two durations affects how existing entries are judged until they are next written, because age
  is worked out from the remaining TTL. The stored format is the ordinary `RedisCache` one, so you can add or
  remove the library without flushing.

## License

MIT
