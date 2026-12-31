# refresh-ahead-cache

**Your `@Cacheable` entry expires, and every request that arrives at that moment goes to the database.**

[한국어](README.ko.md)

`refresh-ahead-cache` gives a Redis cache two ages instead of one. Your code stays as it is.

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
- These caches do not show up in Spring Data Redis cache statistics.
- Redis Cluster: the lock key is put in the same slot as its value, but this has not been tested on a cluster.
- Changing the two durations affects how existing entries are judged until they are next written, because age
  is worked out from the remaining TTL. The stored format is the ordinary `RedisCache` one, so you can add or
  remove the library without flushing.

## License

MIT
