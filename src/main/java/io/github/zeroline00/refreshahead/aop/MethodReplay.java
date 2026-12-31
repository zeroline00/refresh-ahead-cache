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
 * Lets a background refresh call a cached method again through its proxy.
 *
 * <p>Running only the loader that Spring passes to the cache would skip the advice around
 * the cache, a transaction for example, and AspectJ advice cannot run on another thread's
 * invocation. This advice therefore remembers the call in progress on each thread, so that
 * it can be repeated with a note saying which entry the repeated call is refreshing.
 *
 *
 * @author zeroline00
 * @since 0.1.0
 */
public final class MethodReplay implements MethodInterceptor {

    private final ThreadLocal<Deque<MethodInvocation>> calls = ThreadLocal.withInitial(ArrayDeque::new);

    private final ThreadLocal<Target> replaying = new ThreadLocal<>();

    /**
     * Creates the advice. One instance serves every cached method.
     */
    public MethodReplay() {
    }

    /**
     * Outermost advice of every cached method. Remembers the invocation while it runs.
     *
     * @param invocation the current method invocation
     * @return whatever the invocation returns
     * @throws Throwable whatever the invocation throws
     */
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
     * Creates a task that repeats the method call in progress on this thread and hands the
     * lock to the cache that the repeated call reaches.
     *
     * @param valueLoader the loader the cache was given
     * @param cache the name of the cache being refreshed
     * @param key the serialized key of the entry being refreshed
     * @param token the token of the lock held for that entry
     * @return the task, or {@code null} if the loader did not come from a cached method, in
     * which case running the loader is all there is to do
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

    /**
     * Claims the refresh if this thread is replaying a call in order to refresh the given
     * entry. A claim can be made only once.
     *
     * @param cache the cache name
     * @param key the serialized key
     * @return the lock token, or {@code null} if this is an ordinary call
     */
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
