package io.github.teceli.resiliencia.spring.aop;

import io.github.teceli.resiliencia.core.api.Resilient;
import io.github.teceli.resiliencia.patterns.retry.RetryConfig;
import io.github.teceli.resiliencia.spring.annotation.Retry;

import org.aopalliance.intercept.MethodInterceptor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.beans.factory.BeanFactory;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class AnnotationResilientAdvisorTest {

    private static final String BEAN_NAME = "orderRetry";

    @Mock
    private BeanFactory beanFactory;

    @Mock
    private Resilient resilient;

    interface Greeter {
        String greet();

        String plainGreet();
    }

    static class GreeterImpl implements Greeter {
        @Retry(BEAN_NAME)
        @Override
        public String greet() {
            return "hello";
        }

        @Override
        public String plainGreet() {
            return "hi";
        }
    }

    interface AnnotatedGreeter {
        @Retry(BEAN_NAME)
        String greet();
    }

    static class AnnotatedGreeterImpl implements AnnotatedGreeter {
        @Override
        public String greet() {
            return "hello";
        }
    }

    private Greeter proxiedGreeter() {
        var advisor = new AnnotationResilientAdvisor(beanFactory, Retry.class, Retry::value);
        var factory = new ProxyFactory(new GreeterImpl());
        factory.addAdvisor(advisor);
        return (Greeter) factory.getProxy();
    }

    @Test
    void should_applyResilientBean_when_methodCarriesRetryAnnotation() {
        when(beanFactory.getBean(BEAN_NAME, Resilient.class)).thenReturn(resilient);
        when(resilient.call(any())).thenAnswer(inv -> {
            Resilient.Operation<Object, Exception> operation = inv.getArgument(0);
            return operation.execute();
        });

        var result = proxiedGreeter().greet();

        assertThat(result).isEqualTo("hello");
        verify(beanFactory).getBean(BEAN_NAME, Resilient.class);
    }

    @Test
    void should_runInnerInterceptorsOnEveryAttempt_when_methodIsRetried() {
        when(beanFactory.getBean(BEAN_NAME, Resilient.class)).thenReturn(
                io.github.teceli.resiliencia.patterns.retry.Retry.of(BEAN_NAME, RetryConfig.defaults()
                        .withInitialDelay(Duration.ZERO)
                        .withShouldRetry(e -> true)));
        var innerRuns = new AtomicInteger();
        var methodRuns = new AtomicInteger();
        var factory = new ProxyFactory(new GreeterImpl() {
            @Retry(BEAN_NAME)
            @Override
            public String greet() {
                if (methodRuns.incrementAndGet() < 3) {
                    throw new IllegalStateException("down");
                }
                return super.greet();
            }
        });
        factory.addAdvisor(new AnnotationResilientAdvisor(beanFactory, Retry.class, Retry::value));
        factory.addAdvice((MethodInterceptor) invocation -> {
            innerRuns.incrementAndGet();
            return invocation.proceed();
        });

        var result = ((Greeter) factory.getProxy()).greet();

        assertThat(result).isEqualTo("hello");
        assertThat(methodRuns).hasValue(3);
        assertThat(innerRuns).hasValue(3);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void should_applyResilientBean_when_annotationIsOnTheInterfaceMethod(boolean proxyTargetClass) {
        when(beanFactory.getBean(BEAN_NAME, Resilient.class)).thenReturn(resilient);
        when(resilient.call(any())).thenReturn("from the pattern");
        var factory = new ProxyFactory(new AnnotatedGreeterImpl());
        factory.setProxyTargetClass(proxyTargetClass);
        factory.addAdvisor(new AnnotationResilientAdvisor(beanFactory, Retry.class, Retry::value));

        var result = ((AnnotatedGreeter) factory.getProxy()).greet();

        assertThat(result).isEqualTo("from the pattern");
    }

    @Test
    void should_skipAdvice_when_methodHasNoRetryAnnotation() {
        var result = proxiedGreeter().plainGreet();

        assertThat(result).isEqualTo("hi");
    }
}
