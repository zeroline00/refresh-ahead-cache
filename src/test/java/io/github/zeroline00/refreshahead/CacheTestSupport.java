package io.github.zeroline00.refreshahead;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.data.redis.core.StringRedisTemplate;

final class CacheTestSupport {

    private CacheTestSupport() {
    }

    /** refresh-after is short so tests can cross it, expire-after long so nothing vanishes by accident. */
    static ConfigurableApplicationContext start(String... extra) {
        List<String> args = new ArrayList<>(List.of(
                "--spring.cache.type=redis",
                "--spring.cache.redis.time-to-live=60s",
                "--refresh-ahead.caches.products.refresh-after=300ms",
                "--refresh-ahead.caches.products.expire-after=30s",
                "--refresh-ahead.lock-lease=5s",
                "--refresh-ahead.wait-timeout=3s"));
        // later values win
        for (String argument : extra) {
            String key = argument.substring(0, argument.indexOf('=') + 1);
            args.removeIf(existing -> existing.startsWith(key));
            args.add(argument);
        }
        return new SpringApplicationBuilder(TestApp.class).run(args.toArray(String[]::new));
    }

    static void flush(ConfigurableApplicationContext context) {
        context.getBean(StringRedisTemplate.class).execute(connection -> {
            connection.serverCommands().flushDb();
            return null;
        }, true);
    }

    static void passRefreshTime() {
        sleep(450);
    }

    static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        }
        catch (InterruptedException ex) {
            throw new IllegalStateException(ex);
        }
    }

    static void await(BooleanSupplier condition) {
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("condition not met within 5s");
            }
            sleep(10);
        }
    }

    /** Runs the calls so that they all start at the same moment. */
    static <T> List<T> together(int count, Supplier<T> call) {
        var pool = Executors.newFixedThreadPool(count);
        var start = new CountDownLatch(1);
        try {
            List<Future<T>> futures = new ArrayList<>();
            for (int i = 0; i < count; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return call.get();
                }));
            }
            start.countDown();
            List<T> results = new ArrayList<>();
            for (Future<T> future : futures) {
                results.add(future.get());
            }
            return results;
        }
        catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
        finally {
            pool.shutdownNow();
        }
    }
}
