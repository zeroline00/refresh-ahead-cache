package io.github.zeroline00.refreshahead.autoconfigure;

import java.lang.annotation.Annotation;
import java.lang.reflect.Method;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

import org.aopalliance.intercept.MethodInterceptor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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
import org.springframework.cache.CacheManager;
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
import org.springframework.util.ReflectionUtils;

import io.github.zeroline00.refreshahead.aop.MethodReplay;
import io.github.zeroline00.refreshahead.aop.StructureCacheInterceptor;
import io.github.zeroline00.refreshahead.cache.RefreshAheadCache;
import io.github.zeroline00.refreshahead.core.RefreshAheadExecutor;
import io.github.zeroline00.refreshahead.core.RefreshAheadTemplate;
import io.github.zeroline00.refreshahead.serializer.JsonElementSerializer;
import io.github.zeroline00.refreshahead.support.CacheContext;
import tools.jackson.databind.json.JsonMapper;

/**
 * Auto-configuration that replaces the caches listed under {@code refresh-ahead.caches} of
 * every {@link RedisCacheManager} bean with {@link RefreshAheadCache} instances, and adds
 * {@link RefreshAheadTemplate} and the data structure annotations.
 *
 * <p>A refresh-after that is not shorter than expire-after fails the startup, and so does a
 * cache that no manager provides. A manager that creates caches at runtime, which is the
 * default, provides any name, so a name that no annotation and no declared cache uses is
 * only logged as a warning.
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
        return Jackson.serializer(beanFactory);
    }

    /**
     * Everything that mentions a Jackson type. It is a class of its own because Spring reads the method
     * signatures of the configuration class, lambdas included, also when Jackson is not there.
     */
    private static final class Jackson {

        static JsonElementSerializer serializer(BeanFactory beanFactory) {
            return new JsonElementSerializer(beanFactory.getBeanProvider(JsonMapper.class)
                .getIfUnique(() -> JsonMapper.builder().build()));
        }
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
            ObjectProvider<RefreshAheadExecutor> executor, ObjectProvider<MethodReplay> replay,
            ObjectProvider<CacheManager> primary, UsedCacheNames used) {
        return new CacheManagerWrapper(properties, executor, replay, primary, used);
    }

    @Bean
    @Role(BeanDefinition.ROLE_INFRASTRUCTURE)
    static UsedCacheNames refreshAheadUsedCacheNames() {
        return new UsedCacheNames();
    }

    @Bean
    @Role(BeanDefinition.ROLE_INFRASTRUCTURE)
    static MethodReplay refreshAheadMethodReplay() {
        return new MethodReplay();
    }

    @Bean
    @Role(BeanDefinition.ROLE_INFRASTRUCTURE)
    static Advisor refreshAheadMethodReplayAdvisor(MethodReplay replay, UsedCacheNames used) {
        // its own source: asking for the application's bean here would be a circular reference at startup
        CacheOperationSource operations = new AnnotationCacheOperationSource(false);
        StaticMethodMatcherPointcut cacheable = new StaticMethodMatcherPointcut() {
            @Override
            public boolean matches(Method method, Class<?> targetClass) {
                used.scan(targetClass, operations);
                Collection<CacheOperation> found = operations.getCacheOperations(method, targetClass);
                return found != null && found.stream().anyMatch(CacheableOperation.class::isInstance)
                        || isStructureCacheable(method, targetClass);
            }
        };
        DefaultPointcutAdvisor advisor = new DefaultPointcutAdvisor(cacheable, replay);
        advisor.setOrder(Ordered.HIGHEST_PRECEDENCE);
        return advisor;
    }

    /** The cache names that annotations in the application refer to. */
    static final class UsedCacheNames {

        private final Set<Class<?>> scanned = ConcurrentHashMap.newKeySet();

        private final Set<String> names = ConcurrentHashMap.newKeySet();

        /** Looks at all methods of a class: proxy creation asks only until the first method matches. */
        void scan(Class<?> type, CacheOperationSource operations) {
            if (!scanned.add(type)) {
                return;
            }
            ReflectionUtils.doWithMethods(type, method -> {
                Collection<CacheOperation> found = operations.getCacheOperations(method, type);
                if (found != null) {
                    found.forEach(operation -> names.addAll(operation.getCacheNames()));
                }
                Method specific = AopUtils.getMostSpecificMethod(method, type);
                for (Class<? extends Annotation> annotation : StructureCacheInterceptor.ANNOTATIONS) {
                    var structure = AnnotatedElementUtils.findMergedAnnotationAttributes(specific, annotation,
                            false, false);
                    if (structure != null) {
                        names.add(structure.getString("cacheNames"));
                    }
                }
            });
        }

        boolean contains(String name) {
            return names.contains(name);
        }
    }

    static final class CacheManagerWrapper implements BeanPostProcessor, SmartInitializingSingleton {

        private static final Logger log = LoggerFactory.getLogger(CacheManagerWrapper.class);

        private final ObjectProvider<RefreshAheadProperties> properties;

        private final ObjectProvider<RefreshAheadExecutor> executor;

        private final ObjectProvider<MethodReplay> replay;

        private final ObjectProvider<CacheManager> primary;

        private final UsedCacheNames used;

        private final Map<RedisCache, RefreshAheadCache> replacements = new ConcurrentHashMap<>();

        private final Map<String, RedisCacheManager> managers = new ConcurrentHashMap<>();

        CacheManagerWrapper(ObjectProvider<RefreshAheadProperties> properties,
                ObjectProvider<RefreshAheadExecutor> executor, ObjectProvider<MethodReplay> replay,
                ObjectProvider<CacheManager> primary, UsedCacheNames used) {
            this.primary = primary;
            this.used = used;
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
            Set<String> names = properties.getObject().getCaches().keySet();
            // asked before the lookups below, which make a manager create whatever it is asked for
            Set<String> declared = managers.values()
                .stream()
                .flatMap(manager -> manager.getCacheNames().stream())
                .collect(Collectors.toSet());
            for (String name : names) {
                if (!declared.contains(name) && !used.contains(name)) {
                    log.warn("No cache annotation or declared cache uses '{}', configured under refresh-ahead.caches."
                            + " Check the spelling; in YAML a name with characters such as ':' needs brackets,"
                            + " \"[a:b]\". A cache used only from code can be listed in spring.cache.cache-names.",
                            name);
                }
                boolean found = managers.values().stream().anyMatch(manager -> manager.getCache(name) != null);
                if (!found) {
                    throw new IllegalStateException(
                            "refresh-ahead: no RedisCacheManager provides the cache '" + name + "'");
                }
            }
        }

        /** What the data structure operations need for one configured cache. */
        CacheContext context(String name) {
            // the primary manager, which @Cacheable and @CacheEvict use too, and otherwise the only one
            CacheManager preferred = primary.getIfUnique();
            RefreshAheadCache cache = managers.values().stream().anyMatch(manager -> manager == preferred)
                    ? refreshAhead(preferred, name) : null;
            if (cache == null) {
                List<RefreshAheadCache> found = managers.values()
                    .stream()
                    .map(manager -> refreshAhead(manager, name))
                    .filter(Objects::nonNull)
                    .toList();
                if (found.size() > 1) {
                    throw new IllegalStateException("Several RedisCacheManager beans provide the cache '" + name
                            + "'. Mark the one to use with @Primary");
                }
                cache = found.isEmpty() ? null : found.get(0);
            }
            if (cache == null) {
                throw new IllegalStateException(
                        "Not a refresh-ahead cache. Add refresh-ahead.caches." + name + " to the configuration");
            }
            return cache.context();
        }

        private static RefreshAheadCache refreshAhead(CacheManager manager, String name) {
            Cache cache = manager.getCache(name);
            if (cache instanceof TransactionAwareCacheDecorator decorator) {
                cache = decorator.getTargetCache();
            }
            return cache instanceof RefreshAheadCache refreshAhead ? refreshAhead : null;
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
