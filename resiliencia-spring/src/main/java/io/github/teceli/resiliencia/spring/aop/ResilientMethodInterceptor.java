package io.github.teceli.resiliencia.spring.aop;

import io.github.teceli.resiliencia.core.api.Resilient;

import org.aopalliance.intercept.MethodInterceptor;
import org.aopalliance.intercept.MethodInvocation;
import org.jspecify.annotations.Nullable;
import org.springframework.aop.ProxyMethodInvocation;
import org.springframework.beans.factory.BeanFactory;

import java.lang.reflect.UndeclaredThrowableException;
import java.util.Objects;

/**
 * Spring Proxy AOP interceptor that wraps an advised method invocation with a {@link Resilient}
 * bean (single pattern or {@code Policy}) resolved by name from the enclosing {@link BeanFactory}.
 *
 * The {@link BeanFactory} lookup is the only bean resolution this class performs — there is no
 * separate name-to-instance registry.
 */
public final class ResilientMethodInterceptor implements MethodInterceptor {

    private final BeanFactory beanFactory;
    private final String resilientBeanName;

    public ResilientMethodInterceptor(BeanFactory beanFactory, String resilientBeanName) {
        this.beanFactory = Objects.requireNonNull(beanFactory, "beanFactory must not be null");
        this.resilientBeanName = Objects.requireNonNull(resilientBeanName, "resilientBeanName must not be null");
    }

    /**
     * Resolves the {@link Resilient} bean by name and runs the advised invocation through it.
     *
     * @return the advised method's result, or {@code null} if the advised method itself returns
     *         {@code null} (including {@code void} methods)
     */
    @Override
    public @Nullable Object invoke(MethodInvocation invocation) throws Throwable {
        Resilient resilient = beanFactory.getBean(resilientBeanName, Resilient.class);
        return resilient.call(() -> proceed(freshCopyOf(invocation)));
    }

    /**
     * An invocation can only go once through the interceptors after this one, so each attempt of a retry
     * needs its own copy. Otherwise the second attempt would skip them, for example a transaction.
     */
    private static MethodInvocation freshCopyOf(MethodInvocation invocation) {
        return invocation instanceof ProxyMethodInvocation proxied ? proxied.invocableClone() : invocation;
    }

    /**
     * Narrows the {@code Throwable} declared by {@link MethodInvocation#proceed()} to {@code Exception},
     * so the pattern and the caller see the exception of the method as it is.
     */
    private static @Nullable Object proceed(MethodInvocation invocation) throws Exception {
        try {
            return invocation.proceed();
        } catch (Exception | Error e) {
            throw e;
        } catch (Throwable e) {
            // Only a direct subclass of Throwable gets here.
            throw new UndeclaredThrowableException(e);
        }
    }
}
