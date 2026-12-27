package io.github.teceli.resiliencia.spring.config;

import io.github.teceli.resiliencia.spring.aop.ResilientMethodInterceptor;
import io.github.teceli.resiliencia.spring.aop.WithPolicyAdvisor;
import org.springframework.beans.factory.BeanFactory;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Role;


@AutoConfiguration
@Import(ResilientAutoProxyRegistrar.class)
public class ResilienciaAopAutoConfiguration {

    @Bean
    @Role(BeanDefinition.ROLE_INFRASTRUCTURE)
    public static ResilientMethodInterceptor resilientMethodInterceptor(BeanFactory beanFactory) {
        return new ResilientMethodInterceptor(beanFactory);
    }

    @Bean
    @Role(BeanDefinition.ROLE_INFRASTRUCTURE)
    public static WithPolicyAdvisor withPolicyAdvisor(ResilientMethodInterceptor interceptor) {
        return new WithPolicyAdvisor(interceptor);
    }
}
