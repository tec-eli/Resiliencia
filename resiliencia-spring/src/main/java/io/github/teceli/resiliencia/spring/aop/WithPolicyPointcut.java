package io.github.teceli.resiliencia.spring.aop;

import io.github.teceli.resiliencia.spring.api.WithPolicy;
import org.springframework.aop.support.AopUtils;
import org.springframework.aop.support.StaticMethodMatcherPointcut;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

public final class WithPolicyPointcut extends StaticMethodMatcherPointcut {

    @Override
    public boolean matches(Method method, Class<?> targetClass) {
        Method real = AopUtils.getMostSpecificMethod(method, targetClass);
        return Modifier.isPublic(real.getModifiers()) && real.isAnnotationPresent(WithPolicy.class);
    }
}
