package io.github.zeroline00.refreshahead;

import java.util.concurrent.atomic.AtomicInteger;

import javax.sql.DataSource;

import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.cache.annotation.EnableCaching;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;

@SpringBootConfiguration
@EnableAutoConfiguration
// the transaction wraps the cache, and the aspect runs inside it: the order that is hardest to refresh
@EnableCaching(order = 100)
@EnableTransactionManagement(order = 0)
public class TestApp {

    @Bean
    Storage storage() {
        return new Storage();
    }

    @Bean
    Catalog catalog(Storage storage) {
        return new Catalog(storage);
    }

    @Bean
    Shelf shelf(Storage storage) {
        return new Shelf(storage);
    }

    @Bean
    JdbcTransactionManager transactionManager(DataSource dataSource) {
        return new JdbcTransactionManager(dataSource);
    }

    @Bean
    Auditor auditor() {
        return new Auditor();
    }

    @Aspect
    public static class Auditor {

        public final AtomicInteger calls = new AtomicInteger();

        @Around("@annotation(io.github.zeroline00.refreshahead.Audited) && args(id)")
        Object count(ProceedingJoinPoint joinPoint, String id) throws Throwable {
            calls.incrementAndGet();
            return joinPoint.proceed();
        }
    }
}
