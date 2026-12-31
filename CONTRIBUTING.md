# Contributing

Issues and pull requests are welcome, in English or Korean.

The tests need a real Redis. They use `127.0.0.1:16379` unless `REDIS_HOST` / `REDIS_PORT` say otherwise,
and **they flush the database they connect to**.

```bash
redis-server --bind 127.0.0.1 --port 16379 --save "" --daemonize yes
./gradlew test                        # JDK 21
./gradlew test -PbootVersion=4.1.4    # the older supported Spring Boot
```

Add a test for any change in behavior. No flaky tests.

## Releases

Start commit messages with `feat:` or `fix:` (add `!` for a breaking change).
