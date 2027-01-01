module io.github.teceli.resiliencia.metrics {
    requires transitive io.github.teceli.resiliencia.core;
    requires transitive io.github.teceli.resiliencia.patterns;
    requires transitive io.github.teceli.resiliencia.compose;
    requires org.slf4j;

    exports io.github.teceli.resiliencia.metrics;
}
