# 설계

## 문제
캐시가 만료되는 순간 요청이 몰리면 모두 스토리지로 갑니다. TTL을 `refresh-after`(갱신 시점)와
`expire-after`(삭제 시점)로 나누고, 갱신은 락을 얻은 한 요청만 하게 합니다.

## 값의 나이는 남은 TTL로 계산
만료 시각을 값에 넣지 않고 `PTTL`로 판단합니다. `expire - refresh < PTTL ≤ expire` 이면 신선합니다.
저장 형식이 그대로이고, Redis 시계만 쓰므로 서버 간 시계 차이가 영향을 주지 않습니다.

## Lua
- 읽기: `GET`·`PTTL`·`SET NX PX`를 한 번에 처리합니다.
- 저장: 락 토큰이 자기 것일 때만 저장합니다.
- put·evict·clear: 락을 함께 지워, 실행 중이던 조회가 옛 값을 되살리지 못하게 합니다.

락 키는 `{값키}:lock` 입니다. 키에 이미 해시태그가 있으면 `값키:lock` 입니다.

## 백그라운드 갱신은 메서드를 다시 호출
처음에는 Spring이 캐시에 넘기는 조회 함수를 다른 스레드에서 그대로 실행했습니다. 테스트에서 두 가지가 깨졌습니다.

- 트랜잭션 advice가 캐시 바깥이면, 갱신이 트랜잭션 없이 실행됩니다.
- 인자를 바인딩하는 AspectJ advice는 다른 스레드의 호출에서 예외를 냅니다.

그래서 `@Cacheable` 메서드의 가장 바깥에서 호출 정보를 기억해 두고(`MethodReplay`), 갱신 때는 프록시를 통해
메서드를 다시 호출합니다. 그 호출이 캐시에 닿으면 넘겨받은 락 토큰으로 조회·저장합니다. 사용자가 직접
`cache.get(key, loader)`를 부른 경우에는 그 loader만 실행합니다.

## Spring 연결
`BeanPostProcessor`가 `RedisCacheManager`를 프록시로 감싸 `getCache`에서 설정된 캐시만 `RefreshAheadCache`로
바꿉니다. 직렬화·키 접두어 설정은 원래 캐시의 것을 그대로 씁니다. 갱신 실행기는 `Executor` 빈이 아닙니다.
빈으로 등록하면 Spring Boot의 기본 task executor가 빠지기 때문입니다.
