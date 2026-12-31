# refresh-ahead-cache

**`@Cacheable` 캐시가 만료되는 순간, 그때 들어온 요청이 전부 DB로 갑니다.**

[English](README.md)

`refresh-ahead-cache`는 Redis 캐시에 수명을 두 개 둡니다. 코드는 그대로입니다.

- `refresh-after`: 갱신할 때가 됐습니다. 값은 계속 돌려주고 **한 요청만** 뒤에서 다시 읽어 옵니다.
- `expire-after`: Redis가 지웁니다.

```java
@Cacheable(cacheNames = "products", sync = true)
public Product product(String id) { ... }
```

```yaml
refresh-ahead:
  lock-lease: 10s      # 락 유지 시간. 가장 느린 조회보다 길어야 합니다
  wait-timeout: 3s     # 돌려줄 값이 없을 때 남의 조회를 기다리는 시간
  refresh-threads: 4   # 동시에 돌리는 백그라운드 갱신 수
  caches:
    products:
      refresh-after: 1m
      expire-after: 10m
```

`caches`에 적지 않은 캐시는 기존과 똑같이 동작합니다.

## 읽을 때 일어나는 일

| 캐시 상태 | 락을 얻은 요청 | 나머지 요청 |
| --- | --- | --- |
| `refresh-after` 전 | 값 | 값 |
| `refresh-after` 지남 | 이전 값을 받고, 갱신을 시작 | 이전 값 |
| 값 없음 | 조회해서 저장 | `wait-timeout`까지 기다리고, 넘으면 직접 조회(저장 안 함) |

락은 키마다 Redis에 잡으므로 서버가 여러 대여도 같습니다.

조회 결과는 **아직 락을 가진 경우에만** 저장합니다. 갱신 도중에 evict·clear·`@CachePut`이 있었으면 늦게 온 옛
값은 버려집니다. 조회가 `lock-lease`를 넘긴 경우도 같습니다.

갱신이 실패하면 이전 값을 계속 돌려주고, `lock-lease`가 지날 때까지 다시 시도하지 않습니다.

## 설치

아직 Maven Central에 없습니다. 로컬 저장소에 빌드합니다(JDK 21).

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

Spring Boot 4.1·4.2, Java 17 이상, `spring.cache.type=redis`. Redis 8 단일 노드로 시험했습니다.

## 알아 둘 것

- **백그라운드 갱신은 메서드를 다시 호출합니다.** 같은 인자로 Spring 프록시를 거치므로 `@Transactional`과 AOP가
  평소처럼 적용되고, 메서드에 걸린 로깅·메트릭·호출 제한도 다시 실행됩니다. 호출 뒤에 인자 객체를 바꾸지 마세요.
- 갱신은 다른 스레드에서 돌아서 `SecurityContext`, MDC 같은 ThreadLocal이 없습니다. 이 값이 필요한 메서드는
  갱신에 실패하고 `expire-after` 뒤에 요청이 직접 조회합니다. 실행기를 바꾸려면 `RefreshAheadExecutor` 빈을
  등록하세요.
- **`sync = true`를 쓰세요.** 없으면 뒤에서 실행할 조회 함수가 없어, 락을 얻은 요청이 캐시 미스로 직접 다시
  읽습니다. 값이 아예 없을 때의 스탬피드도 막지 못합니다.
- 조회 함수 없이 `cache.get(key)`만 쓰면, 갱신 시점에 락을 얻은 호출은 한 번 "값 없음"을 받습니다.
- `CompletableFuture`, `Mono`, `Flux`를 돌려주는 메서드는 지원하지 않으며 예외가 납니다.
- 갱신은 읽을 때 일어납니다. 아무도 읽지 않는 값은 그냥 만료됩니다.
- 조회가 정확히 한 번이라는 보장은 없습니다. `wait-timeout`이나 `lock-lease`가 지나면 다른 요청도 조회합니다.
- 이 캐시들은 Spring Data Redis 캐시 통계에 잡히지 않습니다.
- Redis Cluster: 락 키가 값과 같은 슬롯에 가도록 만들었지만 클러스터에서 시험하지는 않았습니다.
- 값의 나이를 남은 TTL로 계산하므로, 두 시간을 바꾸면 이미 저장된 값의 판정은 다음 저장까지 어긋납니다. 저장
  형식은 일반 `RedisCache`와 같아서 캐시를 비우지 않고 넣거나 뺄 수 있습니다.

## 라이선스

MIT
