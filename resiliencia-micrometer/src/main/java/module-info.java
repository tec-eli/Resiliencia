module io.github.teceli.resiliencia.micrometer {
    requires transitive io.github.teceli.resiliencia.metrics;
    requires micrometer.core;

    exports io.github.teceli.resiliencia.micrometer;
}
