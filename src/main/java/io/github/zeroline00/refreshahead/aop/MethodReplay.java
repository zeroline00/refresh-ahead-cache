package io.github.zeroline00.refreshahead.aop;

import java.lang.reflect.Method;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Deque;
import java.util.concurrent.Callable;

import org.aopalliance.intercept.MethodInterceptor;
import org.aopalliance.intercept.MethodInvocation;
import org.springframework.aop.ProxyMethodInvocation;
import org.springframework.util.ReflectionUtils;

/**
 * Lets a background refresh call the {@code @Cacheable} method again through its proxy. Running only the
 * loader Spring passes to the cache would skip the advice around the cache, a transaction for example, and
 * AspectJ advice cannot run on another thread's invocation.
 */
public final class MethodReplay implements MethodInterceptor {

    private final ThreadLocal<Deque<MethodInvocation>> calls = ThreadLocal.withInitial(ArrayDeque::new);

    private final ThreadLocal<Target> replaying = new ThreadLocal<>();

    /** Outermost advice of every {@code @Cacheable} method: remembers the call in progress. */
    @Override
    public Object invoke(MethodInvocation invocation) throws Throwable {
        Deque<MethodInvocation> stack = calls.get();
        stack.push(invocation);
        try {
            return invocation.proceed();
        }
        finally {
            stack.pop();
            if (stack.isEmpty()) {
                calls.remove();
            }
        }
    }

    /**
     * Returns a task that repeats the current method call and hands the lock to the cache it reaches, or null
     * if the loader did not come from {@code @Cacheable}, in which case the loader itself is all there is.
     */
    public Callable<Object> of(Object valueLoader, String cache, byte[] key, String token) {
        boolean fromMethod = valueLoader instanceof MethodLoader<?>
                || valueLoader.getClass().getName().startsWith("org.springframework.cache.interceptor.");
        if (!fromMethod
                || !(calls.get().peek() instanceof ProxyMethodInvocation current)) {
            return null;
        }
        Object proxy = current.getProxy();
        Method method = current.getMethod();
        Object[] arguments = current.getArguments().clone();
        Target target = new Target(cache, key, token);
        return () -> {
            replaying.set(target);
            try {
                ReflectionUtils.makeAccessible(method);
                return method.invoke(proxy, arguments);
            }
            finally {
                replaying.remove();
            }
        };
    }

    /** The lock token if this thread is replaying a call in order to refresh that entry, else null. */
    public String claim(String cache, byte[] key) {
        Target target = replaying.get();
        if (target == null || !target.cache.equals(cache) || !Arrays.equals(target.key, key)) {
            return null;
        }
        replaying.remove();
        return target.token;
    }

    private record Target(String cache, byte[] key, String token) {
    }
}
