module io.github.teceli.resiliencia.micrometer {
    requires transitive io.github.teceli.resiliencia.metrics;
    requires transitive micrometer.core;

    exports io.github.teceli.resiliencia.micrometer;
}
