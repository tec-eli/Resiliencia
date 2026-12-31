module io.github.teceli.resiliencia.opentelemetry {
    requires transitive io.github.teceli.resiliencia.metrics;
    requires transitive io.opentelemetry.api;

    exports io.github.teceli.resiliencia.opentelemetry;
}
