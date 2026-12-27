package io.github.teceli.resiliencia.spring.aop;

import io.github.teceli.resiliencia.spring.api.WithPolicy;

import org.aopalliance.intercept.MethodInterceptor;
import org.junit.jupiter.api.Test;
import org.springframework.aop.framework.ProxyFactory;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class WithPolicyAdvisorTest {

    private final List<String> intercepted = new ArrayList<>();

    private final MethodInterceptor recordingInterceptor = invocation -> {
        intercepted.add(invocation.getMethod().getName());
        return invocation.proceed();
    };

    private final WithPolicyAdvisor advisor = new WithPolicyAdvisor(recordingInterceptor);

    @Test
    void should_match_when_publicMethodIsAnnotated() throws NoSuchMethodException {
        var method = OrderService.class.getMethod("annotated");

        assertThat(advisor.matches(method, OrderService.class)).isTrue();
    }

    @Test
    void should_notMatch_when_methodIsNotAnnotated() throws NoSuchMethodException {
        var method = OrderService.class.getMethod("notAnnotated");

        assertThat(advisor.matches(method, OrderService.class)).isFalse();
    }

    @Test
    void should_notMatch_when_annotatedMethodIsNotPublic() throws NoSuchMethodException {
        var method = OrderService.class.getDeclaredMethod("packagePrivate");

        assertThat(advisor.matches(method, OrderService.class)).isFalse();
    }

    @Test
    void should_match_when_annotationIsOnImplementationOfInterfaceMethod() throws NoSuchMethodException {
        var interfaceMethod = Greeter.class.getMethod("greet");

        assertThat(advisor.matches(interfaceMethod, AnnotatedGreeter.class)).isTrue();
    }

    @Test
    void should_interceptOnlyAnnotatedMethods_when_targetIsProxied() {
        var factory = new ProxyFactory(new OrderService());
        factory.addAdvisor(advisor);
        var proxy = (OrderService) factory.getProxy();

        var annotatedResult = proxy.annotated();
        var notAnnotatedResult = proxy.notAnnotated();

        assertThat(annotatedResult).isEqualTo("annotated");
        assertThat(notAnnotatedResult).isEqualTo("notAnnotated");
        assertThat(intercepted).containsExactly("annotated");
    }

    static class OrderService {

        @WithPolicy("orderPolicy")
        public String annotated() {
            return "annotated";
        }

        public String notAnnotated() {
            return "notAnnotated";
        }

        @WithPolicy("orderPolicy")
        String packagePrivate() {
            return "packagePrivate";
        }
    }

    interface Greeter {
        String greet();
    }

    static class AnnotatedGreeter implements Greeter {

        @Override
        @WithPolicy("orderPolicy")
        public String greet() {
            return "hello";
        }
    }
}
