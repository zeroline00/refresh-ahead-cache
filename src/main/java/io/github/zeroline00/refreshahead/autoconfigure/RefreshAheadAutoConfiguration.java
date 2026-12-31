package io.github.zeroline00.refreshahead.autoconfigure;

import java.lang.reflect.Method;
import java.util.Collection;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

import org.aopalliance.intercept.MethodInterceptor;
import org.springframework.aop.Advisor;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.aop.support.AopUtils;
import org.springframework.aop.support.DefaultPointcutAdvisor;
import org.springframework.aop.support.StaticMethodMatcherPointcut;
import org.springframework.beans.factory.BeanFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.beans.factory.config.ConfigurableBeanFactory;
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
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.data.redis.cache.RedisCache;
import org.springframework.data.redis.cache.RedisCacheManager;
import org.springframework.util.ClassUtils;

import io.github.zeroline00.refreshahead.aop.MethodReplay;
import io.github.zeroline00.refreshahead.aop.StructureCacheInterceptor;
import io.github.zeroline00.refreshahead.cache.RefreshAheadCache;
import io.github.zeroline00.refreshahead.core.RefreshAheadExecutor;
import io.github.zeroline00.refreshahead.core.RefreshAheadTemplate;
import io.github.zeroline00.refreshahead.serializer.JsonElementSerializer;
import io.github.zeroline00.refreshahead.support.CacheContext;

/**
 * Auto-configuration that replaces the caches listed under {@code refresh-ahead.caches} of
 * every {@link RedisCacheManager} bean with {@link RefreshAheadCache} instances, and adds
 * {@link RefreshAheadTemplate} and the data structure annotations.
 *
 * <p>A refresh-after that is not shorter than expire-after fails the startup, and so does a
 * cache that no manager provides. A manager that creates caches at runtime, which is the
 * default, provides any name, so a misspelled cache name is not detected with it.
 *
 *
 * @author zeroline00
 * @since 0.1.0
 */
@AutoConfiguration
@ConditionalOnClass(RedisCacheManager.class)
@EnableConfigurationProperties(RefreshAheadProperties.class)
public class RefreshAheadAutoConfiguration {

    /**
     * Creates the configuration. Called by Spring.
     */
    public RefreshAheadAutoConfiguration() {
    }

    @Bean
    @ConditionalOnMissingBean
    RefreshAheadExecutor refreshAheadExecutor(RefreshAheadProperties properties) {
        properties.validate();
        return new RefreshAheadExecutor(properties.getRefreshThreads());
    }

    @Bean
    RefreshAheadTemplate refreshAheadTemplate(CacheManagerWrapper caches, BeanFactory beanFactory) {
        AtomicReference<JsonElementSerializer> serializer = new AtomicReference<>();
        return new RefreshAheadTemplate(caches::context, () -> serializer.updateAndGet(
                existing -> existing != null ? existing : createSerializer(beanFactory)));
    }

    private static JsonElementSerializer createSerializer(BeanFactory beanFactory) {
        ClassLoader classLoader = beanFactory instanceof ConfigurableBeanFactory configurable
                ? configurable.getBeanClassLoader() : RefreshAheadAutoConfiguration.class.getClassLoader();
        if (!ClassUtils.isPresent("tools.jackson.databind.json.JsonMapper", classLoader)) {
            throw new IllegalStateException(
                    "refresh-ahead data structure caches need tools.jackson.core:jackson-databind");
        }
        return new JsonElementSerializer(beanFactory.getBeanProvider(tools.jackson.databind.json.JsonMapper.class)
            .getIfUnique(() -> tools.jackson.databind.json.JsonMapper.builder().build()));
    }

    @Bean
    @Role(BeanDefinition.ROLE_INFRASTRUCTURE)
    static Advisor refreshAheadStructureCacheAdvisor(ObjectProvider<RefreshAheadTemplate> template) {
        StaticMethodMatcherPointcut annotated = new StaticMethodMatcherPointcut() {
            @Override
            public boolean matches(Method method, Class<?> targetClass) {
                return isStructureCacheable(method, targetClass);
            }
        };
        return new DefaultPointcutAdvisor(annotated, new StructureCacheInterceptor(template::getObject));
    }

    private static boolean isStructureCacheable(Method method, Class<?> targetClass) {
        Method specific = AopUtils.getMostSpecificMethod(method, targetClass);
        return StructureCacheInterceptor.ANNOTATIONS.stream()
            .anyMatch(annotation -> AnnotatedElementUtils.hasAnnotation(specific, annotation));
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
                return found != null && found.stream().anyMatch(CacheableOperation.class::isInstance)
                        || isStructureCacheable(method, targetClass);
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

        /** What the data structure operations need for one configured cache. */
        CacheContext context(String name) {
            for (RedisCacheManager manager : managers.values()) {
                Cache cache = manager.getCache(name);
                if (cache instanceof TransactionAwareCacheDecorator decorator) {
                    cache = decorator.getTargetCache();
                }
                if (cache instanceof RefreshAheadCache refreshAhead) {
                    return refreshAhead.context();
                }
            }
            throw new IllegalStateException(
                    "Not a refresh-ahead cache. Add refresh-ahead.caches." + name + " to the configuration");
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
            RefreshAheadProperties settings = properties.getObject();
            RefreshAheadProperties.CacheSpec spec = settings.getCaches().get(cache.getName());
            return new RefreshAheadCache(cache.getName(), cache.getNativeCache(), cache.getCacheConfiguration(),
                    spec.getRefreshAfter(), spec.getExpireAfter(), settings.getLockLease(),
                    settings.getWaitTimeout(), executor.getObject(), replay.getObject());
        }
    }
}
