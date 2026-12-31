package io.github.zeroline00.refreshahead;

import java.lang.reflect.Method;
import java.util.Collection;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.aopalliance.intercept.MethodInterceptor;
import org.springframework.aop.Advisor;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.aop.support.DefaultPointcutAdvisor;
import org.springframework.aop.support.StaticMethodMatcherPointcut;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.cache.Cache;
import org.springframework.cache.annotation.AnnotationCacheOperationSource;
import org.springframework.cache.interceptor.CacheOperation;
import org.springframework.cache.interceptor.CacheOperationSource;
import org.springframework.cache.interceptor.CacheableOperation;
import org.springframework.cache.transaction.TransactionAwareCacheDecorator;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Role;
import org.springframework.core.Ordered;
import org.springframework.data.redis.cache.RedisCache;
import org.springframework.data.redis.cache.RedisCacheManager;

/** Swaps the configured caches of every {@link RedisCacheManager} for refresh-ahead ones. */
@AutoConfiguration
@ConditionalOnClass(RedisCacheManager.class)
@EnableConfigurationProperties(RefreshAheadProperties.class)
public class RefreshAheadAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    RefreshAheadExecutor refreshAheadExecutor(RefreshAheadProperties properties) {
        properties.validate();
        return new RefreshAheadExecutor(properties.getRefreshThreads());
    }

    @Bean
    static CacheManagerWrapper refreshAheadCacheManagerWrapper(ObjectProvider<RefreshAheadProperties> properties,
            ObjectProvider<RefreshAheadExecutor> executor, ObjectProvider<MethodReplay> replay) {
        return new CacheManagerWrapper(properties, executor, replay);
    }

    @Bean
    @Role(BeanDefinition.ROLE_INFRASTRUCTURE)
    static MethodReplay refreshAheadMethodReplay() {
        return new MethodReplay();
    }

    @Bean
    @Role(BeanDefinition.ROLE_INFRASTRUCTURE)
    static Advisor refreshAheadMethodReplayAdvisor(MethodReplay replay) {
        // its own source: asking for the application's bean here would be a circular reference at startup
        CacheOperationSource operations = new AnnotationCacheOperationSource(false);
        StaticMethodMatcherPointcut cacheable = new StaticMethodMatcherPointcut() {
            @Override
            public boolean matches(Method method, Class<?> targetClass) {
                Collection<CacheOperation> found = operations.getCacheOperations(method, targetClass);
                return found != null && found.stream().anyMatch(CacheableOperation.class::isInstance);
            }
        };
        DefaultPointcutAdvisor advisor = new DefaultPointcutAdvisor(cacheable, replay);
        advisor.setOrder(Ordered.HIGHEST_PRECEDENCE);
        return advisor;
    }

    static final class CacheManagerWrapper implements BeanPostProcessor, SmartInitializingSingleton {

        private final ObjectProvider<RefreshAheadProperties> properties;

        private final ObjectProvider<RefreshAheadExecutor> executor;

        private final ObjectProvider<MethodReplay> replay;

        private final Map<RedisCache, RefreshAheadCache> replacements = new ConcurrentHashMap<>();

        private final Map<String, RedisCacheManager> managers = new ConcurrentHashMap<>();

        CacheManagerWrapper(ObjectProvider<RefreshAheadProperties> properties,
                ObjectProvider<RefreshAheadExecutor> executor, ObjectProvider<MethodReplay> replay) {
            this.properties = properties;
            this.executor = executor;
            this.replay = replay;
        }

        @Override
        public Object postProcessAfterInitialization(Object bean, String beanName) {
            if (!(bean instanceof RedisCacheManager manager)) {
                return bean;
            }
            ProxyFactory proxy = new ProxyFactory(manager);
            proxy.setProxyTargetClass(true);
            proxy.addAdvice((MethodInterceptor) call -> {
                Object result = call.proceed();
                boolean getCache = call.getMethod().getName().equals("getCache")
                        && call.getMethod().getParameterCount() == 1;
                return getCache && result != null ? replace((Cache) result) : result;
            });
            RedisCacheManager wrapped = (RedisCacheManager) proxy.getProxy();
            managers.put(beanName, wrapped);
            return wrapped;
        }

        /** Resolves every configured cache at startup, so that mistakes show up then. */
        @Override
        public void afterSingletonsInstantiated() {
            properties.getObject().validate();
            for (String name : properties.getObject().getCaches().keySet()) {
                boolean found = managers.values().stream().anyMatch(manager -> manager.getCache(name) != null);
                if (!found) {
                    throw new IllegalStateException(
                            "refresh-ahead: no RedisCacheManager provides the cache '" + name + "'");
                }
            }
        }

        private Cache replace(Cache cache) {
            if (cache instanceof TransactionAwareCacheDecorator decorator) {
                Cache target = replace(decorator.getTargetCache());
                return target == decorator.getTargetCache() ? cache : new TransactionAwareCacheDecorator(target);
            }
            if (!(cache instanceof RedisCache redisCache) || cache instanceof RefreshAheadCache
                    || !properties.getObject().getCaches().containsKey(cache.getName())) {
                return cache;
            }
            return replacements.computeIfAbsent(redisCache, this::create);
        }

        private RefreshAheadCache create(RedisCache cache) {
            if (cache.getCacheConfiguration().isTimeToIdleEnabled()) {
                throw new IllegalStateException("refresh-ahead: cache '" + cache.getName()
                        + "' uses time-to-idle, which would reset the age that refresh-after is measured from");
            }
            return new RefreshAheadCache(cache.getName(), cache.getNativeCache(), cache.getCacheConfiguration(),
                    properties.getObject(), executor.getObject(), replay.getObject());
        }
    }
}
