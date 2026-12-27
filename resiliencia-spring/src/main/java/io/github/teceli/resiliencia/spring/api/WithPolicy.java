package io.github.teceli.resiliencia.spring.api;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks a method to be run through a named resilience policy bean.
 */
@Documented
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface WithPolicy {

    /**
     * Name of the policy bean that wraps the annotated method.
     *
     * @return the bean name
     */
    String value();
}
