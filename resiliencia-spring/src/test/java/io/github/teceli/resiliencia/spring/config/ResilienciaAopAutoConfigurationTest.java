package io.github.teceli.resiliencia.spring.config;

import io.github.teceli.resiliencia.spring.aop.ResilientMethodInterceptor;
import io.github.teceli.resiliencia.spring.aop.WithPolicyAdvisor;
import io.github.teceli.resiliencia.spring.api.WithPolicy;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import static org.assertj.core.api.Assertions.assertThat;

class ResilienciaAopAutoConfigurationTest {

    private AnnotationConfigApplicationContext context;

    @BeforeEach
    void startContext() {
        context = new AnnotationConfigApplicationContext(ResilienciaAopAutoConfiguration.class);
    }

    @AfterEach
    void closeContext() {
        context.close();
    }

    @Test
    void should_registerInterceptor_when_configurationIsLoaded() {
        assertThat(context.getBeansOfType(ResilientMethodInterceptor.class)).hasSize(1);
    }

    @Test
    void should_useRegisteredInterceptorAsAdvice_when_advisorIsCreated() {
        var advisor = context.getBean(WithPolicyAdvisor.class);

        assertThat(advisor.getAdvice()).isSameAs(context.getBean(ResilientMethodInterceptor.class));
    }

    @Test
    void should_markBeansAsInfrastructure_when_configurationIsLoaded() {
        assertThat(context.getBeanNamesForType(ResilientMethodInterceptor.class))
                .allSatisfy(name -> assertThat(roleOf(name)).isEqualTo(BeanDefinition.ROLE_INFRASTRUCTURE));
        assertThat(context.getBeanNamesForType(WithPolicyAdvisor.class))
                .allSatisfy(name -> assertThat(roleOf(name)).isEqualTo(BeanDefinition.ROLE_INFRASTRUCTURE));
    }

    @Test
    void should_proxyBean_when_itHasAnAnnotatedMethod() {
        try (var application = new AnnotationConfigApplicationContext(
                ResilienciaAopAutoConfiguration.class, OrderService.class)) {
            assertThat(AopUtils.isAopProxy(application.getBean(OrderService.class))).isTrue();
        }
    }

    private int roleOf(String beanName) {
        return context.getBeanFactory().getBeanDefinition(beanName).getRole();
    }

    public static class OrderService {

        @WithPolicy("orderPolicy")
        public String placeOrder() {
            return "placed";
        }
    }
}
