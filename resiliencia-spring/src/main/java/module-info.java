module io.github.teceli.resiliencia.spring {
    requires io.github.teceli.resiliencia.core;
    requires io.github.teceli.resiliencia.patterns;
    requires io.github.teceli.resiliencia.compose;
    requires spring.context;
    requires spring.core;
    requires spring.aop;
    requires spring.beans;
    requires spring.boot.autoconfigure;
    requires org.jspecify;

    exports io.github.teceli.resiliencia.spring.api;

    opens io.github.teceli.resiliencia.spring.config to spring.beans, spring.context, spring.core;
}
