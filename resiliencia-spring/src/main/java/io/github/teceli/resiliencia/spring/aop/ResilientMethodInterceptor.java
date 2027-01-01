package io.github.teceli.resiliencia.spring.aop;

import io.github.teceli.resiliencia.core.api.Resilient;

import org.aopalliance.intercept.MethodInterceptor;
import org.aopalliance.intercept.MethodInvocation;
import org.jspecify.annotations.Nullable;
import org.springframework.aop.ProxyMethodInvocation;
import org.springframework.beans.factory.BeanFactory;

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
        return resilient.call(() -> ResilientMethodInterceptor.<Exception>proceed(freshCopyOf(invocation)));
    }

    /**
     * An invocation can only go once through the interceptors after this one, so each attempt of a retry
     * needs its own copy. Otherwise the second attempt would skip them, for example a transaction.
     */
    private static MethodInvocation freshCopyOf(MethodInvocation invocation) {
        return invocation instanceof ProxyMethodInvocation proxied ? proxied.invocableClone() : invocation;
    }

    /**
     * Runs the method and throws whatever it throws, unchanged. An operation can only declare an
     * {@code Exception}, but a method can throw any {@code Throwable}.
     */
    @SuppressWarnings("unchecked") // Not checked at run time, which is what lets any Throwable through
    private static <E extends Throwable> @Nullable Object proceed(MethodInvocation invocation) throws E {
        try {
            return invocation.proceed();
        } catch (Throwable e) {
            throw (E) e;
        }
    }
}
