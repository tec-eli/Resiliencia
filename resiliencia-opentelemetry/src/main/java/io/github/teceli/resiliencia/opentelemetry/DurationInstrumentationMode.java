package io.github.teceli.resiliencia.opentelemetry;

/**
 * How {@link OpenTelemetryMetricSink} records duration metrics
 * ({@code resilience.timeout.duration}, {@code resilience.circuitbreaker.calls}).
 *
 * <p>The application chooses the OpenTelemetry SDK and how it aggregates a histogram. Some aggregations
 * synchronize on every recorded value, which can pin a virtual thread: the exponential one, and the
 * default one in older versions of the SDK. Version 1.69.1 no longer does it by default.
 *
 * <p>This library can't tell which one is in use, so histograms are opt-in.
 */
public enum DurationInstrumentationMode {

    /**
     * Duration recorded as a lock-free counter pair — a count and a summed duration, both backed by
     * {@code LongSumAggregator}/{@code DoubleSumAggregator}. Mean is derivable ({@code sum / count})
     * by the backend at query time; no percentile/distribution data; zero per-call pinning risk by
     * construction. Default.
     */
    SAFE,

    /**
     * Duration recorded via {@code DoubleHistogram.record(...)}, yielding full percentile/
     * distribution data. Each call can pin its virtual thread if the aggregation synchronizes, which
     * depends on the version and configuration of the SDK. Explicit opt-in only.
     *
     * <p>Needs {@code opentelemetry-api} 1.32 or later. With an older one, no duration is recorded.
     */
    DETAILED
}
