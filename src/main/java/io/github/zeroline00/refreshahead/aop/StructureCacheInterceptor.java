package io.github.zeroline00.refreshahead.aop;

import java.lang.annotation.Annotation;
import java.lang.reflect.Method;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

import org.aopalliance.intercept.MethodInterceptor;
import org.aopalliance.intercept.MethodInvocation;
import org.springframework.aop.support.AopUtils;
import org.springframework.cache.interceptor.SimpleKeyGenerator;
import org.springframework.context.expression.MethodBasedEvaluationContext;
import org.springframework.core.GenericTypeResolver;
import org.springframework.core.DefaultParameterNameDiscoverer;
import org.springframework.core.ParameterNameDiscoverer;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.expression.spel.standard.SpelExpressionParser;

import io.github.zeroline00.refreshahead.annotation.HashCacheable;
import io.github.zeroline00.refreshahead.annotation.ListCacheable;
import io.github.zeroline00.refreshahead.annotation.SetCacheable;
import io.github.zeroline00.refreshahead.annotation.ZSetCacheable;
import io.github.zeroline00.refreshahead.core.RefreshAheadTemplate;
import io.github.zeroline00.refreshahead.core.Scored;

/**
 * Serves {@code @HashCacheable}, {@code @ListCacheable}, {@code @SetCacheable} and
 * {@code @ZSetCacheable}: reads the whole structure, using the annotated method as the
 * loader. The element type comes from the method's declared return type.
 *
 *
 * @author zeroline00
 * @since 0.1.0
 */
public final class StructureCacheInterceptor implements MethodInterceptor {

    /** The annotations this interceptor handles. */
    public static final List<Class<? extends Annotation>> ANNOTATIONS = List.of(HashCacheable.class,
            ListCacheable.class, SetCacheable.class, ZSetCacheable.class);

    private final Supplier<RefreshAheadTemplate> template;

    private final ParameterNameDiscoverer parameterNames = new DefaultParameterNameDiscoverer();

    private final SpelExpressionParser parser = new SpelExpressionParser();

    /**
     * Creates the interceptor.
     *
     * @param template supplies the template on first use, so that creating the advisor does
     * not instantiate the template early
     */
    public StructureCacheInterceptor(Supplier<RefreshAheadTemplate> template) {
        this.template = template;
    }

    /**
     * Returns the cached structure for this call, invoking the method only when it has to be
     * loaded.
     *
     * @param invocation the annotated method invocation
     * @return the structure in the shape the method declares
     * @throws IllegalStateException if the return type does not fit the annotation
     * @throws IllegalArgumentException if the key expression evaluates to {@code null}
     * @throws Throwable whatever the method throws
     */
    @Override
    public Object invoke(MethodInvocation invocation) throws Throwable {
        Class<?> targetClass = invocation.getThis().getClass();
        Method method = AopUtils.getMostSpecificMethod(invocation.getMethod(), targetClass);
        MethodLoader<Object> loader = () -> {
            try {
                return invocation.proceed();
            }
            catch (Throwable ex) {
                throw sneaky(ex);
            }
        };
        HashCacheable hash = AnnotatedElementUtils.findMergedAnnotation(method, HashCacheable.class);
        if (hash != null) {
            Object key = key(hash.key(), method, invocation);
            return template.get().opsForHash(hash.cacheNames())
                .entries(key, valueType(method, targetClass), typed(loader));
        }
        ListCacheable list = AnnotatedElementUtils.findMergedAnnotation(method, ListCacheable.class);
        if (list != null) {
            Object key = key(list.key(), method, invocation);
            return template.get().opsForList(list.cacheNames())
                .range(key, 0, -1, elementType(method, targetClass, List.class), typed(loader));
        }
        SetCacheable set = AnnotatedElementUtils.findMergedAnnotation(method, SetCacheable.class);
        if (set != null) {
            Object key = key(set.key(), method, invocation);
            return template.get().opsForSet(set.cacheNames())
                .members(key, elementType(method, targetClass, Set.class), typed(loader));
        }
        ZSetCacheable zset = AnnotatedElementUtils.findMergedAnnotation(method, ZSetCacheable.class);
        Object key = key(zset.key(), method, invocation);
        return template.get().opsForZSet(zset.cacheNames())
            .range(key, 0, -1, scoredType(method, targetClass), typed(loader));
    }

    private Object key(String expression, Method method, MethodInvocation invocation) {
        if (expression.isEmpty()) {
            return SimpleKeyGenerator.generateKey(invocation.getArguments());
        }
        var context = new MethodBasedEvaluationContext(invocation.getThis(), method, invocation.getArguments(),
                parameterNames);
        Object key = parser.parseExpression(expression).getValue(context);
        if (key == null) {
            throw new IllegalArgumentException("Null key from '" + expression + "' on " + method);
        }
        return key;
    }

    /** The type arguments of the declared return type, with those of a generic superclass filled in. */
    private static Type[] typeArguments(Method method, Class<?> targetClass, Class<?> expected) {
        if (method.getReturnType() == expected && GenericTypeResolver
            .resolveType(method.getGenericReturnType(), targetClass) instanceof ParameterizedType type) {
            return type.getActualTypeArguments();
        }
        throw new IllegalStateException(
                "This annotation needs a return type of " + expected.getSimpleName() + "<...>: " + method);
    }

    private static ParameterizedTypeReference<Object> elementType(Method method, Class<?> targetClass,
            Class<?> expected) {
        return ParameterizedTypeReference.forType(typeArguments(method, targetClass, expected)[0]);
    }

    private static ParameterizedTypeReference<Object> valueType(Method method, Class<?> targetClass) {
        Type[] arguments = typeArguments(method, targetClass, Map.class);
        if (arguments[0] != String.class) {
            // hash fields are strings, so that is what would come back
            throw new IllegalStateException("@HashCacheable needs a return type of Map<String, ...>: " + method);
        }
        return ParameterizedTypeReference.forType(arguments[1]);
    }

    private static ParameterizedTypeReference<Object> scoredType(Method method, Class<?> targetClass) {
        Type element = typeArguments(method, targetClass, List.class)[0];
        if (element instanceof ParameterizedType scored && scored.getRawType() == Scored.class) {
            return ParameterizedTypeReference.forType(scored.getActualTypeArguments()[0]);
        }
        throw new IllegalStateException("@ZSetCacheable needs a return type of List<Scored<...>>: " + method);
    }

    /** The method's return type was checked above, so what it returns has the shape the caller expects. */
    @SuppressWarnings("unchecked")
    private static <T> MethodLoader<T> typed(MethodLoader<Object> loader) {
        return () -> (T) loader.get();
    }

    @SuppressWarnings("unchecked")
    private static <E extends Throwable> RuntimeException sneaky(Throwable ex) throws E {
        throw (E) ex;
    }
}
